package app.hononeko.miru.analytics.service

import app.hononeko.miru.analytics.persistence.ExposedAnalyticsQueryRepository
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.importer.TautulliImportOptions
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.DailyMediaPlayRow
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.ShowTargetLookup
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.service.StreamsAndUsersService
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Instant

private fun createMinimalTautulliDb(
    path: Path,
    movieTitle: String,
    ratingKey: Int,
): Path {
    DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { conn ->
        conn.createStatement().use { st ->
            st.execute(
                """
                CREATE TABLE users (
                    user_id INTEGER,
                    username TEXT,
                    friendly_name TEXT,
                    email TEXT,
                    thumb TEXT,
                    is_active INTEGER
                )
                """.trimIndent(),
            )
            st.execute(
                """
                CREATE TABLE session_history (
                    id INTEGER PRIMARY KEY,
                    reference_id INTEGER,
                    started INTEGER,
                    stopped INTEGER,
                    paused_counter INTEGER,
                    user_id INTEGER,
                    user TEXT,
                    ip_address TEXT,
                    platform TEXT,
                    platform_version TEXT,
                    product TEXT,
                    player TEXT,
                    machine_id TEXT,
                    rating_key INTEGER,
                    parent_rating_key INTEGER,
                    grandparent_rating_key INTEGER,
                    media_type TEXT,
                    view_offset INTEGER,
                    section_id INTEGER
                )
                """.trimIndent(),
            )
            st.execute(
                """
                CREATE TABLE session_history_metadata (
                    id INTEGER PRIMARY KEY,
                    rating_key INTEGER,
                    title TEXT,
                    parent_title TEXT,
                    grandparent_title TEXT,
                    year INTEGER,
                    duration INTEGER,
                    thumb TEXT,
                    media_index INTEGER,
                    parent_media_index INTEGER
                )
                """.trimIndent(),
            )
            st.execute(
                """
                CREATE TABLE session_history_media_info (
                    id INTEGER PRIMARY KEY,
                    video_decision TEXT,
                    audio_decision TEXT,
                    transcode_decision TEXT,
                    transcode_hw_decoding INTEGER,
                    transcode_hw_encoding INTEGER,
                    video_codec TEXT,
                    audio_codec TEXT,
                    video_full_resolution TEXT,
                    bandwidth INTEGER,
                    stream_video_codec TEXT,
                    stream_audio_codec TEXT,
                    container TEXT,
                    stream_container TEXT,
                    subtitle_decision TEXT,
                    subtitle_codec TEXT,
                    stream_video_full_resolution TEXT,
                    audio_channels INTEGER,
                    stream_audio_channels INTEGER
                )
                """.trimIndent(),
            )
            st.execute("INSERT INTO users VALUES (10, 'alice', 'Alice', 'alice@example.com', NULL, 1)")
            st.execute(
                """
                INSERT INTO session_history VALUES (
                    1, 1, 1700000000, 1700003600, 0, 10, 'alice', '10.0.0.1',
                    'tvOS', '17.0', 'Plex for Apple TV', 'Apple TV', 'dev-1',
                    $ratingKey, NULL, NULL, 'movie', 3600000, 1
                )
                """.trimIndent(),
            )
            st.execute(
                """
                INSERT INTO session_history_metadata VALUES (
                    1, $ratingKey, '$movieTitle', NULL, NULL, 2023, 3600000, NULL, NULL, NULL
                )
                """.trimIndent(),
            )
            st.execute(
                """
                INSERT INTO session_history_media_info VALUES (
                    1, 'direct play', 'direct play', 'direct play', 0, 0,
                    'hevc', 'aac', '1080p', 8000, NULL, NULL, 'mkv', NULL, NULL, NULL, NULL, 6, NULL
                )
                """.trimIndent(),
            )
        }
    }
    return path
}

