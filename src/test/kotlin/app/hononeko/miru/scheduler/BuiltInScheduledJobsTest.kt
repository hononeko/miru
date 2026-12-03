package app.hononeko.miru.scheduler

import app.hononeko.miru.adapter.MediaServerRegistry
import app.hononeko.miru.auth.SessionCleanupService
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.AuthSessionRecord
import app.hononeko.miru.persistence.model.ScheduledJobTriggerType
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.service.ReleaseCheckService
import app.hononeko.miru.service.createReleaseCheckHttpClient
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.minutes

class BuiltInScheduledJobsTest :
    FunSpec({
        test("registers the 4 built-in scheduled jobs with expected default crons and executes session_cleanup") {
            val dir = Files.createTempDirectory("miru-builtin-jobs-test-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val accountRepo = ExposedAuthAccountRepository(handle)
                val sessionRepo = ExposedAuthSessionRepository(handle)
                val serverRepo = ExposedMediaServerRepository(handle)

                accountRepo
                    .insert(
                        AuthAccountRecord(
                            id = "acc-1",
                            username = "admin",
                            usernameNormalized = "admin",
                            passwordHash = "hash",
                            role = "ADMIN",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val sessionCleanup =
                    SessionCleanupService(
                        sessionRepository = sessionRepo,
                        scope = scope,
                        clock = { 5_000L },
                        enablePeriodicLoop = false,
                    )
                val registry =
                    MediaServerRegistry(
                        runtimes = emptyList(),
                        mediaServerRepository = serverRepo,
                    )
                registry.bindScheduledSyncActions(
                    deepLibraryScanAll = { "Scanned 2 servers (4 libraries, 120 items)".right() },
                    libraryAccessSyncAll = { "Synced library access for 5 users across 2 servers".right() },
                    userSyncAll = { "Synced 6 users across 2 servers".right() },
                    libraryMetadataEnrichAll = { "Enriched metadata across 2 servers (120 items)".right() },
                )

                val defs = createBuiltInScheduledJobDefinitions(sessionCleanup, registry)
                defs.map { it.id } shouldContainExactly
                    listOf(
                        BuiltInScheduledJobs.SESSION_CLEANUP,
                        BuiltInScheduledJobs.LIBRARY_DEEP_SCAN,
                        BuiltInScheduledJobs.LIBRARY_METADATA_ENRICH,
                        BuiltInScheduledJobs.LIBRARY_ACCESS_SYNC,
                        BuiltInScheduledJobs.USER_SYNC,
                    )
                defs.associate { it.id to it.defaultCron } shouldBe
                    mapOf(
                        BuiltInScheduledJobs.SESSION_CLEANUP to "0 * * * *",
                        BuiltInScheduledJobs.LIBRARY_DEEP_SCAN to "0 4 * * *",
                        BuiltInScheduledJobs.LIBRARY_METADATA_ENRICH to "30 4 * * *",
                        BuiltInScheduledJobs.LIBRARY_ACCESS_SYNC to "0 */6 * * *",
                        BuiltInScheduledJobs.USER_SYNC to "15 * * * *",
                    )

                // Empty cleanup
                defs[0].action().shouldBeRight() shouldBe "No expired sessions to remove"

                // Insert 2 expired sessions and run cleanup
                sessionRepo
                    .insert(
                        AuthSessionRecord(
                            id = "s-1",
                            accountId = "acc-1",
                            tokenHash = "h-1",
                            expiresAtMs = 4_000L,
                            createdAtMs = 1_000L,
                            lastSeenAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                sessionRepo
                    .insert(
                        AuthSessionRecord(
                            id = "s-2",
                            accountId = "acc-1",
                            tokenHash = "h-2",
                            expiresAtMs = 4_500L,
                            createdAtMs = 1_000L,
                            lastSeenAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                defs[0].action().shouldBeRight() shouldBe "Removed 2 expired sessions"
                defs[1].action().shouldBeRight() shouldBe "Scanned 2 servers (4 libraries, 120 items)"
                defs[2].action().shouldBeRight() shouldBe "Enriched metadata across 2 servers (120 items)"
                defs[3].action().shouldBeRight() shouldBe "Synced library access for 5 users across 2 servers"
                defs[4].action().shouldBeRight() shouldBe "Synced 6 users across 2 servers"

                // Unbound registry defaults cleanly
                val unbound = MediaServerRegistry(runtimes = emptyList(), mediaServerRepository = serverRepo)
                unbound.runDeepLibraryScanAll().shouldBeRight() shouldBe "No configured media servers"
                unbound.runLibraryMetadataEnrichAll().shouldBeRight() shouldBe "No configured media servers"
                unbound.runLibraryAccessSyncAll().shouldBeRight() shouldBe "No configured media servers"
                unbound.runUserSyncAll().shouldBeRight() shouldBe "No configured media servers"
            } finally {
                scope.cancel()
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("registers release_update_check only when UPDATE_CHECK_ENABLED=true and bypasses cooldown on MANUAL") {
            val calls = AtomicInteger(0)
            val nowMs = AtomicLong(1_700_000_000_000L)
            val client =
                createReleaseCheckHttpClient(
                    engine =
                        MockEngine {
                            val n = calls.incrementAndGet()
                            val tag = if (n == 1) "v1.9.0" else "v1.10.0"
                            respond(
                                content =
                                    """
                                    {
                                      "tag_name": "$tag",
                                      "name": "Miru $tag",
                                      "body": "Release notes",
                                      "html_url": "https://github.com/hononeko/miru/releases/tag/$tag",
                                      "draft": false,
                                      "prerelease": false
                                    }
                                    """.trimIndent(),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        },
                )
            try {
                val disabledService =
                    ReleaseCheckService(
                        currentVersion = "1.8.0",
                        enabled = false,
                        httpClientProvider = { client },
                    )
                val disabledDefs =
                    createBuiltInScheduledJobDefinitions(
                        sessionCleanupService = null,
                        mediaServerRegistry = null,
                        releaseCheckService = disabledService,
                    )
                disabledDefs.map { it.id } shouldNotContain BuiltInScheduledJobs.RELEASE_UPDATE_CHECK

                val enabledService =
                    ReleaseCheckService(
                        currentVersion = "1.8.0",
                        enabled = true,
                        httpClientProvider = { client },
                        cronCooldown = 5.minutes,
                        clockMs = { nowMs.get() },
                    )
                val enabledDefs =
                    createBuiltInScheduledJobDefinitions(
                        sessionCleanupService = null,
                        mediaServerRegistry = null,
                        releaseCheckService = enabledService,
                    )
                enabledDefs.map { it.id } shouldContainExactly listOf(BuiltInScheduledJobs.RELEASE_UPDATE_CHECK)

                val def = enabledDefs.single()
                def.category shouldBe "maintenance"
                def.defaultCron shouldBe "23 */6 * * *"
                def.supportsManualRun shouldBe true
                def.defaultRunOnStartup shouldBe true

                // First CRON run fetches GitHub
                def.execute(ScheduledJobTriggerType.CRON).shouldBeRight() shouldBe "Update available: 1.9.0"
                calls.get() shouldBe 1

                // Immediate second CRON run respects cooldown
                nowMs.addAndGet(1.minutes.inWholeMilliseconds)
                def.execute(ScheduledJobTriggerType.CRON).shouldBeRight() shouldBe
                    "Skipped (checked recently; Update available: 1.9.0)"
                calls.get() shouldBe 1

                // MANUAL run bypasses cooldown
                def.execute(ScheduledJobTriggerType.MANUAL).shouldBeRight() shouldBe "Update available: 1.10.0"
                calls.get() shouldBe 2
            } finally {
                client.close()
            }
        }
    })
