package app.hononeko.miru.importer.server

import app.hononeko.miru.adapter.HistoryExportMode
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerHistoryEntry
import app.hononeko.miru.adapter.MediaServerHistoryPage
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.SharedPostgresContainer
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class ServerHistoryImporterPostgresIntegrationTest :
    FunSpec({
        var handle: DatabaseHandle? = null

        beforeSpec {
            handle =
                DatabaseFactory
                    .createAndMigrate(SharedPostgresContainer.createDatabaseConfig("miru_server_hist_import", maxPoolSize = 4))
                    .shouldBeRight()
        }

        afterSpec {
            handle?.close()
        }

        test("native server history preflight, bulk cache hydration, and cross-server semantic dedup work on PostgreSQL") {
            val db = checkNotNull(handle)
            val serverRepo = ExposedMediaServerRepository(db)
            val userRepo = ExposedUserRepository(db)
            val accountRepo = ExposedAuthAccountRepository(db)
            val libRepo = ExposedLibraryRepository(db)
            val writeRepo = ExposedPlaybackWriteRepository(db)
            val readRepo = ExposedHistoryReadRepository(db)

            serverRepo
                .upsert(
                    MediaServerRecord(
                        id = "pg-plex",
                        slug = "pg-plex",
                        name = "PG Plex",
                        serverType = "plex",
                        machineId = "pg-mid-p",
                        baseUrl = "http://plex:32400",
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                ).shouldBeRight()
            serverRepo
                .upsert(
                    MediaServerRecord(
                        id = "pg-silo",
                        slug = "pg-silo",
                        name = "PG Silo",
                        serverType = "silo",
                        machineId = "pg-mid-s",
                        baseUrl = "http://silo:8080",
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                ).shouldBeRight()
            userRepo.upsert(UserRecord("pg-u-plex", "pg-plex", "1001", "alice", null, null, null, true, null, 1L, 1L)).shouldBeRight()
            userRepo.upsert(UserRecord("pg-u-silo", "pg-silo", "p-alice", "alice", null, null, null, true, null, 1L, 1L)).shouldBeRight()
            accountRepo.insert(
                AuthAccountRecord(
                    id = "pg-acct-alice",
                    username = "alice",
                    usernameNormalized = "alice",
                    role = "ADMIN",
                    authProvider = "LOCAL",
                    passwordHash = "hash",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                ),
            ).shouldBeRight()
            accountRepo.replaceLinkedMediaUserIds("pg-acct-alice", setOf("pg-u-plex", "pg-u-silo"), 1L).shouldBeRight()

            libRepo.upsertSection(LibrarySectionRecord("pg-silo", "1", "Movies", "movie", 2, 0, 2, 0L, 0L, 1L, 1L)).shouldBeRight()
            libRepo.upsertMediaItems(
                listOf(
                    MediaItemCacheRecord(
                        serverId = "pg-silo",
                        ratingKey = "s-dune",
                        sectionKey = "1",
                        mediaType = "movie",
                        title = "Dune",
                        year = 2021,
                        durationMs = 9_000_000L,
                        addedAtMs = 1L,
                        updatedAtMs = 1L,
                        providerGuid = "tmdb://438631",
                    ),
                    MediaItemCacheRecord(
                        serverId = "pg-silo",
                        ratingKey = "s-tenet",
                        sectionKey = "1",
                        mediaType = "movie",
                        title = "Tenet",
                        year = 2020,
                        durationMs = 9_000_000L,
                        addedAtMs = 1L,
                        updatedAtMs = 1L,
                        providerGuid = "tmdb://577922",
                    ),
                ),
            ).shouldBeRight()

            val t0 = 1_750_000_000_000L
            writeRepo.insert(
                PlaybackHistoryRecord(
                    id = "pg-ph-plex-dune",
                    serverId = "pg-plex",
                    userId = "pg-u-plex",
                    media =
                        MediaMetadataRecord(
                            ratingKey = "p-dune",
                            mediaType = "movie",
                            title = "Dune",
                            year = 2021,
                            durationMs = 9_000_000L,
                            providerGuid = "tmdb://438631",
                        ),
                    viewOffsetMs = 9_000_000L,
                    watchedDurationSec = 9_000,
                    completionPercent = 100.0,
                    isWatched = true,
                    streamTech = StreamTechRecord("direct_play"),
                    player = PlayerRecord(playerName = "Apple TV"),
                    startedAtMs = t0,
                    stoppedAtMs = t0 + 9_000_000L,
                ),
            ).shouldBeRight()

            val siloAdapter =
                StubHistoryAdapter(
                    "silo",
                    MediaServerCapabilities.FULL.copy(historyExportMode = HistoryExportMode.PER_PLAY_LOG),
                ) { _, _, _, _ ->
                    MediaServerHistoryPage(
                        items =
                            listOf(
                                MediaServerHistoryEntry(
                                    sourcePlayId = "pg-sess-dup",
                                    userExternalId = "p-alice",
                                    userName = "alice",
                                    media = StreamMedia("s-dune", MediaType.MOVIE, "Dune", librarySectionId = "1"),
                                    startedAtMs = t0 + 30_000L,
                                    stoppedAtMs = t0 + 9_000_000L,
                                    watchedDurationSec = 8_970,
                                    reportedWatched = true,
                                ),
                                MediaServerHistoryEntry(
                                    sourcePlayId = "pg-sess-new",
                                    userExternalId = "p-alice",
                                    userName = "alice",
                                    media = StreamMedia("s-tenet", MediaType.MOVIE, "Tenet", librarySectionId = "1"),
                                    startedAtMs = t0 + 50_000_000L,
                                    stoppedAtMs = t0 + 59_000_000L,
                                    watchedDurationSec = 9_000,
                                    reportedWatched = true,
                                ),
                            ),
                    ).right()
                }

            val svc = createServerHistoryTestService(db, mapOf("pg-silo" to siloAdapter))
            val preflight = svc.inspectPreflight("pg-silo").shouldBeRight()
            preflight.deepSynced shouldBe true
            preflight.cachedItemCount shouldBe 2L
            preflight.unlinkedUsers shouldBe emptyList()

            val report =
                svc
                    .importServerHistory("pg-silo", ServerHistoryImportOptions(dryRun = false, deduplicateCrossServer = true))
                    .shouldBeRight()
            report.playsRead shouldBe 2
            report.playsImported shouldBe 1
            report.playsSkippedSemanticDuplicate shouldBe 1
            readRepo.query(HistoryFilter(serverId = "pg-silo")).shouldBeRight().totalCount shouldBe 1L
        }
    })
