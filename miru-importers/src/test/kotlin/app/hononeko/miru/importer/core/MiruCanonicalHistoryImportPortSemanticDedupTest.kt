package app.hononeko.miru.importer.core

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.DatabaseFactory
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
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.CanonicalMediaEntityLookupInput
import app.hononeko.miru.persistence.repository.ImportHistoryQueryRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import kotlin.io.path.absolutePathString

private const val T0 = 1_750_000_000_000L
private const val MIN_MS = 60_000L

class MiruCanonicalHistoryImportPortSemanticDedupTest :
    FunSpec({
        fun createTempDbPath(): String {
            val dir = Files.createTempDirectory("miru-semantic-dedup-test")
            return dir.resolve("miru.db").absolutePathString()
        }

        test("deduplicates cross-server plays for linked viewers while preserving richer rows and isolating unlinked users") {
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(createTempDbPath())).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                val accountRepo = ExposedAuthAccountRepository(handle)
                val writeRepo = ExposedPlaybackWriteRepository(handle)
                val readRepo = ExposedHistoryReadRepository(handle)
                val libraryRepo = ExposedLibraryRepository(handle)

                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex",
                            slug = "plex",
                            name = "Plex",
                            serverType = "plex",
                            machineId = "mach-plex",
                            baseUrl = "http://plex:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-silo",
                            slug = "silo",
                            name = "Silo",
                            serverType = "silo",
                            machineId = "mach-silo",
                            baseUrl = "http://silo:8080",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                userRepo
                    .upsert(
                        UserRecord(
                            id = "u-plex-alice",
                            serverId = "srv-plex",
                            externalUserId = "plex-alice",
                            username = "alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                userRepo
                    .upsert(
                        UserRecord(
                            id = "u-silo-alice",
                            serverId = "srv-silo",
                            externalUserId = "silo-alice",
                            username = "alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                userRepo
                    .upsert(
                        UserRecord(
                            id = "u-plex-bob",
                            serverId = "srv-plex",
                            externalUserId = "plex-bob",
                            username = "bob",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                userRepo
                    .upsert(
                        UserRecord(
                            id = "u-silo-bob",
                            serverId = "srv-silo",
                            externalUserId = "silo-bob",
                            username = "bob",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                // Link Alice across Plex and Silo; leave Bob unlinked
                accountRepo
                    .insert(
                        AuthAccountRecord(
                            id = "acct-alice",
                            username = "alice",
                            usernameNormalized = "alice",
                            role = "USER",
                            authProvider = "LOCAL",
                            passwordHash = "hash",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                accountRepo
                    .replaceLinkedMediaUserIds(
                        accountId = "acct-alice",
                        mediaUserIds = setOf("u-plex-alice", "u-silo-alice"),
                        createdAtMs = 1_000L,
                    ).shouldBeRight()

                // Sync Silo library so Silo ratingKeys resolve to the same canonical entities via GUID merge
                libraryRepo
                    .upsertSection(LibrarySectionRecord("srv-plex", "1", "Movies", "movie", 1, 0, 1, 0L, 0L, 1_000L, 1_000L))
                    .shouldBeRight()
                libraryRepo
                    .upsertSection(LibrarySectionRecord("srv-silo", "s-1", "Movies", "movie", 1, 0, 1, 0L, 0L, 1_000L, 1_000L))
                    .shouldBeRight()
                libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-plex",
                                ratingKey = "plex-dune",
                                sectionKey = "1",
                                mediaType = "movie",
                                title = "Dune",
                                year = 2021,
                                addedAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                                providerGuid = "tmdb://438631",
                            ),
                            MediaItemCacheRecord(
                                serverId = "srv-silo",
                                ratingKey = "silo-dune",
                                sectionKey = "s-1",
                                mediaType = "movie",
                                title = "Dune",
                                year = 2021,
                                addedAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                                providerGuid = "tmdb://438631",
                            ),
                        ),
                    ).shouldBeRight()

                // Seed rich Plex plays (Alice watched Dune + Bob watched Dune) and a live Silo play (externalImportKey = null)
                writeRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "ph-plex-alice-dune",
                            serverId = "srv-plex",
                            userId = "u-plex-alice",
                            externalImportKey = "tautulli:srv-plex:1001",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "plex-dune",
                                    mediaType = "movie",
                                    title = "Dune",
                                    year = 2021,
                                    durationMs = 155 * MIN_MS,
                                    providerGuid = "tmdb://438631",
                                ),
                            viewOffsetMs = 155 * MIN_MS,
                            watchedDurationSec = 9300,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech =
                                StreamTechRecord(
                                    streamDecision = "transcode",
                                    videoDecision = "transcode",
                                    videoCodec = "hevc",
                                    transcodeVideoCodec = "h264",
                                ),
                            player = PlayerRecord(playerName = "Apple TV 4K"),
                            startedAtMs = T0,
                            stoppedAtMs = T0 + 155 * MIN_MS,
                        ),
                    ).shouldBeRight()
                writeRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "ph-plex-bob-dune",
                            serverId = "srv-plex",
                            userId = "u-plex-bob",
                            externalImportKey = "tautulli:srv-plex:1002",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "plex-dune",
                                    mediaType = "movie",
                                    title = "Dune",
                                    year = 2021,
                                    durationMs = 155 * MIN_MS,
                                    providerGuid = "tmdb://438631",
                                ),
                            viewOffsetMs = 155 * MIN_MS,
                            watchedDurationSec = 9300,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "direct_play"),
                            player = PlayerRecord(playerName = "Chrome"),
                            startedAtMs = T0,
                            stoppedAtMs = T0 + 155 * MIN_MS,
                        ),
                    ).shouldBeRight()
                // Live Miru play on Silo (no externalImportKey)
                writeRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "ph-silo-live-alice",
                            serverId = "srv-silo",
                            userId = "u-silo-alice",
                            externalImportKey = null,
                            liveSessionKey = "live-sess-1",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "silo-dune",
                                    mediaType = "movie",
                                    title = "Dune",
                                    year = 2021,
                                    durationMs = 155 * MIN_MS,
                                    providerGuid = "tmdb://438631",
                                ),
                            viewOffsetMs = 155 * MIN_MS,
                            watchedDurationSec = 9300,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "direct_play"),
                            player = PlayerRecord(playerName = "Silo Web"),
                            startedAtMs = T0 + 10_000 * MIN_MS,
                            stoppedAtMs = T0 + 10_155 * MIN_MS,
                        ),
                    ).shouldBeRight()

                val port =
                    MiruCanonicalHistoryImportPort(
                        mediaServerRepository = serverRepo,
                        userRepository = userRepo,
                        playbackHistoryRepository = writeRepo,
                        authAccountRepository = accountRepo,
                        historyReadRepository = readRepo,
                    )

                val manifest =
                    CanonicalImportRecord.Manifest(
                        source = "silo_native",
                        exportedAtMs = T0 + 20_000 * MIN_MS,
                    )
                val siloDuneMedia =
                    CanonicalImportMedia(
                        ratingKey = "silo-dune",
                        mediaType = "movie",
                        title = "Dune",
                        year = 2021,
                        librarySectionKey = "s-1",
                    )
                val records =
                    sequenceOf(
                        manifest,
                        // 1. Alice cross-server dup of Plex Dune (point near stop, no GUID — resolved via media_entity_keys)
                        CanonicalImportRecord.Play(
                            sourcePlayId = "silo-play-1",
                            userExternalId = "silo-alice",
                            userName = "alice",
                            media = siloDuneMedia,
                            startedAtMs = T0 + 154 * MIN_MS,
                            stoppedAtMs = T0 + 154 * MIN_MS,
                        ),
                        // 2. Alice same-server dup of live Miru Silo play
                        CanonicalImportRecord.Play(
                            sourcePlayId = "silo-play-2",
                            userExternalId = "silo-alice",
                            userName = "alice",
                            media = siloDuneMedia,
                            startedAtMs = T0 + 10_001 * MIN_MS,
                            stoppedAtMs = T0 + 10_155 * MIN_MS,
                        ),
                        // 3. Alice genuine new Silo play (different time window)
                        CanonicalImportRecord.Play(
                            sourcePlayId = "silo-play-3",
                            userExternalId = "silo-alice",
                            userName = "alice",
                            media = siloDuneMedia,
                            startedAtMs = T0 + 20_000 * MIN_MS,
                            stoppedAtMs = T0 + 20_155 * MIN_MS,
                        ),
                        // 4. Bob is UNLINKED -> same Dune window as Plex Bob is NOT collapsed cross-server
                        CanonicalImportRecord.Play(
                            sourcePlayId = "silo-play-4",
                            userExternalId = "silo-bob",
                            userName = "bob",
                            media = siloDuneMedia,
                            startedAtMs = T0 + 1 * MIN_MS,
                            stoppedAtMs = T0 + 155 * MIN_MS,
                        ),
                        // 5. Excluded library section
                        CanonicalImportRecord.Play(
                            sourcePlayId = "silo-play-excl",
                            userExternalId = "silo-alice",
                            userName = "alice",
                            media =
                                CanonicalImportMedia(
                                    ratingKey = "silo-homevid",
                                    mediaType = "movie",
                                    title = "Home Video",
                                    librarySectionKey = "s-excluded",
                                ),
                            startedAtMs = T0 + 30_000 * MIN_MS,
                            stoppedAtMs = T0 + 30_010 * MIN_MS,
                        ),
                        // 6. Missing timestamp (e.g. Jellyfin stock Played=true without LastPlayedDate)
                        CanonicalImportRecord.Play(
                            sourcePlayId = "silo-play-notime",
                            userExternalId = "silo-alice",
                            userName = "alice",
                            media =
                                CanonicalImportMedia(
                                    ratingKey = "silo-notime",
                                    mediaType = "movie",
                                    title = "No Date Movie",
                                    librarySectionKey = "s-1",
                                ),
                            missingTimestamp = true,
                            startedAtMs = 0L,
                            stoppedAtMs = 0L,
                        ),
                        // 7. Malformed play (missing title)
                        CanonicalImportRecord.Play(
                            sourcePlayId = "silo-play-bad",
                            userExternalId = "silo-bob",
                            userName = "bob",
                            media =
                                CanonicalImportMedia(
                                    ratingKey = "silo-bad",
                                    mediaType = "movie",
                                    title = "   ",
                                    librarySectionKey = "s-1",
                                ),
                            startedAtMs = T0 + 40_000 * MIN_MS,
                            stoppedAtMs = T0 + 40_010 * MIN_MS,
                        ),
                    )

                val baseOptions =
                    CanonicalImportOptions(
                        serverId = "srv-silo",
                        dryRun = true,
                        deduplicateCrossServer = true,
                        excludedSectionKeys = setOf("s-excluded"),
                    )

                // Dry-run must match real run counts AND perform zero DB writes
                val dryResult = port.importRecords(records, baseOptions).shouldBeRight()
                dryResult.dryRun shouldBe true
                dryResult.playsRead shouldBe 7
                dryResult.playsImported shouldBe 2
                dryResult.playsSkippedExactDuplicate shouldBe 0
                dryResult.playsSkippedSemanticDuplicate shouldBe 2
                dryResult.playsSkippedDuplicate shouldBe 2
                dryResult.playsSkippedExcludedLibrary shouldBe 1
                dryResult.playsSkippedMissingTimestamp shouldBe 1
                dryResult.malformedPlays shouldBe 1
                dryResult.usersUpserted shouldBe 0
                readRepo.query(HistoryFilter(serverId = "srv-silo")).shouldBeRight().totalCount shouldBe 1L

                val dryAlice = dryResult.userSummaries.single { it.externalUserId == "silo-alice" }
                dryAlice.userId shouldBe "u-silo-alice"
                dryAlice.linkedAccountId shouldBe "acct-alice"
                dryAlice.playsImported shouldBe 1
                dryAlice.playsSkippedSemanticDuplicate shouldBe 2
                dryAlice.playsSkippedExcludedLibrary shouldBe 1
                dryAlice.playsSkippedMissingTimestamp shouldBe 1

                val dryBob = dryResult.userSummaries.single { it.externalUserId == "silo-bob" }
                dryBob.userId shouldBe "u-silo-bob"
                dryBob.linkedAccountId shouldBe null
                dryBob.playsImported shouldBe 1
                dryBob.malformedPlays shouldBe 1

                // Real import produces exact same counts and preserves Plex's rich transcode metadata
                val realResult = port.importRecords(records, baseOptions.copy(dryRun = false)).shouldBeRight()
                realResult.playsImported shouldBe 2
                realResult.playsSkippedSemanticDuplicate shouldBe 2
                realResult.playsSkippedExcludedLibrary shouldBe 1
                realResult.playsSkippedMissingTimestamp shouldBe 1
                realResult.malformedPlays shouldBe 1
                readRepo.query(HistoryFilter(serverId = "srv-silo")).shouldBeRight().totalCount shouldBe 3L
                val preservedPlexRow = readRepo.findById("ph-plex-alice-dune").shouldBeRight()
                preservedPlexRow?.streamTech?.streamDecision shouldBe "transcode"
                preservedPlexRow?.player?.playerName shouldBe "Apple TV 4K"

                // Re-running import hits Tier-1 exact duplicates on the 2 newly imported plays
                val rerunResult = port.importRecords(records, baseOptions.copy(dryRun = false)).shouldBeRight()
                rerunResult.playsImported shouldBe 0
                rerunResult.playsSkippedExactDuplicate shouldBe 2
                rerunResult.playsSkippedSemanticDuplicate shouldBe 2
            } finally {
                handle.close()
            }
        }

        test("deduplicates brand-new media across batch boundaries and keeps deduplicateCrossServer=false backward-compatible") {
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(createTempDbPath())).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                val readRepo = ExposedHistoryReadRepository(handle)

                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            slug = "plex-1",
                            name = "Plex",
                            serverType = "plex",
                            machineId = "mach-1",
                            baseUrl = "http://plex:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                userRepo
                    .upsert(
                        UserRecord(
                            id = "u-1",
                            serverId = "srv-1",
                            externalUserId = "ext-1",
                            username = "alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                // Verify direct MiruCanonicalHistoryImportPort wiring with historyReadRepository works end-to-end
                val cliPort =
                    MiruCanonicalHistoryImportPort(
                        mediaServerRepository = serverRepo,
                        userRepository = userRepo,
                        playbackHistoryRepository = ExposedPlaybackHistoryRepository(handle),
                        authAccountRepository = ExposedAuthAccountRepository(handle),
                        historyReadRepository = ExposedHistoryReadRepository(handle),
                    )
                val manifest = CanonicalImportRecord.Manifest(source = "plex_native", exportedAtMs = T0 + 10_000 * MIN_MS)

                // Two plays of a brand-new movie (not in media_entities yet) split across batchSize = 1
                val batchBoundaryStream =
                    sequenceOf(
                        manifest,
                        CanonicalImportRecord.Play(
                            sourcePlayId = "p-1",
                            userExternalId = "ext-1",
                            userName = "alice",
                            media = CanonicalImportMedia(ratingKey = "rk-new", mediaType = "movie", title = "Brand New Movie", year = 2025),
                            startedAtMs = T0,
                            stoppedAtMs = T0 + 100 * MIN_MS,
                        ),
                        CanonicalImportRecord.Play(
                            sourcePlayId = "p-2",
                            userExternalId = "ext-1",
                            userName = "alice",
                            media = CanonicalImportMedia(ratingKey = "rk-new", mediaType = "movie", title = "Brand New Movie", year = 2025),
                            startedAtMs = T0 + 2 * MIN_MS,
                            stoppedAtMs = T0 + 101 * MIN_MS,
                        ),
                    )
                val dedupResult =
                    cliPort
                        .importRecords(
                            records = batchBoundaryStream,
                            options =
                                CanonicalImportOptions(
                                    serverId = "srv-1",
                                    batchSize = 1,
                                    deduplicateCrossServer = true,
                                ),
                        ).shouldBeRight()
                dedupResult.playsImported shouldBe 1
                dedupResult.playsSkippedSemanticDuplicate shouldBe 1
                dedupResult.userSummaries shouldHaveSize 1

                // With default deduplicateCrossServer = false, overlapping play with distinct sourcePlayId is imported
                val legacyStream =
                    sequenceOf(
                        CanonicalImportRecord.Manifest(source = "tautulli", exportedAtMs = T0 + 10_000 * MIN_MS),
                        CanonicalImportRecord.Play(
                            sourcePlayId = "tautulli-99",
                            userExternalId = "ext-1",
                            userName = "alice",
                            media = CanonicalImportMedia(ratingKey = "rk-new", mediaType = "movie", title = "Brand New Movie", year = 2025),
                            startedAtMs = T0 + 1 * MIN_MS,
                            stoppedAtMs = T0 + 100 * MIN_MS,
                        ),
                    )
                val legacyResult =
                    cliPort
                        .importRecords(
                            records = legacyStream,
                            options = CanonicalImportOptions(serverId = "srv-1"),
                        ).shouldBeRight()
                legacyResult.playsImported shouldBe 1
                legacyResult.playsSkippedSemanticDuplicate shouldBe 0
                readRepo.query(HistoryFilter(serverId = "srv-1")).shouldBeRight().totalCount shouldBe 2L
            } finally {
                handle.close()
            }
        }

        test("preserves back-to-back 3-minute song repeats and deduplicates episodes via secondary grandparentExternalGuids") {
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(createTempDbPath())).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                val accountRepo = ExposedAuthAccountRepository(handle)
                val writeRepo = ExposedPlaybackWriteRepository(handle)
                val readRepo = ExposedHistoryReadRepository(handle)
                val libraryRepo = ExposedLibraryRepository(handle)

                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex",
                            slug = "plex",
                            name = "Plex",
                            serverType = "plex",
                            machineId = "mach-plex",
                            baseUrl = "http://plex:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-silo",
                            slug = "silo",
                            name = "Silo",
                            serverType = "silo",
                            machineId = "mach-silo",
                            baseUrl = "http://silo:8080",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                userRepo
                    .upsert(UserRecord("u-p", "srv-plex", "p-1", "alice", createdAtMs = 1_000L, updatedAtMs = 1_000L))
                    .shouldBeRight()
                userRepo
                    .upsert(UserRecord("u-s", "srv-silo", "s-1", "alice", createdAtMs = 1_000L, updatedAtMs = 1_000L))
                    .shouldBeRight()
                accountRepo
                    .insert(
                        AuthAccountRecord(
                            id = "acct-1",
                            username = "alice",
                            usernameNormalized = "alice",
                            role = "USER",
                            authProvider = "LOCAL",
                            passwordHash = "hash",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                accountRepo.replaceLinkedMediaUserIds("acct-1", setOf("u-p", "u-s"), 1_000L).shouldBeRight()

                // Seed Plex show entity with both tvdb and tmdb GUIDs + an episode play
                libraryRepo
                    .upsertSection(LibrarySectionRecord("srv-plex", "2", "Shows", "show", 1, 1, 1, 0L, 0L, 1_000L, 1_000L))
                    .shouldBeRight()
                libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-plex",
                                ratingKey = "p-ep-1",
                                sectionKey = "2",
                                mediaType = "episode",
                                title = "Kassa",
                                grandparentTitle = "Andor",
                                grandparentRatingKey = "p-show-1",
                                parentIndex = 1,
                                mediaIndex = 1,
                                addedAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                                grandparentProviderGuid = "tvdb://393189",
                                grandparentExternalGuids = listOf("tvdb://393189", "tmdb://83867"),
                            ),
                        ),
                    ).shouldBeRight()
                writeRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "ph-plex-andor",
                            serverId = "srv-plex",
                            userId = "u-p",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "p-ep-1",
                                    mediaType = "episode",
                                    title = "Kassa",
                                    grandparentTitle = "Andor",
                                    parentIndex = 1,
                                    mediaIndex = 1,
                                    durationMs = 40 * MIN_MS,
                                    grandparentProviderGuid = "tvdb://393189",
                                ),
                            viewOffsetMs = 40 * MIN_MS,
                            watchedDurationSec = 2_400,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord("direct_play"),
                            player = PlayerRecord(),
                            startedAtMs = T0,
                            stoppedAtMs = T0 + 40 * MIN_MS,
                        ),
                    ).shouldBeRight()

                val port =
                    MiruCanonicalHistoryImportPort(
                        mediaServerRepository = serverRepo,
                        userRepository = userRepo,
                        playbackHistoryRepository = writeRepo,
                        authAccountRepository = accountRepo,
                        historyReadRepository = readRepo,
                        featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
                    )

                val trackMedia =
                    CanonicalImportMedia(
                        ratingKey = "s-track-1",
                        mediaType = "track",
                        title = "Time",
                        grandparentTitle = "Hans Zimmer",
                        durationMs = 3 * MIN_MS,
                    )
                val result =
                    port
                        .importRecords(
                            records =
                                sequenceOf(
                                    CanonicalImportRecord.Manifest(source = "silo-native", exportedAtMs = T0 + 100 * MIN_MS),
                                    // Two back-to-back 3-minute replays of the same song must BOTH import
                                    CanonicalImportRecord.Play(
                                        sourcePlayId = "song-1",
                                        userExternalId = "s-1",
                                        userName = "alice",
                                        media = trackMedia,
                                        startedAtMs = T0 + 100 * MIN_MS,
                                        stoppedAtMs = T0 + 103 * MIN_MS,
                                        watchedDurationSec = 180,
                                    ),
                                    CanonicalImportRecord.Play(
                                        sourcePlayId = "song-2",
                                        userExternalId = "s-1",
                                        userName = "alice",
                                        media = trackMedia,
                                        startedAtMs = T0 + 103 * MIN_MS + 1_000L,
                                        stoppedAtMs = T0 + 106 * MIN_MS + 1_000L,
                                        watchedDurationSec = 180,
                                    ),
                                    // Cross-server episode matched ONLY via secondary grandparentExternalGuids (tmdb://83867)
                                    CanonicalImportRecord.Play(
                                        sourcePlayId = "ep-dup",
                                        userExternalId = "s-1",
                                        userName = "alice",
                                        media =
                                            CanonicalImportMedia(
                                                ratingKey = "s-ep-localized",
                                                mediaType = "episode",
                                                title = "Kassa",
                                                grandparentTitle = "Andor (Localized Title)",
                                                parentIndex = 1,
                                                mediaIndex = 1,
                                                durationMs = 40 * MIN_MS,
                                                grandparentProviderGuid = "imdb://tt9999999",
                                                grandparentExternalGuids = listOf("tmdb://83867"),
                                            ),
                                        startedAtMs = T0 + 1 * MIN_MS,
                                        stoppedAtMs = T0 + 40 * MIN_MS,
                                        watchedDurationSec = 2_400,
                                    ),
                                ),
                            options = CanonicalImportOptions(serverId = "srv-silo", deduplicateCrossServer = true),
                        ).shouldBeRight()

                result.playsImported shouldBe 2
                result.playsSkippedSemanticDuplicate shouldBe 1
                readRepo.query(HistoryFilter(serverId = "srv-silo")).shouldBeRight().totalCount shouldBe 2L
            } finally {
                handle.close()
            }
        }

        test("empty-server import skips read-pool prechecks and entity lookups while keeping exact-key dedup intact") {
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(createTempDbPath())).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                val accountRepo = ExposedAuthAccountRepository(handle)
                val delegateWrite = ExposedPlaybackWriteRepository(handle)
                val delegateRead = ExposedHistoryReadRepository(handle)

                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-fresh",
                            name = "Fresh Plex",
                            serverType = "plex",
                            machineId = "mach-fresh",
                            baseUrl = "http://plex-fresh.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                var keyPrecheckCalls = 0
                var legacyKeyCalls = 0
                var sparseLookupCalls = 0
                var entityResolveCalls = 0
                var dedupListCalls = 0

                val countingWrite =
                    object : PlaybackWriteRepository by delegateWrite {
                        override suspend fun findExistingImportKeys(keys: Set<String>) =
                            delegateWrite.findExistingImportKeys(keys).also { keyPrecheckCalls++ }

                        override suspend fun findExistingImportKeysForServer(
                            serverId: String,
                            keys: Set<String>,
                        ) = delegateWrite.findExistingImportKeysForServer(serverId, keys).also { legacyKeyCalls++ }
                    }
                val countingRead =
                    object : ImportHistoryQueryRepository by delegateRead {
                        override suspend fun listSemanticDedupPlays(
                            userIds: Set<String>,
                            minStoppedAtMs: Long?,
                        ) = delegateRead.listSemanticDedupPlays(userIds, minStoppedAtMs).also { dedupListCalls++ }

                        override suspend fun resolveExistingMediaEntityIds(
                            inputs: List<CanonicalMediaEntityLookupInput>,
                        ) = delegateRead.resolveExistingMediaEntityIds(inputs).also { entityResolveCalls++ }

                        override suspend fun listSparseNativeUpgradeCandidates(
                            serverId: String,
                            minStoppedAtMs: Long?,
                        ) = delegateRead.listSparseNativeUpgradeCandidates(serverId, minStoppedAtMs).also {
                            sparseLookupCalls++
                        }
                    }

                val port =
                    MiruCanonicalHistoryImportPort(
                        mediaServerRepository = serverRepo,
                        userRepository = userRepo,
                        playbackHistoryRepository = countingWrite,
                        authAccountRepository = accountRepo,
                        historyReadRepository = countingRead,
                    )

                val media = CanonicalImportMedia(ratingKey = "rk-1", mediaType = "movie", title = "Spirited Away", durationMs = 7_500_000L)
                val result =
                    port
                        .importRecords(
                            records =
                                sequenceOf(
                                    CanonicalImportRecord.Manifest(source = "tautulli", exportedAtMs = T0),
                                    CanonicalImportRecord.User(externalUserId = "u-1", username = "alice"),
                                    CanonicalImportRecord.Play(
                                        sourcePlayId = "100",
                                        userExternalId = "u-1",
                                        userName = "alice",
                                        media = media,
                                        startedAtMs = T0,
                                        stoppedAtMs = T0 + 60 * MIN_MS,
                                        watchedDurationSec = 3_600,
                                    ),
                                    // Repeated exact key in a second batch must still deduplicate via insertBatchIfAbsentByImportKey
                                    CanonicalImportRecord.Play(
                                        sourcePlayId = "100",
                                        userExternalId = "u-1",
                                        userName = "alice",
                                        media = media,
                                        startedAtMs = T0,
                                        stoppedAtMs = T0 + 60 * MIN_MS,
                                        watchedDurationSec = 3_600,
                                    ),
                                    CanonicalImportRecord.Play(
                                        sourcePlayId = "101",
                                        userExternalId = "u-1",
                                        userName = "alice",
                                        media = media,
                                        startedAtMs = T0 + 120 * MIN_MS,
                                        stoppedAtMs = T0 + 180 * MIN_MS,
                                        watchedDurationSec = 3_600,
                                    ),
                                ),
                            options =
                                CanonicalImportOptions(
                                    serverId = "srv-fresh",
                                    batchSize = 1,
                                    legacyKeyResolver = LegacyImportKeyResolver { _, k -> "legacy:$k" },
                                    upgradeSparsePlays = true,
                                    deduplicateCrossServer = true,
                                    deduplicateWithinImport = false,
                                ),
                        ).shouldBeRight()

                result.playsImported shouldBe 2
                result.playsSkippedDuplicate shouldBe 1
                result.playsSkippedSemanticDuplicate shouldBe 0
                keyPrecheckCalls shouldBe 0
                legacyKeyCalls shouldBe 0
                sparseLookupCalls shouldBe 0
                dedupListCalls shouldBe 0
                entityResolveCalls shouldBe 0
            } finally {
                handle.close()
            }
        }

        test("SessionSemanticDeduplicator skips resolveExistingMediaEntityIds when viewer scopes have zero existing plays") {
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(createTempDbPath())).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                val accountRepo = ExposedAuthAccountRepository(handle)
                val delegateWrite = ExposedPlaybackWriteRepository(handle)
                val delegateRead = ExposedHistoryReadRepository(handle)

                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-linked-empty",
                            name = "Empty Linked Plex",
                            serverType = "plex",
                            machineId = "mach-linked-empty",
                            baseUrl = "http://plex-empty.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                userRepo
                    .upsert(
                        UserRecord(
                            id = "u-linked-1",
                            serverId = "srv-linked-empty",
                            externalUserId = "ext-1",
                            username = "alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                accountRepo
                    .insert(
                        AuthAccountRecord(
                            id = "acc-linked-1",
                            username = "alice",
                            usernameNormalized = "alice",
                            role = "USER",
                            authProvider = "LOCAL",
                            passwordHash = "hash",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                accountRepo
                    .replaceLinkedMediaUserIds(
                        accountId = "acc-linked-1",
                        mediaUserIds = setOf("u-linked-1"),
                        createdAtMs = 1_000L,
                    ).shouldBeRight()

                var entityResolveCalls = 0
                var dedupListCalls = 0
                val countingRead =
                    object : ImportHistoryQueryRepository by delegateRead {
                        override suspend fun listSemanticDedupPlays(
                            userIds: Set<String>,
                            minStoppedAtMs: Long?,
                        ) = delegateRead.listSemanticDedupPlays(userIds, minStoppedAtMs).also { dedupListCalls++ }

                        override suspend fun resolveExistingMediaEntityIds(
                            inputs: List<CanonicalMediaEntityLookupInput>,
                        ) = delegateRead.resolveExistingMediaEntityIds(inputs).also { entityResolveCalls++ }
                    }

                val port =
                    MiruCanonicalHistoryImportPort(
                        mediaServerRepository = serverRepo,
                        userRepository = userRepo,
                        playbackHistoryRepository = delegateWrite,
                        authAccountRepository = accountRepo,
                        historyReadRepository = countingRead,
                    )

                val media = CanonicalImportMedia(ratingKey = "rk-2", mediaType = "movie", title = "Akira", durationMs = 7_440_000L)
                val result =
                    port
                        .importRecords(
                            records =
                                sequenceOf(
                                    CanonicalImportRecord.Manifest(source = "tautulli", exportedAtMs = T0),
                                    CanonicalImportRecord.Play(
                                        sourcePlayId = "200",
                                        userExternalId = "ext-1",
                                        userName = "alice",
                                        media = media,
                                        startedAtMs = T0,
                                        stoppedAtMs = T0 + 60 * MIN_MS,
                                        watchedDurationSec = 3_600,
                                    ),
                                    CanonicalImportRecord.Play(
                                        sourcePlayId = "201",
                                        userExternalId = "ext-1",
                                        userName = "alice",
                                        media = media,
                                        startedAtMs = T0 + 120 * MIN_MS,
                                        stoppedAtMs = T0 + 180 * MIN_MS,
                                        watchedDurationSec = 3_600,
                                    ),
                                ),
                            options =
                                CanonicalImportOptions(
                                    serverId = "srv-linked-empty",
                                    batchSize = 1,
                                    deduplicateCrossServer = true,
                                    deduplicateWithinImport = false,
                                ),
                        ).shouldBeRight()

                result.playsImported shouldBe 2
                dedupListCalls shouldBe 1
                entityResolveCalls shouldBe 0
            } finally {
                handle.close()
            }
        }
    })
