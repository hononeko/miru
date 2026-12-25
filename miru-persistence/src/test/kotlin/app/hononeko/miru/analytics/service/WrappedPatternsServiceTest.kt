package app.hononeko.miru.analytics.service

import app.hononeko.miru.analytics.cache.AnalyticsReadBulkhead
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.cache.invalidatingStats
import app.hononeko.miru.analytics.patterns.CURRENT_DETECTOR_VERSION
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.analytics.persistence.ExposedWrappedSnapshotRepository
import app.hononeko.miru.analytics.persistence.WrappedSnapshotRecord
import app.hononeko.miru.analytics.persistence.WrappedSnapshotRepository
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.DbWritePriorityContext
import app.hononeko.miru.persistence.WritePriority
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserPreferencesRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.ExposedScheduledJobRepository
import app.hononeko.miru.persistence.repository.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.scheduler.ScheduledJobDefinition
import app.hononeko.miru.scheduler.ScheduledJobService
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

private fun insertPlay(
    id: String,
    serverId: String,
    userId: String,
    title: String,
    stoppedAtIso: String,
    year: Int = 2020,
    bandwidthKbps: Int = 25_000,
): PlaybackHistoryRecord {
    val stoppedMs = Instant.parse(stoppedAtIso).toEpochMilli()
    return PlaybackHistoryRecord(
        id = id,
        serverId = serverId,
        userId = userId,
        media =
            MediaMetadataRecord(
                ratingKey = "rk-$id",
                mediaType = "movie",
                title = title,
                year = year,
                thumbPath = "/thumb/$id",
                durationMs = 7_200_000L,
            ),
        viewOffsetMs = 7_000_000L,
        watchedDurationSec = 7_000,
        pausedDurationSec = 0,
        completionPercent = 97.0,
        isWatched = true,
        streamTech = StreamTechRecord(streamDecision = "direct_play", bandwidthKbps = bandwidthKbps),
        player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS", playerProduct = "Plex"),
        startedAtMs = stoppedMs - 7_000_000L,
        stoppedAtMs = stoppedMs,
    )
}

