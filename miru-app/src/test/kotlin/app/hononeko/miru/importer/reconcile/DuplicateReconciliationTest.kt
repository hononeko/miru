package app.hononeko.miru.importer.reconcile

import app.hononeko.miru.ImportCli
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.http.auth.installMiruAuth
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.adminImportRoutes
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.importer.port.ReconcileApplyJobResponse
import app.hononeko.miru.importer.port.ReconcileApplyJobStatus
import app.hononeko.miru.importer.port.ReconcilePairsPageResponse
import app.hononeko.miru.importer.port.ReconcilePreviewResponse
import app.hononeko.miru.importer.port.ReconcilePreviewStatus
import app.hononeko.miru.importer.port.StartReconcilePreviewRequest
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

private suspend fun withReconcileDb(block: suspend (DatabaseHandle, String) -> Unit) {
    val dir = withContext(Dispatchers.IO) { Files.createTempDirectory("miru-reconcile-test-") }
    val dbPath = dir.resolve("miru.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    try {
        block(handle, dbPath)
    } finally {
        handle.close()
        dir.toFile().deleteRecursively()
    }
}

@Suppress("LongMethod")
private suspend fun seedMultiServerHistory(handle: DatabaseHandle) {
    val servers = ExposedMediaServerRepository(handle)
    val users = ExposedUserRepository(handle)
    val accounts = ExposedAuthAccountRepository(handle)
    val history = ExposedPlaybackHistoryRepository(handle)

    servers
        .upsert(
            MediaServerRecord(
                id = "srv-plex",
                slug = "plex-home",
                name = "Plex Home",
                serverType = "plex",
                machineId = "mach-plex",
                baseUrl = "http://plex.local:32400",
                encryptedToken = "enc-tok-plex",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    servers
        .upsert(
            MediaServerRecord(
                id = "srv-silo",
                slug = "silo-home",
                name = "Silo Home",
                serverType = "silo",
                machineId = "mach-silo",
                baseUrl = "http://silo.local:8080",
                encryptedToken = "enc-tok-silo",
                createdAtMs = 2_000L,
                updatedAtMs = 2_000L,
            ),
        ).shouldBeRight()

    users
        .upsert(UserRecord("u-plex-alice", "srv-plex", "1", "alice", createdAtMs = 1_000L, updatedAtMs = 1_000L))
        .shouldBeRight()
    users
        .upsert(UserRecord("u-silo-alice", "srv-silo", "s1", "alice", createdAtMs = 2_000L, updatedAtMs = 2_000L))
        .shouldBeRight()
    users
        .upsert(UserRecord("u-plex-bob", "srv-plex", "2", "bob", createdAtMs = 1_000L, updatedAtMs = 1_000L))
        .shouldBeRight()

    accounts
        .insert(
            AuthAccountRecord(
                id = "acc-alice",
                username = "alice",
                usernameNormalized = "alice",
                passwordHash = "",
                role = "USER",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    accounts
        .replaceLinkedMediaUserIds("acc-alice", setOf("u-plex-alice", "u-silo-alice"), createdAtMs = 1_000L)
        .shouldBeRight()

    val t1 = Instant.parse("2025-07-10T20:00:00Z").toEpochMilli()
    val t2 = Instant.parse("2025-07-12T20:00:00Z").toEpochMilli()
    val t3 = Instant.parse("2025-07-15T20:00:00Z").toEpochMilli()

    // Cluster 1 (cross-server): Plex LIVE_MIRU rich play vs Silo sparse play of Inception
    history
        .insert(
            reconcilePlay(
                id = "ph-c1-plex",
                serverId = "srv-plex",
                userId = "u-plex-alice",
                ratingKey = "p-mov-1",
                title = "Inception",
                year = 2010,
                providerGuid = "tmdb://27205",
                startedAtMs = t1 - 7_200_000L,
                stoppedAtMs = t1,
                watchedDurationSec = 7_200,
                streamTech = StreamTechRecord("transcode", videoDecision = "transcode", videoCodec = "h264", videoResolution = "1080p"),
                player = PlayerRecord(playerProduct = "Apple TV", playerPlatform = "tvOS"),
                externalImportKey = null,
            ),
        ).shouldBeRight()
    history
        .insert(
            reconcilePlay(
                id = "ph-c1-silo",
                serverId = "srv-silo",
                userId = "u-silo-alice",
                ratingKey = "s-mov-1",
                title = "Inception",
                year = 2010,
                providerGuid = "tmdb://27205",
                startedAtMs = t1 - 7_190_000L,
                stoppedAtMs = t1 + 5_000L,
                watchedDurationSec = 7_195,
                streamTech = StreamTechRecord("direct_play"),
                player = PlayerRecord(),
                externalImportKey = "plex-native:srv-silo:1",
            ),
        ).shouldBeRight()

    // Cluster 2 (cross-server, both rich): Plex rich Tautulli vs Silo rich native of Dune
    history
        .insert(
            reconcilePlay(
                id = "ph-c2-plex",
                serverId = "srv-plex",
                userId = "u-plex-alice",
                ratingKey = "p-mov-2",
                title = "Dune",
                year = 2021,
                providerGuid = "tmdb://438631",
                startedAtMs = t2 - 5_400_000L,
                stoppedAtMs = t2,
                watchedDurationSec = 5_400,
                streamTech = StreamTechRecord("direct_play", videoCodec = "hevc", videoResolution = "4k"),
                player = PlayerRecord(playerProduct = "Infuse", playerPlatform = "tvOS"),
                externalImportKey = "tautulli:srv-plex:200",
            ),
        ).shouldBeRight()
    history
        .insert(
            reconcilePlay(
                id = "ph-c2-silo",
                serverId = "srv-silo",
                userId = "u-silo-alice",
                ratingKey = "s-mov-2",
                title = "Dune",
                year = 2021,
                providerGuid = "tmdb://438631",
                startedAtMs = t2 - 5_395_000L,
                stoppedAtMs = t2 + 2_000L,
                watchedDurationSec = 5_397,
                streamTech = StreamTechRecord("direct_play", videoCodec = "hevc", videoResolution = "4k"),
                player = PlayerRecord(playerProduct = "Silo Web", playerPlatform = "Web"),
                externalImportKey = "silo-native:srv-silo:200",
            ),
        ).shouldBeRight()

    // Same-server duplicate for unlinked user Bob on Plex (only caught when includeSameServer=true)
    history
        .insert(
            reconcilePlay(
                id = "ph-same-live",
                serverId = "srv-plex",
                userId = "u-plex-bob",
                ratingKey = "p-mov-1",
                title = "Inception",
                year = 2010,
                providerGuid = "tmdb://27205",
                startedAtMs = t3 - 7_200_000L,
                stoppedAtMs = t3,
                watchedDurationSec = 7_200,
                streamTech = StreamTechRecord("direct_play", videoCodec = "h264"),
                player = PlayerRecord(playerProduct = "Chrome"),
                externalImportKey = null,
            ),
        ).shouldBeRight()
    history
        .insert(
            reconcilePlay(
                id = "ph-same-sparse",
                serverId = "srv-plex",
                userId = "u-plex-bob",
                ratingKey = "p-mov-1",
                title = "Inception",
                year = 2010,
                providerGuid = "tmdb://27205",
                startedAtMs = t3 - 7_195_000L,
                stoppedAtMs = t3 + 5_000L,
                watchedDurationSec = 7_200,
                streamTech = StreamTechRecord("direct_play"),
                player = PlayerRecord(),
                externalImportKey = "plex-native:srv-plex:bob1",
            ),
        ).shouldBeRight()
}

@Suppress("LongParameterList")
private fun reconcilePlay(
    id: String,
    serverId: String,
    userId: String,
    ratingKey: String,
    title: String,
    year: Int,
    providerGuid: String,
    startedAtMs: Long,
    stoppedAtMs: Long,
    watchedDurationSec: Int,
    streamTech: StreamTechRecord,
    player: PlayerRecord,
    externalImportKey: String?,
): PlaybackHistoryRecord =
    PlaybackHistoryRecord(
        id = id,
        serverId = serverId,
        userId = userId,
        externalImportKey = externalImportKey,
        media =
            MediaMetadataRecord(
                ratingKey = ratingKey,
                mediaType = "movie",
                title = title,
                year = year,
                durationMs = 7_200_000L,
                providerGuid = providerGuid,
                librarySectionKey = "1",
            ),
        viewOffsetMs = 7_200_000L,
        watchedDurationSec = watchedDurationSec,
        completionPercent = 100.0,
        isWatched = true,
        streamTech = streamTech,
        player = player,
        startedAtMs = startedAtMs,
        stoppedAtMs = stoppedAtMs,
    )

class DuplicateReconciliationTest :
    FunSpec({
        test(
            "service scans bounded per-viewer buckets, respects preferredServerId and includeSameServer, " +
                "hydrates pages, and applies with exclusions",
        ) {
            withReconcileDb { handle, _ ->
                seedMultiServerHistory(handle)
                val invalidated = AtomicInteger(0)
                val service =
                    DuplicateReconciliationService(
                        historyReadRepository = ExposedHistoryReadRepository(handle),
                        playbackWriteRepository = ExposedPlaybackWriteRepository(handle),
                        mediaServerRepository = ExposedMediaServerRepository(handle),
                        userRepository = ExposedUserRepository(handle),
                        authAccountRepository = ExposedAuthAccountRepository(handle),
                        onHistoryReconciled = { invalidated.incrementAndGet() },
                    )

                // Validation guardrails
                service
                    .scanDuplicates("p-bad-tol", StartReconcilePreviewRequest(toleranceSeconds = 0))
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                service
                    .scanDuplicates("p-bad-range", StartReconcilePreviewRequest(sinceMs = 200L, untilMs = 100L))
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                service
                    .scanDuplicates("p-bad-srv", StartReconcilePreviewRequest(preferredServerId = "no-such-server"))
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.NotFound>()

                // Cross-server default (includeSameServer=false) finds Alice's 2 clusters, ignores Bob's same-server pair
                val crossSnapshot =
                    service
                        .scanDuplicates(
                            "p-cross",
                            StartReconcilePreviewRequest(includeSameServer = false, preferredServerId = "silo-home"),
                        ).shouldBeRight()
                crossSnapshot.preferredServerId shouldBe "srv-silo"
                crossSnapshot.summary.scannedPlays shouldBe 6L
                crossSnapshot.summary.duplicateClusterCount shouldBe 2
                crossSnapshot.summary.playsToRemoveCount shouldBe 2
                crossSnapshot.summary.linkedMultiServerAccountCount shouldBe 1
                crossSnapshot.summary.unlinkedMultiServerUserCount shouldBe 1

                val page = service.hydratePairsPage(crossSnapshot, offset = 0, limit = 10).shouldBeRight()
                page.total shouldBe 2
                page.items shouldHaveSize 2
                val inceptionPair = page.items.single { it.keeper.title == "Inception" }
                // Non-sparse Plex LIVE beats sparse Silo even when preferredServerId=srv-silo
                inceptionPair.keeper.historyId shouldBe "ph-c1-plex"
                inceptionPair.losers.single().historyId shouldBe "ph-c1-silo"
                // Both rich -> preferredServerId=srv-silo picks Silo for Dune!
                val dunePair = page.items.single { it.keeper.title == "Dune" }
                dunePair.keeper.historyId shouldBe "ph-c2-silo"
                dunePair.losers.single().historyId shouldBe "ph-c2-plex"

                // Including same-server overlaps catches Bob's pair too (3 clusters total)
                val allSnapshot =
                    service
                        .scanDuplicates("p-all", StartReconcilePreviewRequest(includeSameServer = true))
                        .shouldBeRight()
                allSnapshot.summary.duplicateClusterCount shouldBe 3

                // Apply with Dune excluded -> removes only Inception loser + Bob's sparse duplicate (2 removed, 1 excluded)
                val duneClusterId =
                    allSnapshot.clusters.single { it.keeperId == "ph-c2-plex" || it.keeperId == "ph-c2-silo" }.clusterId
                val report =
                    service
                        .applyClusters(
                            snapshot = allSnapshot,
                            excludedClusterIds = setOf(duneClusterId),
                            actorAccountId = "acc-admin",
                            actorUsername = "admin",
                        ).shouldBeRight()
                report.clustersApplied shouldBe 2
                report.clustersExcluded shouldBe 1
                report.playsRemoved shouldBe 2
                report.playsSkipped shouldBe 0
                invalidated.get() shouldBe 1

                val readRepo = ExposedHistoryReadRepository(handle)
                readRepo.findById("ph-c1-silo").shouldBeRight().shouldBeNull()
                readRepo.findById("ph-same-sparse").shouldBeRight().shouldBeNull()
                readRepo.findById("ph-c1-plex").shouldBeRight().shouldNotBeNull()
                readRepo.findById("ph-c2-plex").shouldBeRight().shouldNotBeNull()
                readRepo.findById("ph-c2-silo").shouldBeRight().shouldNotBeNull()
                ExposedPlaybackWriteRepository(handle).reconcileStatsRollupsIfNeeded().shouldBeRight() shouldBe false
            }
        }

        test(
            "job manager enforces cross-manager ImportOperationCoordinator lock, preview TTL, " +
                "single-apply, and HTTP routes",
        ) {
            withReconcileDb { handle, _ ->
                seedMultiServerHistory(handle)
                var nowMs = 1_000_000L
                val coordinator = ImportOperationCoordinator()
                val service =
                    DuplicateReconciliationService(
                        historyReadRepository = ExposedHistoryReadRepository(handle),
                        playbackWriteRepository = ExposedPlaybackWriteRepository(handle),
                        mediaServerRepository = ExposedMediaServerRepository(handle),
                        userRepository = ExposedUserRepository(handle),
                        authAccountRepository = ExposedAuthAccountRepository(handle),
                        clock = { nowMs },
                    )
                val manager =
                    DuplicateReconciliationJobManager(
                        service = service,
                        previewTtlMs = 30L * 60L * 1000L,
                        clock = { nowMs },
                        importCoordinator = coordinator,
                    )
                val leaderFlow = MutableStateFlow(true)
                val leadershipState =
                    object : LeadershipState {
                        override val isLeader: Boolean get() = leaderFlow.value
                        override val state: StateFlow<Boolean> = leaderFlow
                    }
                val authService = mockk<AuthService>()
                val adminPrincipal = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)
                coEvery { authService.authenticateApiKey("admin-key") } returns Either.Right(adminPrincipal)

                try {
                    testApplication {
                        application {
                            install(ContentNegotiation) { json(MiruJson) }
                            installMiruAuth(authService = authService, authConfig = AuthConfig(mode = AuthMode.LOCAL))
                            routing {
                                adminImportRoutes(
                                    duplicateReconciliationJobManager = manager,
                                    leadershipState = leadershipState,
                                )
                            }
                        }

                        // Follower standby -> 503 Service Unavailable
                        leaderFlow.value = false
                        val standbyResp =
                            client.post("/api/v1/admin/imports/reconcile/preview") {
                                header(HttpHeaders.Authorization, "Bearer admin-key")
                                contentType(ContentType.Application.Json)
                                setBody("""{"includeSameServer":false}""")
                            }
                        standbyResp.status shouldBe HttpStatusCode.ServiceUnavailable
                        leaderFlow.value = true

                        // Start async preview -> 202 Accepted
                        val startResp =
                            client.post("/api/v1/admin/imports/reconcile/preview") {
                                header(HttpHeaders.Authorization, "Bearer admin-key")
                                contentType(ContentType.Application.Json)
                                setBody("""{"includeSameServer":false}""")
                            }
                        startResp.status shouldBe HttpStatusCode.Accepted
                        val started = MiruJson.decodeFromString<ReconcilePreviewResponse>(startResp.bodyAsText())

                        var preview: ReconcilePreviewResponse? = null
                        eventually(5.seconds) {
                            val poll =
                                client.get("/api/v1/admin/imports/reconcile/previews/${started.previewId}") {
                                    header(HttpHeaders.Authorization, "Bearer admin-key")
                                }
                            poll.status shouldBe HttpStatusCode.OK
                            val parsed = MiruJson.decodeFromString<ReconcilePreviewResponse>(poll.bodyAsText())
                            parsed.status shouldBe ReconcilePreviewStatus.COMPLETED
                            preview = parsed
                        }
                        preview.shouldNotBeNull().summary.shouldNotBeNull().duplicateClusterCount shouldBe 2

                        // Paginated pairs endpoint + invalid query param validation
                        val badLimit =
                            client.get("/api/v1/admin/imports/reconcile/previews/${started.previewId}/pairs?limit=999") {
                                header(HttpHeaders.Authorization, "Bearer admin-key")
                            }
                        badLimit.status shouldBe HttpStatusCode.BadRequest

                        val pairsResp =
                            client.get("/api/v1/admin/imports/reconcile/previews/${started.previewId}/pairs?offset=0&limit=1") {
                                header(HttpHeaders.Authorization, "Bearer admin-key")
                            }
                        pairsResp.status shouldBe HttpStatusCode.OK
                        val page = MiruJson.decodeFromString<ReconcilePairsPageResponse>(pairsResp.bodyAsText())
                        page.total shouldBe 2
                        page.items shouldHaveSize 1

                        // Cross-manager lock blocks apply with 409 Conflict while another mutating import holds coordinator
                        val externalLease = coordinator.tryAcquire("Tautulli import", "tautulli:ext").shouldBeRight()
                        val conflictApply =
                            client.post("/api/v1/admin/imports/reconcile/apply") {
                                header(HttpHeaders.Authorization, "Bearer admin-key")
                                contentType(ContentType.Application.Json)
                                setBody("""{"previewId":"${started.previewId}"}""")
                            }
                        conflictApply.status shouldBe HttpStatusCode.Conflict
                        conflictApply.bodyAsText() shouldContain "Tautulli import"
                        externalLease.release()

                        // Now apply succeeds -> 202 Accepted -> COMPLETED
                        val applyResp =
                            client.post("/api/v1/admin/imports/reconcile/apply") {
                                header(HttpHeaders.Authorization, "Bearer admin-key")
                                contentType(ContentType.Application.Json)
                                setBody("""{"previewId":"${started.previewId}","excludedClusterIds":[]}""")
                            }
                        applyResp.status shouldBe HttpStatusCode.Accepted
                        val applyJob = MiruJson.decodeFromString<ReconcileApplyJobResponse>(applyResp.bodyAsText())

                        var finalApply: ReconcileApplyJobResponse? = null
                        eventually(5.seconds) {
                            val poll =
                                client.get("/api/v1/admin/imports/reconcile/jobs/${applyJob.jobId}") {
                                    header(HttpHeaders.Authorization, "Bearer admin-key")
                                }
                            poll.status shouldBe HttpStatusCode.OK
                            val parsed = MiruJson.decodeFromString<ReconcileApplyJobResponse>(poll.bodyAsText())
                            parsed.status shouldBe ReconcileApplyJobStatus.COMPLETED
                            finalApply = parsed
                        }
                        finalApply.shouldNotBeNull().report.shouldNotBeNull().playsRemoved shouldBe 2
                        coordinator.currentActiveOperation().shouldBeNull()

                        // Delete apply job -> 204
                        val delJob =
                            client.delete("/api/v1/admin/imports/reconcile/jobs/${applyJob.jobId}") {
                                header(HttpHeaders.Authorization, "Bearer admin-key")
                            }
                        delJob.status shouldBe HttpStatusCode.NoContent

                        // Preview TTL eviction
                        val secondPreview =
                            manager
                                .startPreview(StartReconcilePreviewRequest(includeSameServer = true))
                                .shouldBeRight()
                        eventually(5.seconds) {
                            manager.getPreview(secondPreview.previewId).shouldBeRight().status shouldBe
                                ReconcilePreviewStatus.COMPLETED
                        }
                        nowMs += 31L * 60L * 1000L
                        manager
                            .getPreview(secondPreview.previewId)
                            .shouldBeLeft()
                            .shouldBeInstanceOf<MiruError.NotFound>()
                    }
                } finally {
                    manager.stop()
                }
            }
        }

        test("ImportCli routes reconcile subcommand for --help, dry-run preview, and --apply") {
            withReconcileDb { handle, dbPath ->
                seedMultiServerHistory(handle)
                val env = mapOf("DB_ENGINE" to "sqlite", "SQLITE_PATH" to dbPath)

                // --help
                val helpOut = ByteArrayOutputStream()
                val helpErr = ByteArrayOutputStream()
                ImportCli.run(
                    args = listOf("reconcile", "--help"),
                    out = PrintStream(helpOut, true, StandardCharsets.UTF_8),
                    err = PrintStream(helpErr, true, StandardCharsets.UTF_8),
                    env = env,
                    hocon = null,
                ) shouldBe 0
                helpOut.toString(StandardCharsets.UTF_8) shouldContain "import reconcile"

                // Unknown option fails cleanly
                val badOut = ByteArrayOutputStream()
                val badErr = ByteArrayOutputStream()
                ImportCli.run(
                    args = listOf("reconcile", "--bogus"),
                    out = PrintStream(badOut, true, StandardCharsets.UTF_8),
                    err = PrintStream(badErr, true, StandardCharsets.UTF_8),
                    env = env,
                    hocon = null,
                ) shouldBe 1

                // Dry-run preview (no --apply) leaves plays untouched
                val dryOut = ByteArrayOutputStream()
                val dryErr = ByteArrayOutputStream()
                ImportCli.run(
                    args = listOf("reconcile", "--include-same-server", "--tolerance-seconds", "300"),
                    out = PrintStream(dryOut, true, StandardCharsets.UTF_8),
                    err = PrintStream(dryErr, true, StandardCharsets.UTF_8),
                    env = env,
                    hocon = null,
                ) shouldBe 0
                val dryText = dryOut.toString(StandardCharsets.UTF_8)
                dryText shouldContain "duplicateClusters:        3"
                dryText shouldContain "Dry-run only"

                // --apply removes all 3 duplicates
                val applyOut = ByteArrayOutputStream()
                val applyErr = ByteArrayOutputStream()
                ImportCli.run(
                    args = listOf("reconcile", "--include-same-server", "--apply"),
                    out = PrintStream(applyOut, true, StandardCharsets.UTF_8),
                    err = PrintStream(applyErr, true, StandardCharsets.UTF_8),
                    env = env,
                    hocon = null,
                ) shouldBe 0
                val applyText = applyOut.toString(StandardCharsets.UTF_8)
                applyText shouldContain "Duplicate reconciliation APPLIED:"
                applyText shouldContain "playsRemoved:            3"

                // Second preview finds 0 duplicates
                val afterOut = ByteArrayOutputStream()
                ImportCli.run(
                    args = listOf("reconcile", "--include-same-server"),
                    out = PrintStream(afterOut, true, StandardCharsets.UTF_8),
                    err = PrintStream(ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                    env = env,
                    hocon = null,
                ) shouldBe 0
                afterOut.toString(StandardCharsets.UTF_8) shouldContain "duplicateClusters:        0"
            }
        }

        test("does not flag same-server Live Miru device handoff (iOS to Android TV) even when includeSameServer=true") {
            withReconcileDb { handle, _ ->
                seedMultiServerHistory(handle)
                val history = ExposedPlaybackHistoryRepository(handle)
                val handoffBase = Instant.parse("2025-07-05T21:09:00Z").toEpochMilli()

                // Diana-style handoff: 31m 58s on Plezy iOS, paused while switching to Plezy Android TV for remaining 23m 7s
                history
                    .insert(
                        reconcilePlay(
                            id = "ph-handoff-ios",
                            serverId = "srv-plex",
                            userId = "u-plex-bob",
                            ratingKey = "p-mov-handoff",
                            title = "Top Gear Special",
                            year = 2003,
                            providerGuid = "tmdb://999001",
                            startedAtMs = handoffBase,
                            stoppedAtMs = handoffBase + 1_918_000L,
                            watchedDurationSec = 1_918,
                            streamTech = StreamTechRecord("direct_play", videoCodec = "h264", videoResolution = "sd"),
                            player = PlayerRecord(playerProduct = "Plezy", playerPlatform = "iOS"),
                            externalImportKey = null,
                        ),
                    ).shouldBeRight()
                history
                    .insert(
                        reconcilePlay(
                            id = "ph-handoff-tv",
                            serverId = "srv-plex",
                            userId = "u-plex-bob",
                            ratingKey = "p-mov-handoff",
                            title = "Top Gear Special",
                            year = 2003,
                            providerGuid = "tmdb://999001",
                            startedAtMs = handoffBase + 1_800_000L,
                            stoppedAtMs = handoffBase + 3_187_000L,
                            watchedDurationSec = 1_387,
                            streamTech = StreamTechRecord("direct_play", videoCodec = "h264", videoResolution = "sd"),
                            player = PlayerRecord(playerProduct = "Plezy", playerPlatform = "Android TV"),
                            externalImportKey = null,
                        ),
                    ).shouldBeRight()

                val service =
                    DuplicateReconciliationService(
                        historyReadRepository = ExposedHistoryReadRepository(handle),
                        playbackWriteRepository = ExposedPlaybackWriteRepository(handle),
                        mediaServerRepository = ExposedMediaServerRepository(handle),
                        userRepository = ExposedUserRepository(handle),
                        authAccountRepository = ExposedAuthAccountRepository(handle),
                    )
                val snapshot =
                    service
                        .scanDuplicates("p-handoff", StartReconcilePreviewRequest(includeSameServer = true))
                        .shouldBeRight()

                // Still only the 3 legitimate clusters (Inception cross-server, Dune cross-server, Bob live vs plex-native)
                snapshot.summary.duplicateClusterCount shouldBe 3
                snapshot.clusters.none { it.keeperId.startsWith("ph-handoff-") } shouldBe true
                snapshot.clusters.flatMap { it.loserIds }.none { it.startsWith("ph-handoff-") } shouldBe true
            }
        }
    })
