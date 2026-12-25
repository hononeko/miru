package app.hononeko.miru.importer.core

import app.hononeko.miru.adapter.FullMediaServerAdapter
import app.hononeko.miru.adapter.HistoryExportMode
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.importer.port.StartServerHistoryImportRequest
import app.hononeko.miru.importer.port.StartTracearrImportRequest
import app.hononeko.miru.importer.port.TracearrServerMappingRequest
import app.hononeko.miru.importer.port.TracearrServerTargetMode
import app.hononeko.miru.importer.server.MediaServerHistoryImportJobManager
import app.hononeko.miru.importer.server.MediaServerHistoryImporterService
import app.hononeko.miru.importer.tracearr.TracearrDataSource
import app.hononeko.miru.importer.tracearr.TracearrDataSourceFactory
import app.hononeko.miru.importer.tracearr.TracearrImportJobManager
import app.hononeko.miru.importer.tracearr.TracearrImporterService
import app.hononeko.miru.importer.tracearr.TracearrInspectSnapshot
import app.hononeko.miru.importer.tracearr.TracearrSourceHistoryRow
import app.hononeko.miru.importer.tracearr.TracearrSourceServer
import app.hononeko.miru.importer.tracearr.TracearrSourceUserIdentity
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryExclusionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

private suspend fun withTempDb(
    block: suspend (app.hononeko.miru.persistence.DatabaseHandle) -> Unit,
) {
    val dir = withContext(Dispatchers.IO) { Files.createTempDirectory("miru-mru287-test-") }
    val dbPath = dir.resolve("miru.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    try {
        block(handle)
    } finally {
        handle.close()
        dir.toFile().deleteRecursively()
    }
}