class MultiSameTypeServerAnalyticsDefectsTest :
    FunSpec({
        test("A1: DailyMediaAccumulator does not merge unrelated movies with the same ratingKey across two Plex servers on the same day") {
            val dayMs = Instant.parse("2026-05-10T18:00:00Z").toEpochMilli()
            val accumulator = DailyMediaAccumulator(canonicalUserIdFor = { it })

            accumulator.record(
                DailyMediaPlayRow(
                    userId = "u-a",
                    mediaType = "movie",
                    ratingKey = "100",
                    title = "The Matrix",
                    grandparentTitle = null,
                    thumbPath = "/library/metadata/100/thumb/1",
                    watchedDurationSec = 7200,
                    stoppedAtMs = dayMs,
                    serverId = "srv-plex-a",
                ),
            )
            accumulator.record(
                DailyMediaPlayRow(
                    userId = "u-b",
                    mediaType = "movie",
                    ratingKey = "100",
                    title = "Spirited Away",
                    grandparentTitle = null,
                    thumbPath = "/library/metadata/100/thumb/2",
                    watchedDurationSec = 7500,
                    stoppedAtMs = dayMs + 60_000L,
                    serverId = "srv-plex-b",
                ),
            )

            val days =
                buildDailyPlayStatsFromRollup(
                    dailyBuckets = accumulator.toDailyUserRollupBuckets(includePerDayUsers = true),
                    usersById =
                        mapOf(
                            "u-a" to UserRecord("u-a", "srv-plex-a", "e1", "alice", createdAtMs = 1L, updatedAtMs = 1L),
                            "u-b" to UserRecord("u-b", "srv-plex-b", "e2", "bob", createdAtMs = 1L, updatedAtMs = 1L),
                        ),
                    metric = AnalyticsMetric.PLAYS,
                    canonicalUserIdFor = { it },
                    dailyMedia = accumulator,
                )

            days shouldHaveSize 1
            val media = days.single().media
            media shouldHaveSize 2
            media.map { it.title } shouldContainExactlyInAnyOrder listOf("The Matrix", "Spirited Away")
        }

        test("A2: aggregateMostRewatched does not merge unrelated episodes with the same ratingKey across two Plex servers") {
            val dir = Files.createTempDirectory("miru-a2-rewatch-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val serverRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val accountRepo = ExposedAuthAccountRepository(handle)
            val historyRepo = ExposedPlaybackHistoryRepository(handle)
            val analyticsRepo = ExposedAnalyticsQueryRepository(handle)
            try {
                serverRepo.upsert(testPlexServer("srv-plex-a", "plex-a", "Plex A", "mach-a", "http://plex-a:32400")).shouldBeRight()
                serverRepo.upsert(testPlexServer("srv-plex-b", "plex-b", "Plex B", "mach-b", "http://plex-b:32400")).shouldBeRight()
                userRepo.upsert(UserRecord("u-a", "srv-plex-a", "e1", "alice", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()
                userRepo.upsert(UserRecord("u-b", "srv-plex-b", "e2", "alice", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()
                accountRepo.insert(testUserAccount("acc-1", "alice")).shouldBeRight()
                accountRepo.replaceLinkedMediaUserIds("acc-1", setOf("u-a", "u-b"), createdAtMs = 1L).shouldBeRight()

                val ts = Instant.parse("2026-05-10T12:00:00Z").toEpochMilli()
                historyRepo.insert(
                    PlaybackHistoryRecord(
                        id = "h-1",
                        serverId = "srv-plex-a",
                        userId = "u-a",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "500",
                                mediaType = "episode",
                                title = "Pilot",
                                grandparentTitle = "Breaking Bad",
                                durationMs = 3_100_000L,
                            ),
                        viewOffsetMs = 3_000_000L,
                        watchedDurationSec = 3000,
                        completionPercent = 95.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV"),
                        startedAtMs = ts,
                        stoppedAtMs = ts + 3_000_000L,
                    ),
                ).shouldBeRight()
                historyRepo.insert(
                    PlaybackHistoryRecord(
                        id = "h-2",
                        serverId = "srv-plex-b",
                        userId = "u-b",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "500",
                                mediaType = "episode",
                                title = "Good News About Hell",
                                grandparentTitle = "Severance",
                                durationMs = 3_300_000L,
                            ),
                        viewOffsetMs = 3_200_000L,
                        watchedDurationSec = 3200,
                        completionPercent = 95.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Shield"),
                        startedAtMs = ts + 4_000_000L,
                        stoppedAtMs = ts + 7_200_000L,
                    ),
                ).shouldBeRight()

                // Neither episode was watched twice; they only share ratingKey="500" on different servers.
                val personalRewatched =
                    analyticsRepo
                        .aggregateMostRewatched(
                            serverId = null,
                            userIds = setOf("u-a", "u-b"),
                            fromMs = null,
                            toMs = null,
                            metric = TopMediaSortMetric.PLAYS,
                            limit = 10,
                        ).shouldBeRight()
                personalRewatched.shouldBeEmpty()

                val serverWideRewatched =
                    analyticsRepo
                        .aggregateMostRewatched(
                            serverId = null,
                            userIds = null,
                            fromMs = null,
                            toMs = null,
                            metric = TopMediaSortMetric.PLAYS,
                            limit = 10,
                        ).shouldBeRight()
                serverWideRewatched.shouldBeEmpty()
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("A3: getUserDetail keeps Plex A section '1' (Movies) and Plex B section '1' (Anime) separate with titles preserved") {
            val dir = Files.createTempDirectory("miru-a3-breakdown-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val serverRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val accountRepo = ExposedAuthAccountRepository(handle)
            val activeRepo = ExposedActiveSessionRepository(handle)
            val historyRepo = ExposedPlaybackHistoryRepository(handle)
            val libraryRepo = ExposedLibraryRepository(handle)
            try {
                serverRepo.upsert(testPlexServer("srv-plex-a", "plex-a", "Plex A", "mach-a", "http://plex-a:32400")).shouldBeRight()
                serverRepo.upsert(testPlexServer("srv-plex-b", "plex-b", "Plex B", "mach-b", "http://plex-b:32400")).shouldBeRight()
                userRepo.upsert(UserRecord("u-a", "srv-plex-a", "e1", "alice", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()
                userRepo.upsert(UserRecord("u-b", "srv-plex-b", "e2", "alice", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()
                accountRepo.insert(testUserAccount("acc-1", "alice")).shouldBeRight()
                accountRepo.replaceLinkedMediaUserIds("acc-1", setOf("u-a", "u-b"), createdAtMs = 1L).shouldBeRight()

                libraryRepo.upsertSection(LibrarySectionRecord("srv-plex-a", "1", "Movies", "movie", updatedAtMs = 1L)).shouldBeRight()
                libraryRepo.upsertSection(LibrarySectionRecord("srv-plex-b", "1", "Anime", "movie", updatedAtMs = 1L)).shouldBeRight()

                val ts = Instant.parse("2026-05-10T12:00:00Z").toEpochMilli()
                historyRepo.insert(
                    PlaybackHistoryRecord(
                        id = "h-1",
                        serverId = "srv-plex-a",
                        userId = "u-a",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "10",
                                mediaType = "movie",
                                title = "Dune",
                                librarySectionKey = "1",
                                durationMs = 7_200_000L,
                            ),
                        viewOffsetMs = 7_000_000L,
                        watchedDurationSec = 7000,
                        completionPercent = 95.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV"),
                        startedAtMs = ts,
                        stoppedAtMs = ts + 7_000_000L,
                    ),
                ).shouldBeRight()
                historyRepo.insert(
                    PlaybackHistoryRecord(
                        id = "h-2",
                        serverId = "srv-plex-b",
                        userId = "u-b",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "20",
                                mediaType = "movie",
                                title = "Akira",
                                librarySectionKey = "1",
                                durationMs = 6_200_000L,
                            ),
                        viewOffsetMs = 6_000_000L,
                        watchedDurationSec = 6000,
                        completionPercent = 95.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Shield"),
                        startedAtMs = ts + 8_000_000L,
                        stoppedAtMs = ts + 14_000_000L,
                    ),
                ).shouldBeRight()

                val service =
                    StreamsAndUsersService(
                        activeSessionRepository = activeRepo,
                        userRepository = userRepo,
                        playbackHistoryRepository = historyRepo,
                        mediaServerRepository = serverRepo,
                        authAccountRepository = accountRepo,
                        libraryRepository = libraryRepo,
                    )
                val admin = testAdminPrincipal()
                val detail = service.getUserDetail(admin, "u-a").shouldBeRight()

                detail.libraryBreakdown shouldHaveSize 2
                detail.libraryBreakdown.mapNotNull { it.librarySectionTitle } shouldContainExactlyInAnyOrder listOf("Movies", "Anime")
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("A4: resolveLiveShowTargets does not remap a deleted Plex B show to an unrelated Plex A show sharing ratingKey='100'") {
            val dir = Files.createTempDirectory("miru-a4-showtarget-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val serverRepo = ExposedMediaServerRepository(handle)
            val libraryRepo = ExposedLibraryRepository(handle)
            try {
                serverRepo.upsert(testPlexServer("srv-plex-a", "plex-a", "Plex A", "mach-a", "http://plex-a:32400")).shouldBeRight()
                serverRepo.upsert(testPlexServer("srv-plex-b", "plex-b", "Plex B", "mach-b", "http://plex-b:32400")).shouldBeRight()
                libraryRepo.upsertSection(LibrarySectionRecord("srv-plex-a", "2", "TV Shows", "show", updatedAtMs = 1L)).shouldBeRight()
                libraryRepo.upsertSection(LibrarySectionRecord("srv-plex-b", "2", "TV Shows", "show", updatedAtMs = 1L)).shouldBeRight()
                // Only Plex A has a live show with ratingKey="100" ("The Office").
                // "Breaking Bad" (which used to be ratingKey="100" on Plex B) has been deleted from Plex B.
                libraryRepo.upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord("srv-plex-a", "100", "2", "show", "The Office", addedAtMs = 1L, updatedAtMs = 1L),
                    ),
                ).shouldBeRight()

                val lookup = ShowTargetLookup(preferredServerId = "srv-plex-b", ratingKey = "100", title = "Breaking Bad")
                val resolved = libraryRepo.resolveLiveShowTargets(listOf(lookup), scopeServerId = null).shouldBeRight()

                // Must NOT resolve to Plex A's unrelated "The Office"!
                resolved shouldNotContainKey lookup
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("A5: StatsOverviewService.getUserStats does not mislabel unsynced Plex B section '1' plays with Plex A's section '1' title") {
            val dir = Files.createTempDirectory("miru-a5-libtitle-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val serverRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val accountRepo = ExposedAuthAccountRepository(handle)
            val historyRepo = ExposedPlaybackHistoryRepository(handle)
            val libraryRepo = ExposedLibraryRepository(handle)
            val analyticsRepo = ExposedAnalyticsQueryRepository(handle)
            try {
                serverRepo.upsert(testPlexServer("srv-plex-a", "plex-a", "Plex A", "mach-a", "http://plex-a:32400")).shouldBeRight()
                serverRepo.upsert(testPlexServer("srv-plex-b", "plex-b", "Plex B", "mach-b", "http://plex-b:32400")).shouldBeRight()
                userRepo.upsert(UserRecord("u-a", "srv-plex-a", "e1", "alice", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()
                userRepo.upsert(UserRecord("u-b", "srv-plex-b", "e2", "alice", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()
                accountRepo.insert(testUserAccount("acc-1", "alice")).shouldBeRight()
                accountRepo.replaceLinkedMediaUserIds("acc-1", setOf("u-a", "u-b"), createdAtMs = 1L).shouldBeRight()

                // Plex A section "1" ("Movies") is synced; Plex B section "1" is NOT in library_sections yet.
                libraryRepo.upsertSection(LibrarySectionRecord("srv-plex-a", "1", "Movies", "movie", updatedAtMs = 1L)).shouldBeRight()

                val nowMs = Instant.parse("2026-05-10T18:00:00Z").toEpochMilli()
                historyRepo.insert(
                    PlaybackHistoryRecord(
                        id = "h-1",
                        serverId = "srv-plex-a",
                        userId = "u-a",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "10",
                                mediaType = "movie",
                                title = "Dune",
                                librarySectionKey = "1",
                                durationMs = 7_200_000L,
                            ),
                        viewOffsetMs = 7_000_000L,
                        watchedDurationSec = 7000,
                        completionPercent = 95.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV"),
                        startedAtMs = nowMs - 8_000_000L,
                        stoppedAtMs = nowMs - 1_000_000L,
                    ),
                ).shouldBeRight()
                historyRepo.insert(
                    PlaybackHistoryRecord(
                        id = "h-2",
                        serverId = "srv-plex-b",
                        userId = "u-b",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "20",
                                mediaType = "movie",
                                title = "Akira",
                                librarySectionKey = "1",
                                durationMs = 6_200_000L,
                            ),
                        viewOffsetMs = 6_000_000L,
                        watchedDurationSec = 6000,
                        completionPercent = 95.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Shield"),
                        startedAtMs = nowMs - 7_000_000L,
                        stoppedAtMs = nowMs - 500_000L,
                    ),
                ).shouldBeRight()

                val service =
                    StatsOverviewService(
                        analyticsQueryRepository = analyticsRepo,
                        userRepository = userRepo,
                        clock = { nowMs },
                        authAccountRepository = accountRepo,
                        libraryRepository = libraryRepo,
                    )
                val admin = testAdminPrincipal()
                val stats = service.getUserStats(principal = admin, userId = "u-a", rangeRaw = "30d").shouldBeRight()

                // Plex B's unsynced section "1" must NOT borrow Plex A's "Movies" title and collapse into 1 bucket of 2 plays!
                stats.libraryBreakdown shouldHaveSize 2
                stats.libraryBreakdown.first { it.librarySectionTitle == "Movies" }.playCount shouldBe 1L
                stats.libraryBreakdown.first { it.librarySectionTitle == null }.playCount shouldBe 1L
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("A6: fillMissingMovieThumbs does not pair Plex B's thumbPath with Plex A's serverId and ratingKey") {
            val dir = Files.createTempDirectory("miru-a6-moviethumb-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val serverRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val historyRepo = ExposedPlaybackHistoryRepository(handle)
            val analyticsRepo = ExposedAnalyticsQueryRepository(handle)
            try {
                serverRepo.upsert(testPlexServer("srv-plex-a", "plex-a", "Plex A", "mach-a", "http://plex-a:32400")).shouldBeRight()
                serverRepo.upsert(testPlexServer("srv-plex-b", "plex-b", "Plex B", "mach-b", "http://plex-b:32400")).shouldBeRight()
                userRepo.upsert(UserRecord("u-a", "srv-plex-a", "e1", "alice", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()
                userRepo.upsert(UserRecord("u-b", "srv-plex-b", "e2", "bob", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()

                val t1 = Instant.parse("2026-05-01T12:00:00Z").toEpochMilli()
                val t2 = Instant.parse("2026-05-02T12:00:00Z").toEpochMilli()
                // Earlier play on Plex B HAS a thumbPath for ratingKey="999".
                historyRepo.insert(
                    PlaybackHistoryRecord(
                        id = "h-1",
                        serverId = "srv-plex-b",
                        userId = "u-b",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "999",
                                mediaType = "movie",
                                title = "Inception",
                                year = 2010,
                                thumbPath = "/library/metadata/999/thumb/1",
                                durationMs = 7_200_000L,
                            ),
                        viewOffsetMs = 7_000_000L,
                        watchedDurationSec = 7000,
                        completionPercent = 95.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Shield"),
                        startedAtMs = t1,
                        stoppedAtMs = t1 + 7_000_000L,
                    ),
                ).shouldBeRight()
                // Later play of the same movie on Plex A has NO thumbPath (e.g. from import) and ratingKey="100".
                historyRepo.insert(
                    PlaybackHistoryRecord(
                        id = "h-2",
                        serverId = "srv-plex-a",
                        userId = "u-a",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "100",
                                mediaType = "movie",
                                title = "Inception",
                                year = 2010,
                                thumbPath = null,
                                durationMs = 7_200_000L,
                            ),
                        viewOffsetMs = 7_000_000L,
                        watchedDurationSec = 7000,
                        completionPercent = 95.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV"),
                        startedAtMs = t2,
                        stoppedAtMs = t2 + 7_000_000L,
                    ),
                ).shouldBeRight()

                val top = analyticsRepo.aggregateTopMediaStats(limit = 5).shouldBeRight()
                val movie = top.topMovies.single()
                // If thumbPath points to Plex B's ratingKey "999", serverId MUST match Plex B (not Plex A!).
                if (movie.thumbPath == "/library/metadata/999/thumb/1") {
                    movie.serverId shouldBe "srv-plex-b"
                    movie.ratingKey shouldBe "999"
                } else {
                    movie.thumbPath.shouldBeNull()
                }
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("A7: TautulliImporterService imports overlapping session_history IDs cleanly into two different Plex servers") {
            val dir = Files.createTempDirectory("miru-a7-tautulli-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val serverRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val historyRepo = ExposedPlaybackHistoryRepository(handle)
            try {
                serverRepo.upsert(testPlexServer("srv-plex-a", "plex-a", "Plex A", "mach-a", "http://plex-a:32400")).shouldBeRight()
                serverRepo.upsert(testPlexServer("srv-plex-b", "plex-b", "Plex B", "mach-b", "http://plex-b:32400")).shouldBeRight()

                val dbA = createMinimalTautulliDb(dir.resolve("tautulli-a.db"), movieTitle = "The Matrix", ratingKey = 100)
                val dbB = createMinimalTautulliDb(dir.resolve("tautulli-b.db"), movieTitle = "Spirited Away", ratingKey = 100)

                val importer =
                    TautulliImporterService(
                        importPort =
                            MiruCanonicalHistoryImportPort(
                                mediaServerRepository = serverRepo,
                                userRepository = userRepo,
                                playbackHistoryRepository = historyRepo,
                            ),
                    )

                val resultA = importer.import(dbA, TautulliImportOptions(serverId = "srv-plex-a")).shouldBeRight()
                resultA.historyImported shouldBe 1L

                // Importing Tautulli DB for Plex B (which also has session_history.id = 1) must NOT skip it as a duplicate!
                val resultB = importer.import(dbB, TautulliImportOptions(serverId = "srv-plex-b")).shouldBeRight()
                resultB.historyImported shouldBe 1L
                resultB.historySkippedDuplicate shouldBe 0L

                val historyB = historyRepo.query(HistoryFilter(serverId = "srv-plex-b", limit = 10, offset = 0)).shouldBeRight()
                historyB.items shouldHaveSize 1
                historyB.items.single().media.title shouldBe "Spirited Away"
                historyB.items.single().serverId shouldNotBe "srv-plex-a"
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test(
            "S6: TautulliImporterService stays idempotent with legacy Miru 1.x keys on the same server " +
                "while importing a second Plex server cleanly",
        ) {
            val dir = Files.createTempDirectory("miru-s6-legacy-tautulli-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val serverRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val historyRepo = ExposedPlaybackHistoryRepository(handle)
            try {
                serverRepo.upsert(testPlexServer("srv-plex-a", "plex-a", "Plex A", "mach-a", "http://plex-a:32400")).shouldBeRight()
                serverRepo.upsert(testPlexServer("srv-plex-b", "plex-b", "Plex B", "mach-b", "http://plex-b:32400")).shouldBeRight()
                userRepo.upsert(UserRecord("u-a", "srv-plex-a", "10", "alice", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()

                // Simulate a Miru 1.x imported row with legacy unscoped key "tautulli:1" on Plex A.
                historyRepo.insert(
                    PlaybackHistoryRecord(
                        id = "legacy-1",
                        serverId = "srv-plex-a",
                        userId = "u-a",
                        externalImportKey = "tautulli:1",
                        media = MediaMetadataRecord(ratingKey = "100", mediaType = "movie", title = "The Matrix", durationMs = 3_600_000L),
                        viewOffsetMs = 3_600_000L,
                        watchedDurationSec = 3600,
                        completionPercent = 100.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV"),
                        startedAtMs = 1_700_000_000_000L,
                        stoppedAtMs = 1_700_003_600_000L,
                    ),
                ).shouldBeRight()

                val dbA = createMinimalTautulliDb(dir.resolve("tautulli-a.db"), movieTitle = "The Matrix", ratingKey = 100)
                val dbB = createMinimalTautulliDb(dir.resolve("tautulli-b.db"), movieTitle = "Spirited Away", ratingKey = 100)
                val importer =
                    TautulliImporterService(
                        MiruCanonicalHistoryImportPort(serverRepo, userRepo, historyRepo),
                    )

                // Re-importing Plex A skips the legacy "tautulli:1" row (both dry-run and real import).
                val dryA = importer.import(dbA, TautulliImportOptions(dryRun = true, serverId = "srv-plex-a")).shouldBeRight()
                dryA.historyImported shouldBe 0L
                dryA.historySkippedDuplicate shouldBe 1L
                val reimportA = importer.import(dbA, TautulliImportOptions(serverId = "srv-plex-a")).shouldBeRight()
                reimportA.historyImported shouldBe 0L
                reimportA.historySkippedDuplicate shouldBe 1L

                // Importing Plex B STILL succeeds despite Plex A having legacy "tautulli:1"!
                val importB = importer.import(dbB, TautulliImportOptions(serverId = "srv-plex-b")).shouldBeRight()
                importB.historyImported shouldBe 1L
                importB.historySkippedDuplicate shouldBe 0L
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })

private fun testPlexServer(
    id: String,
    slug: String,
    name: String,
    machineId: String,
    baseUrl: String,
): MediaServerRecord =
    MediaServerRecord(
        id = id,
        slug = slug,
        name = name,
        serverType = "plex",
        machineId = machineId,
        baseUrl = baseUrl,
        createdAtMs = 1L,
        updatedAtMs = 1L,
    )

private fun testUserAccount(
    id: String,
    username: String,
): AuthAccountRecord =
    AuthAccountRecord(
        id = id,
        username = username,
        usernameNormalized = username,
        passwordHash = "test-hash",
        role = "USER",
        createdAtMs = 1L,
        updatedAtMs = 1L,
    )

private fun testAdminPrincipal(): MiruPrincipal =
    MiruPrincipal(
        accountId = "admin-1",
        username = "admin",
        role = MiruRole.ADMIN,
        authSource = AuthSource.SESSION_COOKIE,
    )
