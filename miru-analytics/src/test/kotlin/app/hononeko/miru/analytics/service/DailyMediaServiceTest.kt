package app.hononeko.miru.analytics.service

import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsCacheListener
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.analytics.persistence.InMemoryAnalyticsQueryRepository
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.DailyMediaBucketRow
import app.hononeko.miru.persistence.model.DailyMediaPlayRow
import app.hononeko.miru.persistence.model.PlaybackHistoryStatsRow
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.mockk
import java.time.Instant

private class CountingDailyMediaRepo(
    private val delegate: AnalyticsQueryRepository,
) : AnalyticsQueryRepository by delegate {
    var dailyMediaPlayScans = 0
    var dailyMediaBucketScans = 0
    var singleDayWindowCalls = 0
    var lastWindowBounds: Pair<Long, Long>? = null

    override suspend fun forEachDailyMediaPlay(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        onRow: (DailyMediaPlayRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> {
        dailyMediaPlayScans++
        return delegate.forEachDailyMediaPlay(serverId, userIds, fromMs, toMs, onRow)
    }

    override suspend fun forEachDailyMediaBucket(
        bucketWidthMs: Long,
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        onBucket: (DailyMediaBucketRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> {
        dailyMediaBucketScans++
        return delegate.forEachDailyMediaBucket(bucketWidthMs, serverId, userIds, fromMs, toMs, onBucket)
    }

    override suspend fun listDailyMediaBucketsForWindow(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long,
        toMs: Long,
    ): Either<MiruError.PersistenceError, List<DailyMediaBucketRow>> {
        singleDayWindowCalls++
        lastWindowBounds = fromMs to toMs
        return delegate.listDailyMediaBucketsForWindow(serverId, userIds, fromMs, toMs)
    }
}

class DailyMediaServiceTest :
    FunSpec({
        val nowMs = Instant.parse("2026-04-15T12:00:00Z").toEpochMilli()
        val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)
        val aliceUser =
            MiruPrincipal(
                accountId = "acc-alice",
                username = "alice",
                role = MiruRole.USER,
                linkedMediaUserIds = setOf("u-alice"),
            )
        val unlinkedUser =
            MiruPrincipal(
                accountId = "acc-unlinked",
                username = "unlinked",
                role = MiruRole.USER,
                linkedMediaUserIds = emptySet(),
            )

        val aliceRecord =
            UserRecord(
                id = "u-alice",
                serverId = "srv-1",
                externalUserId = "101",
                username = "alice",
                displayName = "Alice",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )
        val bobRecord =
            UserRecord(
                id = "u-bob",
                serverId = "srv-1",
                externalUserId = "102",
                username = "bob",
                displayName = "Bob",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )

        fun sampleRows(): List<PlaybackHistoryStatsRow> =
            listOf(
                PlaybackHistoryStatsRow(
                    serverId = "srv-1",
                    userId = "u-alice",
                    mediaType = "movie",
                    ratingKey = "mov-1",
                    title = "Arrival",
                    parentTitle = null,
                    grandparentTitle = null,
                    thumbPath = null,
                    librarySectionKey = null,
                    watchedDurationSec = 5_400,
                    streamDecision = "direct_play",
                    hwTranscode = false,
                    playerPlatform = null,
                    playerProduct = null,
                    stoppedAtMs = Instant.parse("2026-04-14T23:30:00Z").toEpochMilli(),
                    completionPercent = 95.0,
                    isWatched = true,
                    durationMs = 6_000_000L,
                ),
                PlaybackHistoryStatsRow(
                    serverId = "srv-1",
                    userId = "u-bob",
                    mediaType = "episode",
                    ratingKey = "ep-1",
                    title = "Pilot",
                    parentTitle = null,
                    grandparentTitle = "Severance",
                    thumbPath = null,
                    librarySectionKey = null,
                    watchedDurationSec = 3_000,
                    streamDecision = "direct_play",
                    hwTranscode = false,
                    playerPlatform = null,
                    playerProduct = null,
                    stoppedAtMs = Instant.parse("2026-04-14T18:00:00Z").toEpochMilli(),
                    completionPercent = 98.0,
                    isWatched = true,
                    durationMs = 3_100_000L,
                ),
            )

        fun userRepoMock(): UserRepository {
            val repo = mockk<UserRepository>()
            coEvery { repo.findByIds(any()) } answers {
                val ids = firstArg<Collection<String>>()
                Either.Right(listOf(aliceRecord, bobRecord).filter { user -> user.id in ids })
            }
            coEvery { repo.findById("u-alice") } returns Either.Right(aliceRecord)
            coEvery { repo.findById("u-bob") } returns Either.Right(bobRecord)
            coEvery { repo.findById("u-missing") } returns Either.Right(null)
            return repo
        }

        test("default overview and user stats skip full-window dailyMedia scans in UTC and local timezones") {
            val repo = CountingDailyMediaRepo(InMemoryAnalyticsQueryRepository(sampleRows()))
            val cache = StatsResultCache(clock = { nowMs })
            val service =
                StatsOverviewService(
                    analyticsQueryRepository = repo,
                    userRepository = userRepoMock(),
                    clock = { nowMs },
                    statsCache = cache,
                )

            for (range in listOf("1d", "7d", "30d", "90d")) {
                for (tz in listOf("UTC", "Europe/Berlin")) {
                    val overview = service.getOverviewStats(admin, rangeRaw = range, tzRaw = tz).shouldBeRight()
                    overview.playsPerDay.all { it.media.isEmpty() } shouldBe true

                    val userStats = service.getUserStats(admin, "u-alice", rangeRaw = range, tzRaw = tz).shouldBeRight()
                    userStats.playsPerDay.all { it.media.isEmpty() } shouldBe true
                }
            }

            repo.dailyMediaPlayScans shouldBe 0
            repo.dailyMediaBucketScans shouldBe 0

            // Opting in with includeDailyMedia=true triggers daily-media scan and caches separately
            val withMedia =
                service.getOverviewStats(admin, rangeRaw = "7d", tzRaw = "UTC", includeDailyMediaRaw = "true").shouldBeRight()
            withMedia.playsPerDay.single { it.date == "2026-04-14" }.media.map { it.title } shouldContainExactly
                listOf("Arrival", "Severance")
            repo.dailyMediaBucketScans shouldBe 1

            // Default cached entry remains empty (separate cache variant)
            val cachedDefault = service.getOverviewStats(admin, rangeRaw = "7d", tzRaw = "UTC").shouldBeRight()
            cachedDefault.playsPerDay.single { it.date == "2026-04-14" }.media.shouldBeEmpty()
        }

        test("single-day overview and user daily-media endpoints cache in StatsResultCache and invalidate on playback writes") {
            val repo = CountingDailyMediaRepo(InMemoryAnalyticsQueryRepository(sampleRows()))
            val hits = mutableListOf<Pair<StatsCacheEndpoint<*>, Boolean>>()
            val cache =
                StatsResultCache(
                    clock = { nowMs },
                    listener =
                        StatsCacheListener { endpoint, hit ->
                            hits += endpoint to hit
                        },
                )
            val service =
                StatsOverviewService(
                    analyticsQueryRepository = repo,
                    userRepository = userRepoMock(),
                    clock = { nowMs },
                    statsCache = cache,
                )

            // First call misses cache and queries only [2026-04-14T00:00:00Z, 2026-04-14T23:59:59.999Z]
            val first = service.getOverviewDailyMedia(admin, dateRaw = "2026-04-14", metricRaw = "duration", tzRaw = "UTC").shouldBeRight()
            first.date shouldBe "2026-04-14"
            first.timeZone shouldBe "UTC"
            first.metric shouldBe "duration"
            first.media.map { it.title } shouldContainExactly listOf("Arrival", "Severance")
            repo.singleDayWindowCalls shouldBe 1
            repo.lastWindowBounds shouldBe
                (Instant.parse("2026-04-14T00:00:00Z").toEpochMilli() to Instant.parse("2026-04-14T23:59:59.999Z").toEpochMilli())

            // Second call hits cache without touching repository
            val second = service.getOverviewDailyMedia(admin, dateRaw = "2026-04-14", metricRaw = "duration", tzRaw = "UTC").shouldBeRight()
            second shouldBe first
            repo.singleDayWindowCalls shouldBe 1

            // Playback invalidation evicts overview daily media entry
            cache.invalidatePlayback(serverId = "srv-1", userId = "u-alice", nowMs = nowMs + 1_000L)
            service.getOverviewDailyMedia(admin, dateRaw = "2026-04-14", metricRaw = "duration", tzRaw = "UTC").shouldBeRight()
            repo.singleDayWindowCalls shouldBe 2

            // User daily media uses UserDailyMedia endpoint and shifts 23:30 UTC onto 2026-04-15 in Europe/Berlin
            val aliceBerlin =
                service.getUserDailyMedia(aliceUser, "u-alice", dateRaw = "2026-04-15", tzRaw = "Europe/Berlin").shouldBeRight()
            aliceBerlin.media.map { it.title } shouldContainExactly listOf("Arrival")
            repo.singleDayWindowCalls shouldBe 3

            val aliceBerlinHit =
                service.getUserDailyMedia(aliceUser, "u-alice", dateRaw = "2026-04-15", tzRaw = "Europe/Berlin").shouldBeRight()
            aliceBerlinHit shouldBe aliceBerlin
            repo.singleDayWindowCalls shouldBe 3

            hits shouldContainExactly
                listOf(
                    StatsCacheEndpoint.OverviewDailyMedia to false,
                    StatsCacheEndpoint.OverviewDailyMedia to true,
                    StatsCacheEndpoint.OverviewDailyMedia to false,
                    StatsCacheEndpoint.UserDailyMedia to false,
                    StatsCacheEndpoint.UserDailyMedia to true,
                )
        }

        test("daily-media validates parameters, enforces RBAC, and handles unlinked users and skipped DST dates") {
            val repo = CountingDailyMediaRepo(InMemoryAnalyticsQueryRepository(sampleRows()))
            val service =
                StatsOverviewService(
                    analyticsQueryRepository = repo,
                    userRepository = userRepoMock(),
                    clock = { nowMs },
                )

            // Validation errors
            service
                .getOverviewDailyMedia(admin, dateRaw = null)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            service
                .getOverviewDailyMedia(admin, dateRaw = "2026-02-30")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            service
                .getOverviewDailyMedia(admin, dateRaw = "2026-4-1")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            service
                .getOverviewDailyMedia(admin, dateRaw = "2026-04-14", metricRaw = "bad")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            service
                .getOverviewDailyMedia(admin, dateRaw = "2026-04-14", tzRaw = "Mars/Olympus")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            service
                .getOverviewStats(admin, rangeRaw = "7d", includeDailyMediaRaw = "maybe")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            service
                .getUserStats(admin, "u-alice", rangeRaw = "7d", includeDailyMediaRaw = "1")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            service
                .getUserDailyMedia(admin, "   ", dateRaw = "2026-04-14")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            // RBAC: non-admin cannot inspect another user
            service.getUserDailyMedia(aliceUser, "u-bob", dateRaw = "2026-04-14").shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            // Unknown user returns NotFound
            service.getUserDailyMedia(admin, "u-missing", dateRaw = "2026-04-14").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

            // Unlinked user returns empty media without querying DB
            val unlinkedRes = service.getOverviewDailyMedia(unlinkedUser, dateRaw = "2026-04-14").shouldBeRight()
            unlinkedRes.media.shouldBeEmpty()

            // Skipped calendar day (Pacific/Apia skipped 2011-12-30) returns empty media without querying DB
            val skippedRes = service.getOverviewDailyMedia(admin, dateRaw = "2011-12-30", tzRaw = "Pacific/Apia").shouldBeRight()
            skippedRes.media.shouldBeEmpty()
            repo.singleDayWindowCalls shouldBe 0
        }
    })