class WrappedPatternsServiceTest :
    FunSpec({
        var tempDir: Path? = null
        var handle: DatabaseHandle? = null

        beforeTest {
            val dir = Files.createTempDirectory("miru-wrapped-patterns-test-")
            tempDir = dir
            handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
        }

        afterTest {
            handle?.close()
            tempDir?.toFile()?.deleteRecursively()
        }

        fun db(): DatabaseHandle = checkNotNull(handle)

        suspend fun seedBasicTopology(h: DatabaseHandle) {
            val servers = ExposedMediaServerRepository(h)
            val users = ExposedUserRepository(h)
            val accounts = ExposedAuthAccountRepository(h)
            val prefs = ExposedUserPreferencesRepository(h)

            servers
                .upsert(MediaServerRecord("srv-1", "Plex 1", "PLEX", "mach-1", "http://plex1", createdAtMs = 1L, updatedAtMs = 1L))
                .shouldBeRight()
            servers
                .upsert(MediaServerRecord("srv-2", "Jellyfin 2", "JELLYFIN", "mach-2", "http://jf2", createdAtMs = 1L, updatedAtMs = 1L))
                .shouldBeRight()
            users
                .upsert(UserRecord("u-1", "srv-1", "ext-1", "alice", createdAtMs = 1L, updatedAtMs = 1L))
                .shouldBeRight()
            users
                .upsert(UserRecord("u-2", "srv-2", "ext-2", "alice_jf", createdAtMs = 1L, updatedAtMs = 1L))
                .shouldBeRight()
            accounts
                .insert(
                    AuthAccountRecord(
                        id = "acc-alice",
                        username = "alice",
                        usernameNormalized = "alice",
                        passwordHash = "hash",
                        role = "USER",
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                ).shouldBeRight()
            accounts
                .replaceLinkedMediaUserIds("acc-alice", setOf("u-1", "u-2"), createdAtMs = 1L)
                .shouldBeRight()
            prefs
                .upsert(UserPreferencesRecord(accountId = "acc-alice", timeZone = "America/New_York", updatedAtMs = 1L))
                .shouldBeRight()
        }

        test("past years stay frozen across reads and recompute on detector_version mismatch or account relink invalidation") {
            val h = db()
            seedBasicTopology(h)
            val history = ExposedPlaybackHistoryRepository(h)
            val snapshots = ExposedWrappedSnapshotRepository(h)
            val statsCache = StatsResultCache()
            val accounts =
                ExposedAuthAccountRepository(h).invalidatingStats(
                    cache = statsCache,
                    onAccountLinksChanged = { accountId -> snapshots.deleteByViewerScopeKey(accountViewerScopeKey(accountId)) },
                )

            history.insert(insertPlay("p1", "srv-1", "u-1", "Dune", "2024-06-01T20:00:00Z", year = 2021)).shouldBeRight()
            history.insert(insertPlay("p2", "srv-2", "u-2", "Blade Runner", "2024-06-01T23:00:00Z", year = 1982)).shouldBeRight()

            var nowMs = Instant.parse("2025-05-01T12:00:00Z").toEpochMilli()
            val service =
                WrappedPatternsService(
                    analyticsQueryRepository = history,
                    wrappedSnapshotRepository = snapshots,
                    authAccountRepository = accounts,
                    userPreferencesRepository = ExposedUserPreferencesRepository(h),
                    clock = { nowMs },
                )

            val scopeKey = accountViewerScopeKey("acc-alice")
            val tz = ZoneId.of("America/New_York")

            // 1. First read computes and persists snapshot for past year 2024
            val first = service.getOrComputePatterns(scopeKey, setOf("u-1", "u-2"), 2024, tz).shouldBeRight()
            first.shouldNotBeEmpty()
            val saved1 = snapshots.find(scopeKey, 2024, tz.id).shouldBeRight().shouldNotBeNull()
            saved1.detectorVersion shouldBe CURRENT_DETECTOR_VERSION
            saved1.sourcePlayCount shouldBe 2L
            saved1.computedAtMs shouldBe nowMs

            // 2. Even 30 days later with a new play inserted directly, past year stays frozen
            nowMs = Instant.parse("2025-06-01T12:00:00Z").toEpochMilli()
            history.insert(insertPlay("p3", "srv-1", "u-1", "Arrival", "2024-07-01T20:00:00Z", year = 2016)).shouldBeRight()
            service.getOrComputePatterns(scopeKey, setOf("u-1", "u-2"), 2024, tz).shouldBeRight()
            val saved2 = snapshots.find(scopeKey, 2024, tz.id).shouldBeRight().shouldNotBeNull()
            saved2.sourcePlayCount shouldBe 2L

            // 3. Detector version mismatch triggers recompute
            snapshots.upsert(saved2.copy(detectorVersion = CURRENT_DETECTOR_VERSION - 1)).shouldBeRight()
            service.getOrComputePatterns(scopeKey, setOf("u-1", "u-2"), 2024, tz).shouldBeRight()
            val saved3 = snapshots.find(scopeKey, 2024, tz.id).shouldBeRight().shouldNotBeNull()
            saved3.detectorVersion shouldBe CURRENT_DETECTOR_VERSION
            saved3.sourcePlayCount shouldBe 3L

            // 4. Account media-user link change invalidates that account's snapshots
            accounts.replaceLinkedMediaUserIds("acc-alice", setOf("u-1"), createdAtMs = nowMs).shouldBeRight()
            snapshots.find(scopeKey, 2024, tz.id).shouldBeRight().shouldBeNull()
        }

        test("current year serves from snapshot within 24h TTL and refreshes after 24h") {
            val h = db()
            seedBasicTopology(h)
            val history = ExposedPlaybackHistoryRepository(h)
            val snapshots = ExposedWrappedSnapshotRepository(h)

            history.insert(insertPlay("c1", "srv-1", "u-1", "Interstellar", "2025-02-01T20:00:00Z", year = 2014)).shouldBeRight()
            history.insert(insertPlay("c2", "srv-2", "u-2", "Inception", "2025-02-01T23:00:00Z", year = 2010)).shouldBeRight()

            var nowMs = Instant.parse("2025-05-01T12:00:00Z").toEpochMilli()
            val service =
                WrappedPatternsService(
                    analyticsQueryRepository = history,
                    wrappedSnapshotRepository = snapshots,
                    clock = { nowMs },
                )
            val scopeKey = accountViewerScopeKey("acc-alice")
            val tz = ZoneId.of("America/New_York")

            service.getOrComputePatterns(scopeKey, setOf("u-1", "u-2"), 2025, tz).shouldBeRight().shouldNotBeEmpty()
            snapshots.find(scopeKey, 2025, tz.id).shouldBeRight().shouldNotBeNull().sourcePlayCount shouldBe 2L

            // Insert another play, advance 12h (< 24h TTL) -> still serves cached snapshot
            history.insert(insertPlay("c3", "srv-1", "u-1", "Tenet", "2025-05-01T20:00:00Z", year = 2020)).shouldBeRight()
            nowMs += 12L * 3_600_000L
            service.getOrComputePatterns(scopeKey, setOf("u-1", "u-2"), 2025, tz).shouldBeRight()
            snapshots.find(scopeKey, 2025, tz.id).shouldBeRight().shouldNotBeNull().sourcePlayCount shouldBe 2L

            // Advance past 24h TTL -> recomputes and upserts
            nowMs += 13L * 3_600_000L
            service.getOrComputePatterns(scopeKey, setOf("u-1", "u-2"), 2025, tz).shouldBeRight()
            snapshots.find(scopeKey, 2025, tz.id).shouldBeRight().shouldNotBeNull().sourcePlayCount shouldBe 3L
        }

        test("wrapped_patterns_refresh defaults to Nov 30 12:00 UTC and uses user_preferences.time_zone") {
            val h = db()
            seedBasicTopology(h)
            val history = ExposedPlaybackHistoryRepository(h)
            val snapshots = ExposedWrappedSnapshotRepository(h)
            val accounts = ExposedAuthAccountRepository(h)
            val prefs = ExposedUserPreferencesRepository(h)

            history.insert(insertPlay("j1", "srv-1", "u-1", "Dune", "2025-03-01T20:00:00Z", year = 2021)).shouldBeRight()
            history.insert(insertPlay("j2", "srv-2", "u-2", "Dune: Part Two", "2025-03-01T23:00:00Z", year = 2024)).shouldBeRight()

            val nowMs = Instant.parse("2025-05-01T03:00:00Z").toEpochMilli()
            val patternsService =
                WrappedPatternsService(
                    analyticsQueryRepository = history,
                    wrappedSnapshotRepository = snapshots,
                    authAccountRepository = accounts,
                    userPreferencesRepository = prefs,
                    clock = { nowMs },
                )
            val jobScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val defs =
                    listOf(
                        ScheduledJobDefinition(
                            id = "wrapped_patterns_refresh",
                            name = "Wrapped Patterns Refresh",
                            description = "Pre-warms Wrapped pattern snapshots.",
                            category = "analytics",
                            defaultCron = "0 12 30 11 *",
                            action = { patternsService.refreshCurrentYearSnapshots() },
                        ),
                    )
                val jobService =
                    ScheduledJobService(
                        repository = ExposedScheduledJobRepository(h),
                        definitions = defs,
                        scope = jobScope,
                        clock = { nowMs },
                    )
                val run = jobService.triggerManualRun("wrapped_patterns_refresh").shouldBeRight()
                run.summary.shouldNotBeNull() shouldContain "Refreshed 1 personal wrapped snapshot"

                val saved = snapshots.find(accountViewerScopeKey("acc-alice"), 2025, "America/New_York").shouldBeRight().shouldNotBeNull()
                saved.sourcePlayCount shouldBe 2L
            } finally {
                jobScope.cancel()
            }
        }

        test("WrappedStatsService returns patterns only on all-servers Personal Wrapped") {
            val h = db()
            seedBasicTopology(h)
            val history = ExposedPlaybackHistoryRepository(h)
            val snapshots = ExposedWrappedSnapshotRepository(h)
            val users = ExposedUserRepository(h)
            val accounts = ExposedAuthAccountRepository(h)
            val prefs = ExposedUserPreferencesRepository(h)
            val library = ExposedLibraryRepository(h)

            history.insert(insertPlay("w1", "srv-1", "u-1", "Dune", "2025-04-01T20:00:00Z", year = 2021)).shouldBeRight()
            history.insert(insertPlay("w2", "srv-2", "u-2", "Blade Runner", "2025-04-01T23:00:00Z", year = 1982)).shouldBeRight()

            val wrappedService =
                WrappedStatsService(
                    analyticsQueryRepository = history,
                    userRepository = users,
                    clock = { Instant.parse("2025-05-01T12:00:00Z").toEpochMilli() },
                    authAccountRepository = accounts,
                    libraryRepository = library,
                    userPreferencesRepository = prefs,
                    wrappedSnapshotRepository = snapshots,
                )

            val alicePrincipal =
                MiruPrincipal(
                    accountId = "acc-alice",
                    username = "alice",
                    role = MiruRole.USER,
                    linkedMediaUserIds = setOf("u-1", "u-2"),
                )
            val adminPrincipal =
                MiruPrincipal(
                    accountId = "acc-admin",
                    username = "admin",
                    role = MiruRole.ADMIN,
                )

            // Personal Wrapped, all servers -> patterns populated AND highlights populated
            val personalAll = wrappedService.getWrappedStats(alicePrincipal, "2025").shouldBeRight()
            personalAll.highlights.shouldNotBeNull()
            personalAll.patterns.shouldNotBeNull().shouldNotBeEmpty()

            // Personal Wrapped, filtered by serverId -> non-breaking, patterns omitted
            val personalFiltered = wrappedService.getWrappedStats(alicePrincipal, "2025", serverId = "srv-1").shouldBeRight()
            personalFiltered.totalPlays shouldBe 1L
            personalFiltered.patterns.shouldBeNull()

            // Server-wide Wrapped (ADMIN without userId) -> never leaks personal patterns
            val serverWide = wrappedService.getWrappedStats(adminPrincipal, "2025").shouldBeRight()
            serverWide.totalPlays shouldBe 2L
            serverWide.patterns.shouldBeNull()
        }

        test("WrappedPatternsService loads enriched metadata from media_items_cache and emits metadata patterns") {
            val h = db()
            seedBasicTopology(h)
            val history = ExposedPlaybackHistoryRepository(h)
            val snapshots = ExposedWrappedSnapshotRepository(h)
            val library = ExposedLibraryRepository(h)

            library
                .upsertMediaItems(
                    listOf(
                        app.hononeko.miru.persistence.model.MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "rk-m1",
                            sectionKey = "sec-1",
                            mediaType = "movie",
                            title = "Dune",
                            year = 2021,
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                            genres = listOf("Sci-Fi"),
                            directors = listOf("Denis Villeneuve"),
                            studio = "Warner Bros.",
                            metadataSyncedAtMs = 2_000L,
                        ),
                        app.hononeko.miru.persistence.model.MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "rk-m2",
                            sectionKey = "sec-1",
                            mediaType = "movie",
                            title = "Arrival",
                            year = 2016,
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                            genres = listOf("Sci-Fi"),
                            directors = listOf("Denis Villeneuve"),
                            studio = "Paramount",
                            metadataSyncedAtMs = 2_000L,
                        ),
                        app.hononeko.miru.persistence.model.MediaItemCacheRecord(
                            serverId = "srv-2",
                            ratingKey = "rk-m3",
                            sectionKey = "sec-1",
                            mediaType = "movie",
                            title = "Sicario",
                            year = 2015,
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                            genres = listOf("Thriller"),
                            directors = listOf("Denis Villeneuve"),
                            studio = "Lionsgate",
                            metadataSyncedAtMs = 2_000L,
                        ),
                    ),
                ).shouldBeRight()

            history.insert(insertPlay("m1", "srv-1", "u-1", "Dune", "2025-02-01T20:00:00Z", year = 2021)).shouldBeRight()
            history.insert(insertPlay("m2", "srv-1", "u-1", "Arrival", "2025-03-01T20:00:00Z", year = 2016)).shouldBeRight()
            history.insert(insertPlay("m3", "srv-2", "u-2", "Sicario", "2025-04-01T20:00:00Z", year = 2015)).shouldBeRight()

            val service =
                WrappedPatternsService(
                    analyticsQueryRepository = history,
                    wrappedSnapshotRepository = snapshots,
                    libraryRepository = library,
                    clock = { Instant.parse("2025-06-01T12:00:00Z").toEpochMilli() },
                )

            val patterns =
                service
                    .getOrComputePatterns(
                        viewerScopeKey = accountViewerScopeKey("acc-alice"),
                        userIds = setOf("u-1", "u-2"),
                        year = 2025,
                        timeZone = ZoneId.of("America/New_York"),
                    ).shouldBeRight()
            val directorCard = patterns.firstOrNull { it.kind == "director_obsession" }.shouldNotBeNull()
            directorCard.headline shouldBe "Director Spotlight: Denis Villeneuve"
            directorCard.metricLabel shouldBe "3 films"
            directorCard.eyebrow shouldBe "Director"
        }

        test("WrappedStatsService KPI longestBingeStreakDays matches Watch Streak pattern in local timezone across UTC midnight") {
            val h = db()
            seedBasicTopology(h)
            val history = ExposedPlaybackHistoryRepository(h)
            val snapshots = ExposedWrappedSnapshotRepository(h)
            val users = ExposedUserRepository(h)
            val accounts = ExposedAuthAccountRepository(h)
            val prefs = ExposedUserPreferencesRepository(h)
            val library = ExposedLibraryRepository(h)

            // Europe/Bucharest is UTC+3 in July.
            // Plays on Jul 1..10 at 18:00Z (21:00 local), EXCEPT Jul 10 is watched at 22:30Z on Jul 9 ->
            // In UTC: Jul 9 has TWO plays (Jul 9 18:00Z and Jul 9 22:30Z) and Jul 10 has ZERO plays -> UTC streak = 9 days!
            // In Europe/Bucharest: Jul 9 22:30Z is Jul 10 01:30 local -> local streak = 10 days!
            for (day in 1..9) {
                val d = day.toString().padStart(2, '0')
                history.insert(insertPlay("st-$day", "srv-1", "u-1", "Film $day", "2025-07-${d}T18:00:00Z", year = 2020)).shouldBeRight()
            }
            // 22:30Z on Jul 9 = 01:30 on Jul 10 in Europe/Bucharest (UTC+3)
            history.insert(insertPlay("st-10", "srv-1", "u-1", "Film 10", "2025-07-09T22:30:00Z", year = 2020)).shouldBeRight()

            val wrappedService =
                WrappedStatsService(
                    analyticsQueryRepository = history,
                    userRepository = users,
                    clock = { Instant.parse("2025-08-01T12:00:00Z").toEpochMilli() },
                    authAccountRepository = accounts,
                    libraryRepository = library,
                    userPreferencesRepository = prefs,
                    wrappedSnapshotRepository = snapshots,
                )
            val alice =
                MiruPrincipal(
                    accountId = "acc-alice",
                    username = "alice",
                    role = MiruRole.USER,
                    linkedMediaUserIds = setOf("u-1", "u-2"),
                )

            val response = wrappedService.getWrappedStats(alice, "2025", tzRaw = "Europe/Bucharest").shouldBeRight()
            val streakCard = response.patterns.shouldNotBeNull().firstOrNull { it.kind == "longest_streak" }.shouldNotBeNull()
            streakCard.headline shouldBe "10-Day Watch Streak"
            streakCard.eyebrow shouldBe "Watch Streak"
            response.longestBingeStreakDays shouldBe 10
        }

        test("WrappedPatternsService recomputes incomplete Dec 31 snapshot on Jan 1 instead of freezing it permanently") {
            val h = db()
            seedBasicTopology(h)
            val history = ExposedPlaybackHistoryRepository(h)
            val snapshots = ExposedWrappedSnapshotRepository(h)
            val la = ZoneId.of("America/Los_Angeles")

            // Seed a recent play before Dec 31 afternoon snapshot (no 14d dry spell to compete with NYE card)
            history.insert(insertPlay("mid-1", "srv-1", "u-1", "Dune", "2025-12-25T20:00:00Z", year = 2021)).shouldBeRight()

            var nowMs = Instant.parse("2026-01-01T02:00:00Z").toEpochMilli() // 2025-12-31 18:00 PST (year 2025 still open)
            val service =
                WrappedPatternsService(
                    analyticsQueryRepository = history,
                    wrappedSnapshotRepository = snapshots,
                    clock = { nowMs },
                )

            val dec31Patterns =
                service
                    .getOrComputePatterns(
                        viewerScopeKey = accountViewerScopeKey("acc-alice"),
                        userIds = setOf("u-1"),
                        year = 2025,
                        timeZone = la,
                    ).shouldBeRight()
            dec31Patterns.none { it.kind == "occasion_nye_midnight" } shouldBe true
            val dec31Snap = snapshots.find(accountViewerScopeKey("acc-alice"), 2025, "America/Los_Angeles").shouldBeRight()
            dec31Snap.shouldNotBeNull().sourcePlayCount shouldBe 1L

            // Watch a movie right before midnight PST (2025-12-31 23:30 PST = 2026-01-01T07:30:00Z)
            history.insert(insertPlay("nye-1", "srv-1", "u-1", "Blade Runner", "2026-01-01T07:30:00Z", year = 1982)).shouldBeRight()

            // Advance clock to 2026-01-01 01:00 PST (2026-01-01T09:00:00Z): only 7h later, but 2025 has ended in PST!
            nowMs = Instant.parse("2026-01-01T09:00:00Z").toEpochMilli()
            val jan1Patterns =
                service
                    .getOrComputePatterns(
                        viewerScopeKey = accountViewerScopeKey("acc-alice"),
                        userIds = setOf("u-1"),
                        year = 2025,
                        timeZone = la,
                    ).shouldBeRight()
            jan1Patterns.any { it.kind == "occasion_nye_midnight" } shouldBe true
            val finalizedSnap = snapshots.find(accountViewerScopeKey("acc-alice"), 2025, "America/Los_Angeles").shouldBeRight()
            finalizedSnap.shouldNotBeNull().sourcePlayCount shouldBe 2L
            finalizedSnap.computedAtMs shouldBe nowMs

            // Now that the snapshot was finalized after yearEndMs, later visits reuse the frozen snapshot
            history.insert(insertPlay("late-fix", "srv-1", "u-1", "Alien", "2025-07-01T20:00:00Z", year = 1979)).shouldBeRight()
            nowMs = Instant.parse("2026-02-01T09:00:00Z").toEpochMilli()
            service
                .getOrComputePatterns(
                    viewerScopeKey = accountViewerScopeKey("acc-alice"),
                    userIds = setOf("u-1"),
                    year = 2025,
                    timeZone = la,
                ).shouldBeRight()
            val stillFrozen = snapshots.find(accountViewerScopeKey("acc-alice"), 2025, "America/Los_Angeles").shouldBeRight()
            stillFrozen.shouldNotBeNull().sourcePlayCount shouldBe 2L
        }

        test("refreshCurrentYearSnapshots on Jan 1 UTC discovers western-timezone accounts whose last play was earlier in prior year") {
            val h = db()
            seedBasicTopology(h)
            val history = ExposedPlaybackHistoryRepository(h)
            val snapshots = ExposedWrappedSnapshotRepository(h)
            val accounts = ExposedAuthAccountRepository(h)
            val prefs = ExposedUserPreferencesRepository(h)

            prefs
                .upsert(
                    UserPreferencesRecord(
                        accountId = "acc-alice",
                        timeZone = "America/Los_Angeles",
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            // Last 2025 play was in November — well before Dec 31 10:00Z
            history.insert(insertPlay("nov-1", "srv-1", "u-1", "Dune", "2025-11-15T20:00:00Z", year = 2021)).shouldBeRight()

            // At 2026-01-01T02:00:00Z it is still 2025-12-31 18:00 PST in America/Los_Angeles
            val service =
                WrappedPatternsService(
                    analyticsQueryRepository = history,
                    wrappedSnapshotRepository = snapshots,
                    authAccountRepository = accounts,
                    userPreferencesRepository = prefs,
                    clock = { Instant.parse("2026-01-01T02:00:00Z").toEpochMilli() },
                )

            val summary = service.refreshCurrentYearSnapshots().shouldBeRight()
            summary shouldContain "Refreshed 1 personal wrapped snapshot"
            val snap = snapshots.find(accountViewerScopeKey("acc-alice"), 2025, "America/Los_Angeles").shouldBeRight()
            snap.shouldNotBeNull().sourcePlayCount shouldBe 1L
        }

        test("WrappedStatsService cache key resolves admin viewer accountId so saved timezone does not poison UTC cache entry") {
            val h = db()
            seedBasicTopology(h)
            val history = ExposedPlaybackHistoryRepository(h)
            val users = ExposedUserRepository(h)
            val accounts = ExposedAuthAccountRepository(h)
            val prefs = ExposedUserPreferencesRepository(h)
            val cache = StatsResultCache()

            // Admin account acc-alice has saved timezone Asia/Tokyo
            prefs
                .upsert(
                    UserPreferencesRecord(
                        accountId = "acc-alice",
                        timeZone = "Asia/Tokyo",
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            // 2025-12-31T16:00:00Z is 2026-01-01 01:00 JST (in 2026 for Asia/Tokyo, in 2025 for UTC)
            history.insert(insertPlay("nye-jst", "srv-1", "u-1", "Spirited Away", "2025-12-31T16:00:00Z", year = 2001)).shouldBeRight()

            val wrappedService =
                WrappedStatsService(
                    analyticsQueryRepository = history,
                    userRepository = users,
                    clock = { Instant.parse("2026-01-05T12:00:00Z").toEpochMilli() },
                    authAccountRepository = accounts,
                    statsCache = cache,
                    userPreferencesRepository = prefs,
                )

            // Admin whose principal has an empty/stale linkedMediaUserIds list queries their own media user u-1 without ?tz=
            val adminOwnPartialPrincipal =
                MiruPrincipal(
                    accountId = "acc-alice",
                    username = "alice",
                    role = MiruRole.ADMIN,
                    linkedMediaUserIds = emptySet(),
                )
            val ownTokyoResult =
                wrappedService
                    .getWrappedStats(adminOwnPartialPrincipal, "2026", userId = "u-1", tzRaw = null)
                    .shouldBeRight()
            ownTokyoResult.timeZone shouldBe "Asia/Tokyo"
            ownTokyoResult.totalPlays shouldBe 1L

            // Another admin with no saved timezone queries u-1 without ?tz= — must NOT get the cached Asia/Tokyo payload
            val otherAdmin =
                MiruPrincipal(
                    accountId = "acc-other-admin",
                    username = "other",
                    role = MiruRole.ADMIN,
                    linkedMediaUserIds = emptySet(),
                )
            val otherUtcResult =
                wrappedService
                    .getWrappedStats(otherAdmin, "2026", userId = "u-1", tzRaw = null)
                    .shouldBeRight()
            otherUtcResult.timeZone shouldBe "UTC"
            otherUtcResult.totalPlays shouldBe 0L

            // Reject arbitrary fixed-offset ?tz= parameters
            for (badTz in listOf("+00:00:01", "+05:30", "UTC+2", "Z")) {
                wrappedService
                    .getWrappedStats(otherAdmin, "2026", userId = "u-1", tzRaw = badTz)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            }
        }

        test("ExposedWrappedSnapshotRepository bounds rows per viewer-year and total per viewer") {
            val h = db()
            val repo = ExposedWrappedSnapshotRepository(h, maxTimeZonesPerViewerYear = 2, maxSnapshotsPerViewer = 3)
            val scopeKey = "account:acc-bounded"

            fun snap(
                year: Int,
                tz: String,
                computedAtMs: Long,
            ) = WrappedSnapshotRecord(
                viewerScopeKey = scopeKey,
                utcYear = year,
                timeZoneId = tz,
                detectorVersion = CURRENT_DETECTOR_VERSION,
                payloadJson = """{"patterns":[]}""",
                computedAtMs = computedAtMs,
                sourcePlayCount = 1L,
                sourceMaxStoppedAtMs = 1_000L,
            )

            // 3 timezones in the same year -> oldest timezone evicted (cap = 2)
            repo.upsert(snap(2026, "UTC", 1_000L)).shouldBeRight()
            repo.upsert(snap(2026, "America/New_York", 2_000L)).shouldBeRight()
            repo.upsert(snap(2026, "Asia/Tokyo", 3_000L)).shouldBeRight()
            repo.find(scopeKey, 2026, "UTC").shouldBeRight().shouldBeNull()
            repo.find(scopeKey, 2026, "America/New_York").shouldBeRight().shouldNotBeNull()
            repo.find(scopeKey, 2026, "Asia/Tokyo").shouldBeRight().shouldNotBeNull()

            // Add 2 more years -> total viewer cap = 3 evicts oldest overall (2026 America/New_York)
            repo.upsert(snap(2025, "UTC", 4_000L)).shouldBeRight()
            repo.upsert(snap(2024, "UTC", 5_000L)).shouldBeRight()
            repo.find(scopeKey, 2026, "America/New_York").shouldBeRight().shouldBeNull()
            repo.find(scopeKey, 2026, "Asia/Tokyo").shouldBeRight().shouldNotBeNull()
            repo.find(scopeKey, 2025, "UTC").shouldBeRight().shouldNotBeNull()
            repo.find(scopeKey, 2024, "UTC").shouldBeRight().shouldNotBeNull()
        }

        test(
            "coalesces concurrent cold getOrComputePatterns, writes snapshots at BACKGROUND priority, " +
                "and clears stale current-year timezone variants on refresh",
        ) {
            val h = db()
            seedBasicTopology(h)
            val rawHistory = ExposedPlaybackHistoryRepository(h)
            val rawSnapshots = ExposedWrappedSnapshotRepository(h)
            val accounts = ExposedAuthAccountRepository(h)
            val prefs = ExposedUserPreferencesRepository(h)

            // Leave Alice on Auto timezone (null)
            prefs.upsert(UserPreferencesRecord(accountId = "acc-alice", timeZone = null, updatedAtMs = 2_000L)).shouldBeRight()
            rawHistory.insert(insertPlay("sf-1", "srv-1", "u-1", "Dune", "2026-03-01T20:00:00Z", year = 2021)).shouldBeRight()
            rawHistory.insert(insertPlay("sf-2", "srv-2", "u-2", "Arrival", "2026-03-01T23:00:00Z", year = 2016)).shouldBeRight()

            val listCalls = AtomicInteger(0)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val gatedHistory =
                object : AnalyticsQueryRepository by rawHistory {
                    override suspend fun listPersonalPlaysForPatterns(
                        userIds: Set<String>,
                        fromMs: Long,
                        toMs: Long,
                        maxRows: Int?,
                    ): Either<MiruError.PersistenceError, List<PersonalPatternPlayRow>> {
                        listCalls.incrementAndGet()
                        if (!started.isCompleted) {
                            started.complete(Unit)
                            release.await()
                        }
                        return rawHistory.listPersonalPlaysForPatterns(userIds, fromMs, toMs, maxRows)
                    }
                }

            var observedUpsertPriority: WritePriority? = null
            val instrumentedSnapshots =
                object : WrappedSnapshotRepository by rawSnapshots {
                    override suspend fun upsert(record: WrappedSnapshotRecord): Either<MiruError.PersistenceError, WrappedSnapshotRecord> {
                        observedUpsertPriority = currentCoroutineContext()[DbWritePriorityContext]?.priority
                        return rawSnapshots.upsert(record)
                    }
                }

            val fixedNow = Instant.parse("2026-05-01T12:00:00Z").toEpochMilli()
            val service =
                WrappedPatternsService(
                    analyticsQueryRepository = gatedHistory,
                    wrappedSnapshotRepository = instrumentedSnapshots,
                    authAccountRepository = accounts,
                    userPreferencesRepository = prefs,
                    clock = { fixedNow },
                    readBulkhead = AnalyticsReadBulkhead(maxConcurrent = 1, acquireTimeoutMs = 0L),
                )
            val scopeKey = accountViewerScopeKey("acc-alice")

            // 6 concurrent cold callers coalesce into 1 computation and 1 bulkhead permit
            val results =
                coroutineScope {
                    val callers =
                        (1..6).map {
                            async(Dispatchers.Default) {
                                service.getOrComputePatterns(scopeKey, setOf("u-1", "u-2"), 2026, ZoneId.of("Europe/Chisinau"))
                            }
                        }
                    withTimeout(5_000L) { started.await() }
                    delay(100L)
                    release.complete(Unit)
                    callers.awaitAll()
                }
            listCalls.get() shouldBe 1
            observedUpsertPriority shouldBe WritePriority.BACKGROUND
            results.forEach { it.shouldBeRight().shouldNotBeEmpty() }

            // Seed a frozen past-year snapshot (2025) alongside the browser-tz current-year snapshot (2026, Europe/Chisinau)
            rawSnapshots
                .upsert(
                    WrappedSnapshotRecord(
                        viewerScopeKey = scopeKey,
                        utcYear = 2025,
                        timeZoneId = "Europe/Chisinau",
                        detectorVersion = CURRENT_DETECTOR_VERSION,
                        payloadJson = """{"patterns":[]}""",
                        computedAtMs = fixedNow - 10_000L,
                        sourcePlayCount = 1L,
                        sourceMaxStoppedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            // Nightly refresh clears stale current-year timezone variants (2026 Europe/Chisinau) while preserving frozen 2025!
            service.refreshCurrentYearSnapshots().shouldBeRight() shouldContain "Refreshed 1 personal wrapped snapshot"
            rawSnapshots.find(scopeKey, 2026, "Europe/Chisinau").shouldBeRight().shouldBeNull()
            rawSnapshots.find(scopeKey, 2026, "").shouldBeRight().shouldNotBeNull()
            rawSnapshots.find(scopeKey, 2025, "Europe/Chisinau").shouldBeRight().shouldNotBeNull()
        }
    })
