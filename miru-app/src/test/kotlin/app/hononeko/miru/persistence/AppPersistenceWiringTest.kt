package app.hononeko.miru.persistence

import app.hononeko.miru.analytics.persistence.ExposedAnalyticsQueryRepository
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.importer.core.CanonicalImportMedia
import app.hononeko.miru.importer.core.CanonicalImportOptions
import app.hononeko.miru.importer.core.CanonicalImportPlayer
import app.hononeko.miru.importer.core.CanonicalImportRecord
import app.hononeko.miru.importer.core.CanonicalImportStreamTech
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.SessionFinalizationOutcome
import app.hononeko.miru.persistence.model.SessionFinalizationRequest
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.repository.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.persistence.repository.HistoryDimensionStore
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.nio.file.Path

class AppPersistenceWiringTest :
    FunSpec({
        var tempDir: Path? = null
        var handle: DatabaseHandle? = null

        fun requireHandle(): DatabaseHandle = checkNotNull(handle) { "SQLite handle not initialized" }

        beforeSpec {
            val dir = Files.createTempDirectory("miru-app-persistence-test-")
            tempDir = dir
            handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
        }

        afterSpec {
            handle?.close()
            tempDir?.toFile()?.deleteRecursively()
        }

        test("live session finalization and canonical import produce identical enriched records through unified pipeline") {
            DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(":memory:")).shouldBeRight().use { db ->
                val servers = ExposedMediaServerRepository(db)
                val users = ExposedUserRepository(db)
                val sessions = ExposedActiveSessionRepository(db)
                val dimensionStore = HistoryDimensionStore()
                val writeRepo = ExposedPlaybackWriteRepository(db, dimensionStore)
                val readRepo = ExposedHistoryReadRepository(db, dimensionStore)
                val analyticsRepo = ExposedAnalyticsQueryRepository(db.readDatabase, dimensionStore)

                servers
                    .upsert(
                        MediaServerRecord(
                            id = "srv-parity",
                            name = "Parity Plex",
                            serverType = "PLEX",
                            machineId = "mach-parity",
                            baseUrl = "http://parity.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                users
                    .upsert(
                        UserRecord(
                            id = "u-parity",
                            serverId = "srv-parity",
                            externalUserId = "42",
                            username = "alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val liveSession =
                    ActiveSessionRecord(
                        serverId = "srv-parity",
                        sessionKey = "live-sess-1",
                        userId = "u-parity",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "mv-42",
                                mediaType = "MOVIE",
                                title = "  Interstellar  ",
                                year = 2014,
                                librarySectionKey = "1",
                                durationMs = 10_000_000L,
                                providerGuid = "tmdb://157336",
                            ),
                        player =
                            PlayerRecord(
                                playerName = "Living Room",
                                playerPlatform = null,
                                playerProduct = "Plex for Apple TV",
                                playerMachineId = "atv-living",
                                location = "lan",
                            ),
                        streamTech =
                            StreamTechRecord(
                                streamDecision = "transcode",
                                videoDecision = "transcode",
                                audioDecision = "copy",
                                hwTranscode = true,
                                videoCodec = "hevc",
                                audioCodec = "eac3",
                                videoResolution = "4k",
                                container = "mkv",
                                transcodeVideoCodec = "h264",
                                transcodeContainer = "mp4",
                            ),
                        state = "playing",
                        viewOffsetMs = 9_600_000L,
                        startedAtMs = 1_750_000_000_000L,
                        lastSeenAtMs = 1_750_009_600_000L,
                    )
                sessions.upsert(liveSession).shouldBeRight()
                val liveOutcome =
                    writeRepo
                        .finalizeActiveSession(
                            request =
                                SessionFinalizationRequest(
                                    session = liveSession,
                                    stoppedAtMs = 1_750_009_600_000L,
                                    watchedDurationSec = 9_600,
                                    pausedDurationSec = 0,
                                    completionPercent = 96.0,
                                    isWatched = true,
                                    peakStreamTech = liveSession.streamTech,
                                    minPlayDurationSeconds = 30,
                                    resumeMergeWindowSeconds = 0,
                                    watchedThresholdPercent = 85,
                                ),
                            historyIdGenerator = { "live-hist-1" },
                        ).shouldBeRight()
                val liveInserted = (liveOutcome as SessionFinalizationOutcome.Inserted).record

                val importPort =
                    MiruCanonicalHistoryImportPort(
                        mediaServerRepository = servers,
                        userRepository = users,
                        playbackHistoryRepository = writeRepo,
                    )
                val importReport =
                    importPort
                        .importRecords(
                            records =
                                sequenceOf(
                                    CanonicalImportRecord.Manifest(
                                        source = "tautulli",
                                        exportedAtMs = 1_750_200_000_000L,
                                    ),
                                    CanonicalImportRecord.Play(
                                        sourcePlayId = "imp-42",
                                        userExternalId = "42",
                                        userName = "alice",
                                        media =
                                            CanonicalImportMedia(
                                                ratingKey = "mv-42",
                                                mediaType = "MOVIE",
                                                title = "  Interstellar  ",
                                                year = 2014,
                                                librarySectionKey = "1",
                                                durationMs = 10_000_000L,
                                                providerGuid = "tmdb://157336",
                                            ),
                                        player =
                                            CanonicalImportPlayer(
                                                playerName = "Living Room",
                                                playerPlatform = null,
                                                playerProduct = "Plex for Apple TV",
                                                playerMachineId = "atv-living",
                                                location = "lan",
                                            ),
                                        streamTech =
                                            CanonicalImportStreamTech(
                                                streamDecision = "transcode",
                                                videoDecision = "transcode",
                                                audioDecision = "copy",
                                                hwTranscode = true,
                                                videoCodec = "hevc",
                                                audioCodec = "eac3",
                                                videoResolution = "4k",
                                                container = "mkv",
                                                transcodeVideoCodec = "h264",
                                                transcodeContainer = "mp4",
                                            ),
                                        viewOffsetMs = 9_600_000L,
                                        watchedDurationSec = 9_600,
                                        startedAtMs = 1_750_100_000_000L,
                                        stoppedAtMs = 1_750_109_600_000L,
                                    ),
                                ),
                            options = CanonicalImportOptions(serverId = "srv-parity", watchedThresholdPercent = 85),
                        ).shouldBeRight()
                importReport.playsImported shouldBe 1

                val allPlays = readRepo.query(HistoryFilter(serverId = "srv-parity")).shouldBeRight().items
                allPlays.size shouldBe 2
                val liveRow = allPlays.first { it.id == "live-hist-1" }
                val importedRow = allPlays.first { it.id != "live-hist-1" }

                liveRow.media.title shouldBe liveInserted.media.title
                importedRow.media.title shouldBe liveRow.media.title
                importedRow.media.mediaType shouldBe liveRow.media.mediaType
                importedRow.media.providerGuid shouldBe liveRow.media.providerGuid
                importedRow.player.playerPlatform shouldBe liveRow.player.playerPlatform
                importedRow.player.playerPlatform shouldBe "tvOS"
                importedRow.primaryTranscodeCause shouldBe liveRow.primaryTranscodeCause
                importedRow.transcodeCauses shouldBe liveRow.transcodeCauses

                val dims =
                    analyticsRepo
                        .aggregateDailyDimensionStats(
                            serverId = "srv-parity",
                            userIds = null,
                            fromMs = 1_749_999_000_000L,
                            toMs = 1_750_200_000_000L,
                        ).shouldBeRight()
                dims.platforms["tvOS"]?.playCount shouldBe 2L
            }
        }

        include(appPersistenceContractSpec { requireHandle() })
    })
