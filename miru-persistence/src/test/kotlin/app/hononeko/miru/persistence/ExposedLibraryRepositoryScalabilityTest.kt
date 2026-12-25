package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.exposed.ExposedLibraryExclusionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemTechRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.LibraryAccessRepository
import app.hononeko.miru.persistence.repository.LibraryAnalyticsRepository
import app.hononeko.miru.persistence.repository.LibraryCatalogRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

class ExposedLibraryRepositoryScalabilityTest :
    FunSpec({
        test("narrow CQRS ports, CTE-scoped summarizeStorageRoi, and chunked history hydration work end to end") {
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(":memory:")).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle.database, handle.readDatabase)
                val userRepo = ExposedUserRepository(handle.database, handle.readDatabase)
                val writeRepo = ExposedPlaybackWriteRepository(handle.database, handle.readDatabase)
                val fullLibRepo = ExposedLibraryRepository(handle.database, handle.readDatabase)

                // Bind narrow CQRS ports independently to verify compile-time & runtime separation.
                val catalogPort: LibraryCatalogRepository = fullLibRepo
                val accessPort: LibraryAccessRepository = fullLibRepo
                val analyticsPort: LibraryAnalyticsRepository = fullLibRepo
                val graphPort: MediaGraphReadRepository = fullLibRepo

                val nowMs = 2_000_000_000_000L
                val windowFromMs = nowMs - 30L * 86_400_000L

                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            slug = "srv-1",
                            name = "Primary Plex",
                            serverType = "PLEX",
                            baseUrl = "http://localhost:32400",
                            machineId = "mach-1",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                userRepo
                    .upsert(
                        UserRecord(
                            id = "user-1",
                            serverId = "srv-1",
                            externalUserId = "ext-1",
                            username = "alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val exclusionRepo = ExposedLibraryExclusionRepository(handle.database, handle.readDatabase)
                catalogPort
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-1",
                            sectionKey = "sec-movies",
                            title = "Movies",
                            sectionType = "movie",
                            itemCount = 5,
                            totalSizeBytes = 40_000L,
                            updatedAtMs = nowMs,
                        ),
                    ).shouldBeRight()
                catalogPort
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-1",
                            sectionKey = "sec-excluded",
                            title = "Excluded",
                            sectionType = "movie",
                            itemCount = 1,
                            totalSizeBytes = 90_000L,
                            updatedAtMs = nowMs,
                        ),
                    ).shouldBeRight()
                exclusionRepo.replaceForServer("srv-1", setOf("sec-excluded"), excludedAtMs = nowMs).shouldBeRight()

                val items =
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "rk-1",
                            sectionKey = "sec-movies",
                            mediaType = "movie",
                            title = "Active Hit",
                            year = 2024,
                            durationMs = 6_000_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 10_000L, videoResolution = "4k"),
                            addedAtMs = windowFromMs - 10_000L,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "rk-2",
                            sectionKey = "sec-movies",
                            mediaType = "movie",
                            title = "Archived Classic",
                            year = 1995,
                            durationMs = 5_000_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 12_000L, videoResolution = "1080p"),
                            addedAtMs = windowFromMs - 90L * 86_400_000L,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "rk-3",
                            sectionKey = "sec-movies",
                            mediaType = "movie",
                            title = "Never Watched",
                            year = 2020,
                            durationMs = 4_000_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 8_000L, videoResolution = "1080p"),
                            addedAtMs = windowFromMs - 60L * 86_400_000L,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "rk-4",
                            sectionKey = "sec-movies",
                            mediaType = "movie",
                            title = "Fourth Movie",
                            year = 2021,
                            durationMs = 4_000_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 4_000L, videoResolution = "720p"),
                            addedAtMs = windowFromMs - 20_000L,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "rk-5",
                            sectionKey = "sec-movies",
                            mediaType = "movie",
                            title = "Fifth Movie",
                            year = 2022,
                            durationMs = 4_000_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 6_000L, videoResolution = "1080p"),
                            addedAtMs = windowFromMs - 20_000L,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "rk-excl",
                            sectionKey = "sec-excluded",
                            mediaType = "movie",
                            title = "Excluded Giant",
                            year = 2023,
                            durationMs = 7_000_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 90_000L, videoResolution = "4k"),
                            addedAtMs = windowFromMs - 20_000L,
                            updatedAtMs = nowMs,
                        ),
                    )
                catalogPort.upsertMediaItems(items).shouldBeRight()

                // Active play inside window (rk-1), archived play before window (rk-2), and play in excluded section.
                writeRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "p-active",
                            serverId = "srv-1",
                            userId = "user-1",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "rk-1",
                                    mediaType = "movie",
                                    title = "Active Hit",
                                    durationMs = 6_000_000L,
                                ),
                            viewOffsetMs = 3_600_000L,
                            watchedDurationSec = 3_600,
                            completionPercent = 95.0,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = PlayerRecord(playerName = "TV"),
                            startedAtMs = nowMs - 3_600_000L,
                            stoppedAtMs = nowMs - 1_000L,
                        ),
                    ).shouldBeRight()
                writeRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "p-archived",
                            serverId = "srv-1",
                            userId = "user-1",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "rk-2",
                                    mediaType = "movie",
                                    title = "Archived Classic",
                                    durationMs = 5_000_000L,
                                ),
                            viewOffsetMs = 1_800_000L,
                            watchedDurationSec = 1_800,
                            completionPercent = 85.0,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "transcode", hwTranscode = true),
                            player = PlayerRecord(playerName = "Web"),
                            startedAtMs = windowFromMs - 10L * 86_400_000L,
                            stoppedAtMs = windowFromMs - 10L * 86_400_000L + 1_800_000L,
                        ),
                    ).shouldBeRight()
                writeRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "p-excluded",
                            serverId = "srv-1",
                            userId = "user-1",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "rk-excl",
                                    mediaType = "movie",
                                    title = "Excluded Giant",
                                    durationMs = 7_000_000L,
                                ),
                            viewOffsetMs = 7_200_000L,
                            watchedDurationSec = 7_200,
                            completionPercent = 99.0,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = PlayerRecord(playerName = "TV"),
                            startedAtMs = nowMs - 7_200_000L,
                            stoppedAtMs = nowMs - 2_000L,
                        ),
                    ).shouldBeRight()

                // Verify CTE-scoped Storage ROI excludes sec-excluded and correctly classifies active/archive/never-played.
                val buckets =
                    analyticsPort
                        .summarizeStorageRoi(
                            serverId = "srv-1",
                            fromMs = windowFromMs,
                        ).shouldBeRight()

                assertSoftly {
                    buckets.none { it.sectionKey == "sec-excluded" } shouldBe true
                    buckets.sumOf { it.itemCount } shouldBe 5
                    buckets.sumOf { it.totalSizeBytes } shouldBe 40_000L
                    buckets.sumOf { it.activeSizeBytes } shouldBe 10_000L
                    buckets.sumOf { it.archiveSizeBytes } shouldBe 12_000L
                    buckets.sumOf { it.neverPlayedSizeBytes } shouldBe 18_000L
                    buckets.sumOf { it.playCount } shouldBe 1L
                    buckets.sumOf { it.watchDurationSec } shouldBe 3_600L
                }

                // Verify accessPort lookup on narrow interface.
                accessPort.findSectionKeyForRatingKey("srv-1", "rk-1").shouldBeRight() shouldBe "sec-movies"

                // Verify bounded chunked streaming hydration across 6 items with chunkSize = 2 (3 chunks).
                val chunkSizes = mutableListOf<Int>()
                val streamedKeys = mutableListOf<String>()
                graphPort
                    .forEachHistoryHydrationByServer(serverId = "srv-1", chunkSize = 2) { chunk ->
                        chunkSizes += chunk.size
                        streamedKeys += chunk.map { it.ratingKey }
                    }.shouldBeRight()

                chunkSizes shouldContainExactly listOf(2, 2, 2)
                streamedKeys shouldContainExactly listOf("rk-1", "rk-2", "rk-3", "rk-4", "rk-5", "rk-excl")

                val fullMap = graphPort.findHistoryHydrationByServer(serverId = "srv-1", chunkSize = 2).shouldBeRight()
                fullMap.keys shouldContainExactly setOf("rk-1", "rk-2", "rk-3", "rk-4", "rk-5", "rk-excl")
            } finally {
                handle.close()
            }
        }
    })
