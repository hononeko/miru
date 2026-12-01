package app.hononeko.miru.scheduler

import app.hononeko.miru.adapter.MediaServerRegistry
import app.hononeko.miru.auth.SessionCleanupService
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.AuthSessionRecord
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.nio.file.Files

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
    })