private suspend fun seedPlexAndSilo(handle: app.hononeko.miru.persistence.DatabaseHandle) {
    val servers = ExposedMediaServerRepository(handle)
    val users = ExposedUserRepository(handle)
    servers
        .upsert(
            MediaServerRecord(
                id = "srv-plex",
                slug = "plex-home",
                name = "Plex Home",
                serverType = "plex",
                machineId = "mach-plex",
                baseUrl = "http://plex.local:32400",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    servers
        .upsert(
            MediaServerRecord(
                id = "srv-plex-2",
                slug = "plex-backup",
                name = "Plex Backup",
                serverType = "plex",
                machineId = "mach-plex-2",
                baseUrl = "http://plex2.local:32400",
                createdAtMs = 2_000L,
                updatedAtMs = 2_000L,
            ),
        ).shouldBeRight()
    users
        .upsert(UserRecord("u-alice-1", "srv-plex", "100", "alice", createdAtMs = 1_000L, updatedAtMs = 1_000L))
        .shouldBeRight()
    users
        .upsert(UserRecord("u-alice-2", "srv-plex-2", "100", "alice", createdAtMs = 2_000L, updatedAtMs = 2_000L))
        .shouldBeRight()
}

private fun sparsePlay(
    id: String,
    serverId: String,
    userId: String,
    stoppedAtMs: Long,
    importKey: String,
    title: String = "Inception",
    ratingKey: String = "rk-inception",
): PlaybackHistoryRecord =
    PlaybackHistoryRecord(
        id = id,
        serverId = serverId,
        userId = userId,
        externalImportKey = importKey,
        media =
            MediaMetadataRecord(
                ratingKey = ratingKey,
                mediaType = "movie",
                title = title,
                year = 2010,
                durationMs = 7_200_000L,
                providerGuid = "tmdb://27205",
                librarySectionKey = "1",
            ),
        viewOffsetMs = 7_200_000L,
        watchedDurationSec = 7_200,
        completionPercent = 100.0,
        isWatched = true,
        streamTech = StreamTechRecord("direct_play"),
        player = PlayerRecord(),
        startedAtMs = stoppedAtMs - 7_200_000L,
        stoppedAtMs = stoppedAtMs,
    )

private fun richCanonicalPlay(
    sourcePlayId: String,
    stoppedAtMs: Long,
    title: String = "Inception",
    ratingKey: String = "rk-inception",
): CanonicalImportRecord.Play =
    CanonicalImportRecord.Play(
        sourcePlayId = sourcePlayId,
        userExternalId = "100",
        userName = "alice",
        media =
            CanonicalImportMedia(
                ratingKey = ratingKey,
                mediaType = "movie",
                title = title,
                year = 2010,
                durationMs = 7_200_000L,
            ),
        player =
            CanonicalImportPlayer(
                playerName = "Living Room",
                playerProduct = "Plex for Apple TV",
                playerPlatform = "tvOS",
                ipAddress = "10.0.0.5",
                location = "lan",
            ),
        streamTech =
            CanonicalImportStreamTech(
                streamDecision = "transcode",
                videoDecision = "transcode",
                audioDecision = "copy",
                hwTranscode = true,
                videoCodec = "h264",
                audioCodec = "aac",
                videoResolution = "1080p",
                bandwidthKbps = 8_500,
            ),
        viewOffsetMs = 6_800_000L,
        watchedDurationSec = 6_800,
        startedAtMs = stoppedAtMs - 6_800_000L,
        stoppedAtMs = stoppedAtMs,
    )

class SparsePlayUpgradeAndLiveDedupTest :
    FunSpec({
        test(
            "upgrades same-server sparse native play in place, preserves idempotency, " +
                "skips live Miru play, and stays isolated across servers",
        ) {
            withTempDb { handle ->
                seedPlexAndSilo(handle)
                val history = ExposedPlaybackHistoryRepository(handle)
                val readRepo = ExposedHistoryReadRepository(handle)
                val invalidations = AtomicInteger(0)
                val port =
                    MiruCanonicalHistoryImportPort(
                        mediaServerRepository = ExposedMediaServerRepository(handle),
                        userRepository = ExposedUserRepository(handle),
                        playbackHistoryRepository = ExposedPlaybackWriteRepository(handle),
                        authAccountRepository = ExposedAuthAccountRepository(handle),
                        onHistoryImported = { invalidations.incrementAndGet() },
                        historyReadRepository = readRepo,
                    )

                val t1 = Instant.parse("2025-07-01T20:00:00Z").toEpochMilli()
                val tLive = Instant.parse("2025-07-02T20:00:00Z").toEpochMilli()

                // 1) Sparse plex-native row on srv-plex
                history.insert(sparsePlay("ph-sparse-1", "srv-plex", "u-alice-1", t1, "plex-native:srv-plex:101")).shouldBeRight()
                // 2) Sparse plex-native row on srv-plex-2 (must NOT be touched by srv-plex import!)
                history
                    .insert(
                        sparsePlay(
                            "ph-sparse-other-srv",
                            "srv-plex-2",
                            "u-alice-2",
                            t1,
                            "plex-native:srv-plex-2:101",
                        ),
                    ).shouldBeRight()
                // 3) Live Miru play on srv-plex (external_import_key = null) -> must be skipped by Tier-2 semantic dedup!
                history
                    .insert(
                        sparsePlay("ph-live-1", "srv-plex", "u-alice-1", tLive, "temp")
                            .copy(
                                externalImportKey = null,
                                streamTech = StreamTechRecord("direct_play", videoCodec = "hevc"),
                                player = PlayerRecord(playerProduct = "Infuse", playerPlatform = "tvOS"),
                            ),
                    ).shouldBeRight()

                val manifest = CanonicalImportRecord.Manifest(source = "tautulli", exportedAtMs = tLive + 10_000L)
                val plays =
                    listOf(
                        richCanonicalPlay("ref-1", stoppedAtMs = t1 + 5_000L),
                        richCanonicalPlay("ref-live", stoppedAtMs = tLive + 3_000L),
                    )

                // Dry-run first: reports exact upgrade + semantic skip without mutating DB or invalidating
                val dryRes =
                    port
                        .importRecords(
                            records = sequenceOf(manifest) + plays.asSequence(),
                            options =
                                CanonicalImportOptions(
                                    serverId = "srv-plex",
                                    dryRun = true,
                                    upgradeSparsePlays = true,
                                    deduplicateCrossServer = true,
                                ),
                        ).shouldBeRight()
                dryRes.playsUpgraded shouldBe 1
                dryRes.playsImported shouldBe 0
                dryRes.playsSkippedSemanticDuplicate shouldBe 1
                invalidations.get() shouldBe 0
                readRepo.countSparseNativePlaysByServer("srv-plex").shouldBeRight() shouldBe 1L

                // Real run: upgrades ph-sparse-1 in place, skips ref-live semantically, leaves srv-plex-2 untouched, invalidates!
                val realRes =
                    port
                        .importRecords(
                            records = sequenceOf(manifest) + plays.asSequence(),
                            options =
                                CanonicalImportOptions(
                                    serverId = "srv-plex",
                                    dryRun = false,
                                    upgradeSparsePlays = true,
                                    deduplicateCrossServer = true,
                                ),
                        ).shouldBeRight()
                realRes.playsUpgraded shouldBe 1
                realRes.playsImported shouldBe 0
                realRes.playsSkippedSemanticDuplicate shouldBe 1
                invalidations.get() shouldBe 1
                readRepo.countSparseNativePlaysByServer("srv-plex").shouldBeRight() shouldBe 0L
                readRepo.countSparseNativePlaysByServer("srv-plex-2").shouldBeRight() shouldBe 1L

                val upgradedRow = history.findById("ph-sparse-1").shouldBeRight().shouldNotBeNull()
                upgradedRow.externalImportKey shouldBe "tautulli:srv-plex:ref-1"
                upgradedRow.streamTech.videoCodec shouldBe "h264"
                upgradedRow.player.playerProduct shouldBe "Plex for Apple TV"
                upgradedRow.watchedDurationSec shouldBe 6_800

                // Tier-1 re-import idempotency: running Tautulli again skips ref-1 via exact key and ref-live via semantic dedup
                val reimportRes =
                    port
                        .importRecords(
                            records = sequenceOf(manifest) + plays.asSequence(),
                            options =
                                CanonicalImportOptions(
                                    serverId = "srv-plex",
                                    dryRun = false,
                                    upgradeSparsePlays = true,
                                    deduplicateCrossServer = true,
                                ),
                        ).shouldBeRight()
                reimportRes.playsUpgraded shouldBe 0
                reimportRes.playsImported shouldBe 0
                reimportRes.playsSkippedExactDuplicate shouldBe 1
                reimportRes.playsSkippedSemanticDuplicate shouldBe 1

                // Tier-2 native re-import skip: re-running plex-native must skip upgraded row semantically and NOT create a duplicate
                val nativeManifest = CanonicalImportRecord.Manifest(source = "plex-native", exportedAtMs = tLive + 20_000L)
                val nativeReimport =
                    port
                        .importRecords(
                            records = sequenceOf(nativeManifest, richCanonicalPlay("101", stoppedAtMs = t1)),
                            options =
                                CanonicalImportOptions(
                                    serverId = "srv-plex",
                                    dryRun = false,
                                    upgradeSparsePlays = true,
                                    deduplicateCrossServer = true,
                                ),
                        ).shouldBeRight()
                nativeReimport.playsImported shouldBe 0
                nativeReimport.playsUpgraded shouldBe 0
                nativeReimport.playsSkippedSemanticDuplicate shouldBe 1
            }
        }

        test(
            "nearest-timestamp disambiguation upgrades unambiguous closest sparse row " +
                "and skips true ambiguity without duplicating",
        ) {
            withTempDb { handle ->
                seedPlexAndSilo(handle)
                val history = ExposedPlaybackHistoryRepository(handle)
                val port =
                    MiruCanonicalHistoryImportPort(
                        mediaServerRepository = ExposedMediaServerRepository(handle),
                        userRepository = ExposedUserRepository(handle),
                        playbackHistoryRepository = ExposedPlaybackWriteRepository(handle),
                        historyReadRepository = ExposedHistoryReadRepository(handle),
                    )

                val tBase = Instant.parse("2025-08-01T18:00:00Z").toEpochMilli()
                // Unambiguous pair: sparse A at tBase, sparse B at tBase + 120s; incoming at tBase + 3s (closest=3s<=10s, second=117s>=60s)
                history
                    .insert(sparsePlay("ph-unambig-a", "srv-plex", "u-alice-1", tBase, "plex-native:srv-plex:u1"))
                    .shouldBeRight()
                history
                    .insert(
                        sparsePlay("ph-unambig-b", "srv-plex", "u-alice-1", tBase + 120_000L, "plex-native:srv-plex:u2"),
                    ).shouldBeRight()

                // Ambiguous pair: two sparse rows 15s apart for a different movie; incoming right in the middle (7s from each)
                val tAmbig = Instant.parse("2025-08-05T18:00:00Z").toEpochMilli()
                history
                    .insert(
                        sparsePlay(
                            "ph-ambig-a",
                            "srv-plex",
                            "u-alice-1",
                            tAmbig,
                            "plex-native:srv-plex:a1",
                            title = "Dune",
                            ratingKey = "rk-dune",
                        ).let { it.copy(media = it.media.copy(year = 2021, providerGuid = "tmdb://438631")) },
                    ).shouldBeRight()
                history
                    .insert(
                        sparsePlay(
                            "ph-ambig-b",
                            "srv-plex",
                            "u-alice-1",
                            tAmbig + 15_000L,
                            "plex-native:srv-plex:a2",
                            title = "Dune",
                            ratingKey = "rk-dune",
                        ).let { it.copy(media = it.media.copy(year = 2021, providerGuid = "tmdb://438631")) },
                    ).shouldBeRight()

                val manifest = CanonicalImportRecord.Manifest(source = "tautulli", exportedAtMs = tAmbig + 60_000L)
                val incoming =
                    listOf(
                        richCanonicalPlay("ref-u1", stoppedAtMs = tBase + 3_000L),
                        richCanonicalPlay("ref-ambig", stoppedAtMs = tAmbig + 7_000L, title = "Dune", ratingKey = "rk-dune")
                            .let { it.copy(media = it.media.copy(year = 2021)) },
                    )

                val res =
                    port
                        .importRecords(
                            records = sequenceOf(manifest) + incoming.asSequence(),
                            options =
                                CanonicalImportOptions(
                                    serverId = "srv-plex",
                                    dryRun = false,
                                    upgradeSparsePlays = true,
                                    deduplicateCrossServer = true,
                                ),
                        ).shouldBeRight()

                res.playsUpgraded shouldBe 1
                res.playsImported shouldBe 0
                res.playsSkippedSemanticDuplicate shouldBe 1
                res.warnings shouldHaveSize 1
                res.warnings.single() shouldContain "ambiguous"

                // ph-unambig-a upgraded, ph-unambig-b untouched, ph-ambig-a & ph-ambig-b both untouched (no 3rd Dune row)
                history
                    .findById("ph-unambig-a")
                    .shouldBeRight()
                    .shouldNotBeNull()
                    .externalImportKey shouldBe "tautulli:srv-plex:ref-u1"
                history
                    .findById("ph-unambig-b")
                    .shouldBeRight()
                    .shouldNotBeNull()
                    .externalImportKey shouldBe "plex-native:srv-plex:u2"
                ExposedHistoryReadRepository(handle).countSparseNativePlaysByServer("srv-plex").shouldBeRight() shouldBe 3L
            }
        }

        test(
            "Tracearr inspect surfaces sparseNativePlayCount, sparse-count service works by slug, " +
                "and ImportOperationCoordinator blocks concurrent mutating jobs",
        ) {
            withTempDb { handle ->
                seedPlexAndSilo(handle)
                val history = ExposedPlaybackHistoryRepository(handle)
                val t1 = Instant.parse("2025-07-01T20:00:00Z").toEpochMilli()
                history.insert(sparsePlay("ph-s1", "srv-plex", "u-alice-1", t1, "plex-native:srv-plex:1")).shouldBeRight()

                val port =
                    MiruCanonicalHistoryImportPort(
                        mediaServerRepository = ExposedMediaServerRepository(handle),
                        userRepository = ExposedUserRepository(handle),
                        playbackHistoryRepository = ExposedPlaybackWriteRepository(handle),
                        historyReadRepository = ExposedHistoryReadRepository(handle),
                    )

                val gate = CompletableDeferred<Unit>()
                val started = CompletableDeferred<Unit>()
                val fakeTracearrSource =
                    object : TracearrDataSource {
                        override suspend fun inspect(): Either<MiruError, TracearrInspectSnapshot> =
                            Either.Right(
                                TracearrInspectSnapshot(
                                    tracearrVersion = "1.4.0",
                                    servers = listOf(TracearrSourceServer("t-1", "Plex Home", "plex", historical = false)),
                                ),
                            )

                        override suspend fun fetchUsers(
                            onRateLimitWait: (Long) -> Unit,
                        ): Either<MiruError, List<TracearrSourceUserIdentity>> {
                            started.complete(Unit)
                            gate.await()
                            return Either.Right(emptyList())
                        }

                        override suspend fun streamHistory(
                            tracearrServerId: String,
                            sinceMs: Long?,
                            onRateLimitWait: (Long) -> Unit,
                            onRow: suspend (TracearrSourceHistoryRow) -> Either<MiruError, Unit>,
                        ): Either<MiruError, Unit> = Either.Right(Unit)

                        override fun close() = Unit
                    }

                val tracearrService =
                    TracearrImporterService(
                        dataSourceFactory = TracearrDataSourceFactory { _, _ -> Either.Right(fakeTracearrSource) },
                        importPort = port,
                    )
                val inspectResp = tracearrService.inspect(fakeTracearrSource).shouldBeRight()
                inspectResp.miruServers.single { it.id == "srv-plex" }.sparseNativePlayCount shouldBe 1L
                inspectResp.miruServers.single { it.id == "srv-plex-2" }.sparseNativePlayCount shouldBe 0L

                val adapter = mockk<FullMediaServerAdapter>()
                every { adapter.capabilities } returns MediaServerCapabilities(historyExportMode = HistoryExportMode.PER_PLAY_LOG)
                every { adapter.historyExport } returns adapter
                coEvery { adapter.probePlaybackHistoryAvailability() } returns Either.Right(Unit)
                val serverHistoryService =
                    MediaServerHistoryImporterService(
                        mediaServerRepository = ExposedMediaServerRepository(handle),
                        adapterResolver =
                            object : ServerAdapterResolver {
                                override suspend fun adapterForServer(serverId: String?): MediaServerAdapter? =
                                    if (serverId == "srv-plex") adapter else null

                                override suspend fun activeServerAdapters(): List<Pair<String?, MediaServerAdapter>> =
                                    listOf("srv-plex" to adapter)
                            },
                        importPort = port,
                        userRepository = ExposedUserRepository(handle),
                        libraryRepository = ExposedLibraryRepository(handle),
                        libraryExclusionRepository = ExposedLibraryExclusionRepository(handle),
                        activeSessionRepository = ExposedActiveSessionRepository(handle),
                    )
                val countResp = serverHistoryService.countSparseNativePlays("plex-home").shouldBeRight()
                countResp.serverId shouldBe "srv-plex"
                countResp.sparseNativePlayCount shouldBe 1L

                // Shared ImportOperationCoordinator rejects concurrent mutating ServerHistory job while Tracearr mutating job runs
                val coordinator = ImportOperationCoordinator()
                val tracearrJobs = TracearrImportJobManager(tracearrService, importCoordinator = coordinator)
                val serverJobs = MediaServerHistoryImportJobManager(serverHistoryService, importCoordinator = coordinator)
                try {
                    val runningTracearr =
                        tracearrJobs
                            .startJob(
                                StartTracearrImportRequest(
                                    baseUrl = "http://tracearr.local",
                                    apiToken = "tok",
                                    dryRun = false,
                                    serverMappings =
                                        listOf(
                                            TracearrServerMappingRequest("t-1", TracearrServerTargetMode.EXISTING_SERVER, "srv-plex"),
                                        ),
                                ),
                            ).shouldBeRight()
                    started.await()

                    val conflict =
                        serverJobs
                            .startJob("srv-plex", StartServerHistoryImportRequest(dryRun = false))
                            .shouldBeLeft()
                            .shouldBeInstanceOf<MiruError.Conflict>()
                    conflict.message shouldContain "Tracearr import"

                    gate.complete(Unit)
                    tracearrJobs.cancelOrDeleteJob(runningTracearr.jobId).shouldBeRight()
                    coordinator.currentActiveOperation() shouldBe null
                } finally {
                    gate.complete(Unit)
                    tracearrJobs.stop()
                    serverJobs.stop()
                }
            }
        }

        test(
            "deduplicateWithinImport=false preserves overlapping plays inside a single Tautulli/Tracearr import " +
                "while still deduplicating against pre-existing Miru plays",
        ) {
            withTempDb { handle ->
                seedPlexAndSilo(handle)
                val history = ExposedPlaybackHistoryRepository(handle)
                val tExisting = Instant.parse("2025-09-01T20:00:00Z").toEpochMilli()
                val tFresh = Instant.parse("2025-09-05T20:00:00Z").toEpochMilli()

                // One pre-existing live-polled play of Inception at tExisting
                history
                    .insert(
                        sparsePlay("ph-live-1", "srv-plex", "u-alice-1", tExisting, "plex-native:srv-plex:live")
                            .copy(externalImportKey = null),
                    ).shouldBeRight()

                val port =
                    MiruCanonicalHistoryImportPort(
                        mediaServerRepository = ExposedMediaServerRepository(handle),
                        userRepository = ExposedUserRepository(handle),
                        playbackHistoryRepository = ExposedPlaybackWriteRepository(handle),
                        historyReadRepository = ExposedHistoryReadRepository(handle),
                    )
                val manifest = CanonicalImportRecord.Manifest(source = "tautulli", exportedAtMs = tFresh + 120_000L)

                // Three incoming plays:
                // 1) Overlaps pre-existing live play at tExisting -> MUST be skipped as semantic duplicate
                // 2) & 3) Two overlapping plays of a fresh movie (Akira) within the same Tautulli DB -> BOTH preserved
                val incoming =
                    listOf(
                        richCanonicalPlay("ref-live-dup", stoppedAtMs = tExisting + 5_000L),
                        richCanonicalPlay(
                            "ref-akira-1",
                            stoppedAtMs = tFresh,
                            title = "Akira",
                            ratingKey = "rk-akira",
                        ).let { it.copy(media = it.media.copy(year = 1988), startedAtMs = tFresh - 5_000_000L) },
                        richCanonicalPlay(
                            "ref-akira-2",
                            stoppedAtMs = tFresh - 3_600_000L,
                            title = "Akira",
                            ratingKey = "rk-akira",
                        ).let { it.copy(media = it.media.copy(year = 1988), startedAtMs = tFresh - 8_600_000L) },
                    )

                val result =
                    port
                        .importRecords(
                            records = sequenceOf(manifest) + incoming.asSequence(),
                            options =
                                CanonicalImportOptions(
                                    serverId = "srv-plex",
                                    dryRun = false,
                                    upgradeSparsePlays = true,
                                    deduplicateCrossServer = true,
                                    deduplicateWithinImport = false,
                                ),
                        ).shouldBeRight()

                result.playsImported shouldBe 2
                result.playsSkippedSemanticDuplicate shouldBe 1
                result.playsUpgraded shouldBe 0
            }
        }
    })
