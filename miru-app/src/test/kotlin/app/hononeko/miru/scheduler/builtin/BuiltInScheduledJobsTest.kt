package app.hononeko.miru.scheduler.builtin

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.auth.service.SessionCleanupService
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.AuthSessionRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemTechRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.ScheduledJobTriggerType
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookServerScope
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedExternalIntegrationRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedSeerrRequestRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.exposed.ExposedWebhookTargetRepository
import app.hononeko.miru.integration.ExternalIntegrationTestResult
import app.hononeko.miru.integration.ExternalMediaRequestPage
import app.hononeko.miru.integration.MediaRequestClientPort
import app.hononeko.miru.runtime.createSeerrSyncJobDefinition
import app.hononeko.miru.service.ExternalIntegrationService
import app.hononeko.miru.service.http.ReleaseCheckService
import app.hononeko.miru.service.SeerrRequestSyncService
import app.hononeko.miru.service.VersionTelemetryService
import app.hononeko.miru.service.http.VersionTelemetryService
import app.hononeko.miru.service.http.createReleaseCheckHttpClient
import app.hononeko.miru.service.http.createTelemetryHttpClient
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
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
                defs.first { it.id == BuiltInScheduledJobs.LIBRARY_METADATA_ENRICH }.defaultRunOnStartup shouldBe true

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
                defs[1].action().shouldBeRight() shouldBe "No configured media servers"
                defs[2].action().shouldBeRight() shouldBe "No configured media servers"
                defs[3].action().shouldBeRight() shouldBe "No configured media servers"
                defs[4].action().shouldBeRight() shouldBe "No configured media servers"

                // Empty registry defaults cleanly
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

        test("registers version_telemetry only when enabled, with defaultRunOnStartup=false and MANUAL cooldown bypass") {
            val calls = AtomicInteger(0)
            val nowMs = AtomicLong(1_700_000_000_000L)
            val fixedId = "550e8400-e29b-41d4-a716-446655440000"
            val client =
                createTelemetryHttpClient(
                    engine =
                        MockEngine {
                            calls.incrementAndGet()
                            respond(content = "", status = HttpStatusCode.NoContent)
                        },
                )
            try {
                val disabledService =
                    VersionTelemetryService(
                        currentVersion = "2.6.0",
                        enabled = false,
                        httpClientProvider = { client },
                    )
                val disabledDefs =
                    createBuiltInScheduledJobDefinitions(
                        sessionCleanupService = null,
                        mediaServerRegistry = null,
                        versionTelemetryService = disabledService,
                    )
                disabledDefs.map { it.id } shouldNotContain BuiltInScheduledJobs.VERSION_TELEMETRY

                val enabledService =
                    VersionTelemetryService(
                        currentVersion = "2.6.0",
                        enabled = true,
                        httpClientProvider = { client },
                        clockMs = { nowMs.get() },
                        installationIdGenerator = { fixedId },
                    )
                enabledService.resolveInstallationId() shouldBe fixedId
                val enabledDefs =
                    createBuiltInScheduledJobDefinitions(
                        sessionCleanupService = null,
                        mediaServerRegistry = null,
                        versionTelemetryService = enabledService,
                    )
                enabledDefs.map { it.id } shouldContainExactly listOf(BuiltInScheduledJobs.VERSION_TELEMETRY)

                val def = enabledDefs.single()
                def.name shouldBe "Anonymous Version Telemetry"
                def.category shouldBe "maintenance"
                def.defaultCron shouldBe VersionTelemetryService.cronForInstallationId(fixedId)
                def.supportsManualRun shouldBe true
                def.defaultRunOnStartup shouldBe false

                def.execute(ScheduledJobTriggerType.CRON).shouldBeRight() shouldBe "Reported version 2.6.0"
                calls.get() shouldBe 1

                nowMs.addAndGet(1.minutes.inWholeMilliseconds)
                def.execute(ScheduledJobTriggerType.CRON).shouldBeRight() shouldBe
                    "Skipped (reported recently; version 2.6.0)"
                calls.get() shouldBe 1

                def.execute(ScheduledJobTriggerType.MANUAL).shouldBeRight() shouldBe "Reported version 2.6.0"
                calls.get() shouldBe 2
            } finally {
                client.close()
            }
        }

        test("library_hygiene_alerts is disabled by default and emits per-library stale digests") {
            val dir = Files.createTempDirectory("miru-hygiene-alerts-test-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val dayMs = 86_400_000L
            val nowMs = 1_800_000_000_000L
            try {
                val serverRepo = ExposedMediaServerRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                val libraryRepo = ExposedLibraryRepository(handle)
                val historyRepo = ExposedPlaybackHistoryRepository(handle)
                val webhookTargetRepo = ExposedWebhookTargetRepository(handle)
                val registry = MediaServerRegistry(emptyList(), serverRepo)

                val emitted = mutableListOf<WebhookEvent>()
                val emitter = WebhookEmitter { event ->
                    emitted += event
                    true
                }

                val defs =
                    createBuiltInScheduledJobDefinitions(
                        sessionCleanupService = null,
                        mediaServerRegistry = registry,
                        libraryRepository = libraryRepo,
                        webhookTargetRepository = webhookTargetRepo,
                        webhookEmitter = emitter,
                    )
                val hygieneDef = defs.single { it.id == BuiltInScheduledJobs.LIBRARY_HYGIENE_ALERTS }
                hygieneDef.defaultEnabled shouldBe false
                hygieneDef.defaultCron shouldBe "0 5 * * 1"
                hygieneDef.category shouldBe "library"
                hygieneDef.supportsManualRun shouldBe true

                // No targets subscribed -> skips cleanly without scanning
                runLibraryHygieneAlerts(libraryRepo, webhookTargetRepo, emitter, clock = { nowMs }).shouldBeRight() shouldBe
                    "No enabled webhook targets subscribed to library.stale_media_detected"
                emitted.shouldBeEmpty()

                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            name = "Main Plex",
                            serverType = "PLEX",
                            baseUrl = "http://plex-1.local:32400",
                            machineId = "mach-1",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-2",
                            name = "Backup Jellyfin",
                            serverType = "JELLYFIN",
                            baseUrl = "http://jf-2.local:8096",
                            machineId = "mach-2",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                userRepo
                    .upsert(UserRecord("u-1", "srv-1", "ext-1", "alice", createdAtMs = 1_000L, updatedAtMs = 1_000L))
                    .shouldBeRight()

                // Two sections on srv-1 (Movies with 52 stale items, Fresh with 0 stale items) + one section on srv-2
                libraryRepo
                    .upsertSection(LibrarySectionRecord("srv-1", "sec-movies", "Movies", "movie", updatedAtMs = nowMs))
                    .shouldBeRight()
                libraryRepo
                    .upsertSection(LibrarySectionRecord("srv-1", "sec-fresh", "Fresh Releases", "movie", updatedAtMs = nowMs))
                    .shouldBeRight()
                libraryRepo
                    .upsertSection(LibrarySectionRecord("srv-2", "sec-anime", "Anime", "show", updatedAtMs = nowMs))
                    .shouldBeRight()

                val staleMovies =
                    (1..52).map { idx ->
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "m-$idx",
                            sectionKey = "sec-movies",
                            mediaType = "movie",
                            title = "Movie $idx",
                            year = 2020,
                            tech = MediaItemTechRecord(fileSizeBytes = idx.toLong() * 1_000_000_000L, videoResolution = "4k"),
                            addedAtMs = nowMs - 200L * dayMs,
                            updatedAtMs = nowMs,
                        )
                    }
                val freshMovie =
                    MediaItemCacheRecord(
                        serverId = "srv-1",
                        ratingKey = "m-fresh",
                        sectionKey = "sec-fresh",
                        mediaType = "movie",
                        title = "Brand New Movie",
                        year = 2026,
                        tech = MediaItemTechRecord(fileSizeBytes = 5_000_000_000L, videoResolution = "1080p"),
                        addedAtMs = nowMs - 10L * dayMs,
                        updatedAtMs = nowMs,
                    )
                val animeEpisode =
                    MediaItemCacheRecord(
                        serverId = "srv-2",
                        ratingKey = "ep-1",
                        sectionKey = "sec-anime",
                        mediaType = "episode",
                        title = "Episode 1",
                        grandparentTitle = "Frieren",
                        year = 2023,
                        tech = MediaItemTechRecord(fileSizeBytes = 2_000_000_000L, videoResolution = "1080p"),
                        addedAtMs = nowMs - 120L * dayMs,
                        updatedAtMs = nowMs,
                    )
                libraryRepo.upsertMediaItems(staleMovies + freshMovie + animeEpisode).shouldBeRight()

                // One of the stale movies was played 190 days ago (still stale for 180d threshold, playCount = 1),
                // and the fresh movie was played 5 days ago so sec-fresh has 0 stale items under both thresholds.
                historyRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "h-1",
                            serverId = "srv-1",
                            userId = "u-1",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "m-52",
                                    mediaType = "movie",
                                    title = "Movie 52",
                                    durationMs = 3_600_000L,
                                ),
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = PlayerRecord(playerName = "Apple TV", playerMachineId = "dev-1", location = "lan"),
                            startedAtMs = nowMs - 190L * dayMs,
                            stoppedAtMs = nowMs - 190L * dayMs + 3_600_000L,
                            viewOffsetMs = 3_500_000L,
                            watchedDurationSec = 3_500,
                            pausedDurationSec = 0,
                            completionPercent = 97.2,
                            isWatched = true,
                        ),
                    ).shouldBeRight()
                historyRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "h-fresh",
                            serverId = "srv-1",
                            userId = "u-1",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "m-fresh",
                                    mediaType = "movie",
                                    title = "Brand New Movie",
                                    durationMs = 3_600_000L,
                                ),
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = PlayerRecord(playerName = "Apple TV", playerMachineId = "dev-1", location = "lan"),
                            startedAtMs = nowMs - 5L * dayMs,
                            stoppedAtMs = nowMs - 5L * dayMs + 3_600_000L,
                            viewOffsetMs = 3_500_000L,
                            watchedDurationSec = 3_500,
                            pausedDurationSec = 0,
                            completionPercent = 97.2,
                            isWatched = true,
                        ),
                    ).shouldBeRight()

                // Target 1: 180d threshold scoped to srv-1 only
                webhookTargetRepo
                    .insert(
                        WebhookTargetRecord(
                            id = "wh-srv1-180",
                            name = "Srv1 Cleanup",
                            url = "http://cleanup.local/180",
                            enabled = true,
                            subscribedEvents = listOf(WebhookEventType.LIBRARY_STALE_MEDIA_DETECTED),
                            staleMediaUnwatchedDays = 180,
                            serverScope = WebhookServerScope.SELECTED,
                            serverIds = listOf("srv-1"),
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                // Target 2: 90d threshold for ALL servers (matches both srv-1 Movies and srv-2 Anime, skips srv-1 Fresh)
                webhookTargetRepo
                    .insert(
                        WebhookTargetRecord(
                            id = "wh-all-90",
                            name = "All Cleanup 90d",
                            url = "http://cleanup.local/90",
                            enabled = true,
                            subscribedEvents = listOf(WebhookEventType.LIBRARY_STALE_MEDIA_DETECTED),
                            staleMediaUnwatchedDays = 90,
                            serverScope = WebhookServerScope.ALL,
                            createdAtMs = 2_000L,
                            updatedAtMs = 2_000L,
                        ),
                    ).shouldBeRight()

                val summary = runLibraryHygieneAlerts(libraryRepo, webhookTargetRepo, emitter, clock = { nowMs }).shouldBeRight()
                summary shouldBe "Emitted 3 stale media digests across 2 sections"
                emitted shouldHaveSize 3

                val events = emitted.map { it as WebhookEvent.LibraryStaleMediaDetected }
                val srv1Digest180 = events.single { it.serverId == "srv-1" && it.unwatchedDays == 180 }
                srv1Digest180.sectionKey shouldBe "sec-movies"
                srv1Digest180.sectionTitle shouldBe "Movies"
                srv1Digest180.sectionType shouldBe "movie"
                srv1Digest180.totalStaleCount shouldBe 52L
                srv1Digest180.neverPlayedCount shouldBe 51L
                srv1Digest180.truncated shouldBe true
                srv1Digest180.items shouldHaveSize STALE_MEDIA_WEBHOOK_MAX_ITEMS
                // Heaviest item first (m-52 = 52GB, played 190d ago)
                srv1Digest180.items.first().ratingKey shouldBe "m-52"
                srv1Digest180.items.first().playCount shouldBe 1L
                srv1Digest180.items.first().daysSinceAdded shouldBe 200L
                srv1Digest180.items.first().daysSinceLastPlayed shouldBe 189L

                val srv2Digest90 = events.single { it.serverId == "srv-2" && it.unwatchedDays == 90 }
                srv2Digest90.sectionKey shouldBe "sec-anime"
                srv2Digest90.truncated shouldBe false
                srv2Digest90.totalStaleCount shouldBe 1L
                srv2Digest90.neverPlayedCount shouldBe 1L
                srv2Digest90.items.single().grandparentTitle shouldBe "Frieren"
                srv2Digest90.items.single().daysSinceLastPlayed shouldBe null

                // Running again always emits (no hidden fingerprint suppression)
                emitted.clear()
                runLibraryHygieneAlerts(libraryRepo, webhookTargetRepo, emitter, clock = { nowMs }).shouldBeRight() shouldBe
                    "Emitted 3 stale media digests across 2 sections"
                emitted shouldHaveSize 3

                // Preserved artist sections are skipped when ENABLE_MUSIC=false
                libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-1",
                            sectionKey = "sec-music",
                            title = "Music",
                            sectionType = "artist",
                            itemCount = 1,
                            updatedAtMs = nowMs,
                        ),
                    ).shouldBeRight()
                libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-1",
                                ratingKey = "trk-old",
                                sectionKey = "sec-music",
                                mediaType = "track",
                                title = "Old Track",
                                tech = MediaItemTechRecord(fileSizeBytes = 50_000_000L),
                                addedAtMs = nowMs - 250L * 86_400_000L,
                                updatedAtMs = nowMs,
                            ),
                        ),
                    ).shouldBeRight()
                emitted.clear()
                runLibraryHygieneAlerts(
                    libraryRepository = libraryRepo,
                    webhookTargetRepository = webhookTargetRepo,
                    webhookEmitter = emitter,
                    clock = { nowMs },
                    featurePolicy = MediaFeaturePolicy(emptySet()),
                ).shouldBeRight() shouldBe "Emitted 3 stale media digests across 2 sections"
                emitted.map { (it as WebhookEvent.LibraryStaleMediaDetected).sectionKey }.none { it == "sec-music" } shouldBe true
            } finally {
                scope.cancel()
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("stats_rollup_maintenance job reports in-sync, enrichment bump, and chunked drift rebuilds") {
            val dir = Files.createTempDirectory("miru-rollup-maint-job-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val historyRepo = ExposedPlaybackHistoryRepository(handle)
                var optimizeCalls = 0
                val optimize: suspend () -> Either<MiruError, Unit> = {
                    optimizeCalls++
                    handle.optimizeQueryPlanner()
                }
                val defs =
                    createBuiltInScheduledJobDefinitions(
                        sessionCleanupService = null,
                        mediaServerRegistry = null,
                        runRollupMaintenance = { runStatsRollupMaintenance(historyRepo, optimize, interChunkDelayMs = 0L) },
                    )
                val maintDef = defs.single { it.id == BuiltInScheduledJobs.STATS_ROLLUP_MAINTENANCE }
                maintDef.category shouldBe "maintenance"
                maintDef.defaultCron shouldBe "30 3 * * *"
                maintDef.supportsManualRun shouldBe true

                // Already in sync
                maintDef.execute(ScheduledJobTriggerType.MANUAL).shouldBeRight() shouldBe "Stats rollups in sync"
                optimizeCalls shouldBe 1

                // Stale enrichment_version bumps watermark without full rebuild
                handle.openWriteConnection().use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeUpdate("UPDATE stats_rollup_state SET enrichment_version = 0")
                    }
                }
                maintDef.execute(ScheduledJobTriggerType.MANUAL).shouldBeRight() shouldBe
                    "Updated rollup enrichment watermark; stats rollups in sync"
                optimizeCalls shouldBe 2

                // Drifted state triggers chunked rebuild
                handle.openWriteConnection().use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeUpdate("DELETE FROM stats_rollup_state")
                    }
                }
                maintDef.execute(ScheduledJobTriggerType.MANUAL).shouldBeRight() shouldBe
                    "Rebuilt stats rollups (0 plays in 1 chunk)"
                optimizeCalls shouldBe 3
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("registers wrapped_patterns_refresh and personal_highlights_refresh with expected default crons") {
            var wrappedCalls = 0
            var highlightsCalls = 0
            val defs =
                createBuiltInScheduledJobDefinitions(
                    sessionCleanupService = null,
                    mediaServerRegistry = null,
                    refreshWrappedPatterns = {
                        wrappedCalls++
                        Either.Right("Refreshed 1 personal wrapped snapshot")
                    },
                    refreshPersonalHighlights = {
                        highlightsCalls++
                        Either.Right("Refreshed 1 personal highlights snapshot")
                    },
                )
            val byId = defs.associateBy { it.id }
            val wrapped = byId.getValue(BuiltInScheduledJobs.WRAPPED_PATTERNS_REFRESH)
            wrapped.defaultCron shouldBe "0 12 30 11 *"
            wrapped.execute(ScheduledJobTriggerType.MANUAL).shouldBeRight() shouldBe "Refreshed 1 personal wrapped snapshot"
            wrappedCalls shouldBe 1

            val highlights = byId.getValue(BuiltInScheduledJobs.PERSONAL_HIGHLIGHTS_REFRESH)
            highlights.defaultCron shouldBe "15 5 * * *"
            highlights.execute(ScheduledJobTriggerType.MANUAL).shouldBeRight() shouldBe "Refreshed 1 personal highlights snapshot"
            highlightsCalls shouldBe 1
        }

        test("seerr_requests_sync is registered exclusively via SeerrIntegrationModule extraJobDefinitions, not built-in defaults") {
            val defaultDefs =
                createBuiltInScheduledJobDefinitions(
                    sessionCleanupService = null,
                    mediaServerRegistry = null,
                )
            defaultDefs.map { it.id } shouldNotContain BuiltInScheduledJobs.SEERR_REQUESTS_SYNC

            val dir = Files.createTempDirectory("miru-seerr-job-test-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val syncService =
                    SeerrRequestSyncService(
                        externalIntegrationService =
                            ExternalIntegrationService(
                                repository = ExposedExternalIntegrationRepository(handle),
                                encryptionKey = null,
                                validateSsrfDns = false,
                            ),
                        mediaRequestClient =
                            object : MediaRequestClientPort {
                                override suspend fun testConnection(baseUrl: String, apiKey: String) =
                                    Either.Right(ExternalIntegrationTestResult(ok = true))

                                override suspend fun fetchRequestsPage(baseUrl: String, apiKey: String, take: Int, skip: Int) =
                                    Either.Right(ExternalMediaRequestPage(1, 1, 0, emptyList()))
                            },
                        seerrRequestRepository = ExposedSeerrRequestRepository(handle),
                        libraryRepository = ExposedLibraryRepository(handle),
                        userRepository = ExposedUserRepository(handle),
                        authAccountRepository = ExposedAuthAccountRepository(handle),
                    )
                val enabledDefs =
                    createBuiltInScheduledJobDefinitions(
                        sessionCleanupService = null,
                        mediaServerRegistry = null,
                        extraJobDefinitions = listOf(createSeerrSyncJobDefinition(syncService)),
                    )
                val matching = enabledDefs.filter { it.id == BuiltInScheduledJobs.SEERR_REQUESTS_SYNC }
                matching shouldHaveSize 1
                val job = matching.single()
                job.category shouldBe "sync"
                job.defaultCron shouldBe "30 * * * *"
                job.defaultEnabled shouldBe true
                job.defaultRunOnStartup shouldBe false
                job.supportsManualRun shouldBe true
                job.execute(ScheduledJobTriggerType.MANUAL).shouldBeRight() shouldBe "Seerr integration is not configured"
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
