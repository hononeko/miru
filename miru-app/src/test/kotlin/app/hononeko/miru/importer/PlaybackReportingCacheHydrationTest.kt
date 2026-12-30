package app.hononeko.miru.importer

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.playbackreporting.PlaybackReportingImporterService
import app.hononeko.miru.importer.port.PlaybackReportingImportOptions
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.nio.file.Files

class PlaybackReportingCacheHydrationTest :
    FunSpec({
        test("findCachedMediaHints hydrates real media_items_cache rows and enriches Playback Reporting imports end-to-end") {
            val dir = Files.createTempDirectory("miru-pr-hydration-")
            try {
                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight().use { handle ->
                    val serverRepo = ExposedMediaServerRepository(handle)
                    val userRepo = ExposedUserRepository(handle)
                    val historyRepo = ExposedPlaybackHistoryRepository(handle)
                    val libraryRepo = ExposedLibraryRepository(handle)

                    serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "jf-1",
                                name = "Home Jellyfin",
                                serverType = "jellyfin",
                                machineId = "mach-jf-1",
                                baseUrl = "http://jellyfin.local:8096",
                                encryptedToken = null,
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    libraryRepo
                        .upsertSection(
                            LibrarySectionRecord(
                                serverId = "jf-1",
                                sectionKey = "shows",
                                title = "TV Shows",
                                sectionType = "show",
                                itemCount = 1,
                                lastSyncedAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    libraryRepo
                        .upsertMediaItems(
                            listOf(
                                MediaItemCacheRecord(
                                    serverId = "jf-1",
                                    ratingKey = "ep1111aaaa",
                                    sectionKey = "shows",
                                    mediaType = "episode",
                                    title = "Half Loop",
                                    parentTitle = "Season 1",
                                    grandparentTitle = "Severance",
                                    parentIndex = 1,
                                    mediaIndex = 2,
                                    year = 2022,
                                    thumbPath = "/Items/ep1111aaaa/Images/Primary",
                                    durationMs = 3_000_000L,
                                    providerGuid = "tmdb://999002",
                                    externalGuids = listOf("tmdb://999002", "tvdb://888002"),
                                    grandparentProviderGuid = "tmdb://95396",
                                    grandparentExternalGuids = listOf("tmdb://95396"),
                                    addedAtMs = 1_000L,
                                    updatedAtMs = 1_000L,
                                ),
                            ),
                        ).shouldBeRight()

                    val portWithoutRepo =
                        MiruCanonicalHistoryImportPort(
                            mediaServerRepository = serverRepo,
                            userRepository = userRepo,
                            playbackHistoryRepository = historyRepo,
                        )
                    portWithoutRepo.findCachedMediaHints("jf-1", listOf("ep1111aaaa")).shouldBeRight().shouldBeEmpty()

                    val port =
                        MiruCanonicalHistoryImportPort(
                            mediaServerRepository = serverRepo,
                            userRepository = userRepo,
                            playbackHistoryRepository = historyRepo,
                            mediaGraphReadRepository = libraryRepo,
                        )
                    port.findCachedMediaHints("jf-1", emptyList()).shouldBeRight().shouldBeEmpty()
                    val hint = port.findCachedMediaHints("jf-1", listOf("ep1111aaaa")).shouldBeRight()["ep1111aaaa"].shouldNotBeNull()
                    hint.sectionKey shouldBe "shows"
                    hint.durationMs shouldBe 3_000_000L
                    hint.year shouldBe 2022
                    hint.parentIndex shouldBe 1
                    hint.mediaIndex shouldBe 2
                    hint.thumbPath shouldBe "/Items/ep1111aaaa/Images/Primary"
                    hint.providerGuid shouldBe "tmdb://999002"
                    hint.externalGuids shouldBe listOf("tmdb://999002", "tvdb://888002")
                    hint.grandparentProviderGuid shouldBe "tmdb://95396"
                    hint.grandparentExternalGuids shouldBe listOf("tmdb://95396")

                    val tsv = dir.resolve("backup.tsv")
                    Files.writeString(
                        tsv,
                        listOf(
                            listOf(
                                "2025-01-15 20:00:00",
                                "u-1",
                                "EP11-11AA-AA",
                                "Episode",
                                "Severance - s01e02 - Half Loop",
                                "DirectPlay",
                                "Infuse",
                                "Apple TV",
                                "2700",
                            ).joinToString("\t"),
                            listOf(
                                "2025-01-15 21:00:00",
                                "u-1",
                                "short-item",
                                "Movie",
                                "Quick Click",
                                "DirectPlay",
                                "Web",
                                "Chrome",
                                "30",
                            ).joinToString("\t"),
                        ).joinToString("\n"),
                    )

                    val service = PlaybackReportingImporterService(importPort = port, defaultMinPlayDurationSeconds = 120)
                    val report =
                        service
                            .import(tsv, PlaybackReportingImportOptions(dryRun = false, serverId = "jf-1"))
                            .shouldBeRight()
                    report.historyImported shouldBe 1
                    report.historySkippedShort shouldBe 1
                    report.userSummaries.single().playsSkippedShort shouldBe 1

                    val saved = historyRepo.query(HistoryFilter(serverId = "jf-1")).shouldBeRight().items
                    saved shouldHaveSize 1
                    val play = saved.single()
                    play.media.durationMs shouldBe 3_000_000L
                    play.media.year shouldBe 2022
                    play.media.librarySectionKey shouldBe "shows"
                    play.media.thumbPath shouldBe "/Items/ep1111aaaa/Images/Primary"
                    play.media.parentIndex shouldBe 1
                    play.media.mediaIndex shouldBe 2
                    play.viewOffsetMs shouldBe 2_700_000L
                    play.isWatched shouldBe true
                    libraryRepo
                        .resolveMediaEntityIdsByExternalGuids("episode", listOf("tmdb://999002"))
                        .shouldBeRight()
                        .keys shouldBe setOf("tmdb://999002")
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
