package app.hononeko.miru.analytics.cache

import app.hononeko.miru.analytics.service.AnalyticsMetric
import app.hononeko.miru.analytics.service.DecisionBreakdown
import app.hononeko.miru.analytics.service.HeatmapStats
import app.hononeko.miru.analytics.service.OverviewStats
import app.hononeko.miru.analytics.service.TopMediaStat
import app.hononeko.miru.analytics.service.WrappedStats
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.library.LibraryStorageRoi
import app.hononeko.miru.library.SectionStorageRoi
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private val EMPTY_DECISIONS =
    DecisionBreakdown(
        directPlay = 0L,
        directStream = 0L,
        transcode = 0L,
        hwTranscode = 0L,
        total = 0L,
        directPlayPercent = 0.0,
        directStreamPercent = 0.0,
        transcodePercent = 0.0,
        hwTranscodePercent = 0.0,
    )

private fun overview(
    totalPlays: Long,
    titles: List<String> = emptyList(),
): OverviewStats =
    OverviewStats(
        range = "all",
        totalPlays = totalPlays,
        totalWatchDurationSec = 0L,
        activeUsers = 0,
        playsPerDay = emptyList(),
        topMovies = titles.map { TopMediaStat(ratingKey = it, title = it, playCount = 1L, watchDurationSec = 1L) },
        topShows = emptyList(),
        decisionBreakdown = EMPTY_DECISIONS,
    )

private fun overviewKey(
    generation: Long = 0L,
    scopedUserIds: Set<String>? = null,
    serverId: String? = null,
    period: String = "all",
    utcDay: Long? = null,
    viewerId: String? = null,
): StatsCacheKey<OverviewStats> =
    StatsCacheKey(
        generation = generation,
        endpoint = StatsCacheEndpoint.Overview,
        serverId = serverId,
        scopedUserIds = scopedUserIds,
        viewerId = viewerId,
        period = period,
        metric = AnalyticsMetric.PLAYS,
        utcDay = utcDay,
    )

private fun libraryRoi(playCount: Long): LibraryStorageRoi =
    LibraryStorageRoi(
        range = "90d",
        totalSizeBytes = 1_000L,
        itemCount = 1,
        watchDurationSec = 60L,
        playCount = playCount,
        activeSizeBytes = 1_000L,
        archiveSizeBytes = 0L,
        neverPlayedSizeBytes = 0L,
        dormantSizeBytes = 0L,
        sections = emptyList(),
        qualityTiers = emptyList(),
    )

private fun sectionRoi(
    serverId: String,
    playCount: Long,
): SectionStorageRoi =
    SectionStorageRoi(
        range = "all",
        serverId = serverId,
        sectionKey = "sec-1",
        title = "Movies",
        sectionType = "movie",
        itemCount = 1,
        totalSizeBytes = 1_000L,
        watchDurationSec = 60L,
        playCount = playCount,
        activeSizeBytes = 1_000L,
        archiveSizeBytes = 0L,
        neverPlayedSizeBytes = 0L,
        dormantSizeBytes = 0L,
        qualityTiers = emptyList(),
    )

private fun libraryRoiKey(
    generation: Long = 0L,
    serverId: String? = null,
    period: String = "90d",
): StatsCacheKey<LibraryStorageRoi> =
    StatsCacheKey(
        generation = generation,
        endpoint = StatsCacheEndpoint.LibraryStorageRoi,
        serverId = serverId,
        scopedUserIds = null,
        viewerId = null,
        period = period,
        metric = AnalyticsMetric.DURATION,
        utcDay = null,
    )

private fun sectionRoiKey(
    generation: Long = 0L,
    serverId: String,
): StatsCacheKey<SectionStorageRoi> =
    StatsCacheKey(
        generation = generation,
        endpoint = StatsCacheEndpoint.SectionStorageRoi,
        serverId = serverId,
        scopedUserIds = null,
        viewerId = null,
        period = "all",
        metric = AnalyticsMetric.DURATION,
        utcDay = null,
        variant = "sec-1",
    )

private fun wrappedPayload(totalPlays: Long): WrappedStats =
    WrappedStats(
        year = 2026,
        totalPlays = totalPlays,
        totalWatchDurationSec = 0L,
        completedPlays = 0L,
        averageCompletionPercent = 0.0,
        longestBingeStreakDays = 0,
        activeDaysCount = 0,
        uniqueMoviesCount = 0,
        uniqueShowsCount = 0,
        topMovies = emptyList(),
        topShows = emptyList(),
        mostRewatched = emptyList(),
        topPlatforms = emptyList(),
        topClients = emptyList(),
        decisionBreakdown = EMPTY_DECISIONS,
        playsByMonth = emptyList(),
    )

private fun wrappedKey(
    generation: Long = 0L,
    serverId: String? = null,
    scopedUserIds: Set<String>? = null,
): StatsCacheKey<WrappedStats> =
    StatsCacheKey(
        generation = generation,
        endpoint = StatsCacheEndpoint.Wrapped,
        serverId = serverId,
        scopedUserIds = scopedUserIds,
        viewerId = null,
        period = "2026",
        metric = AnalyticsMetric.PLAYS,
        utcDay = null,
    )

private fun heatmapKey(
    generation: Long = 0L,
    serverId: String? = null,
    scopedUserIds: Set<String>? = null,
): StatsCacheKey<HeatmapStats> =
    StatsCacheKey(
        generation = generation,
        endpoint = StatsCacheEndpoint.Heatmap,
        serverId = serverId,
        scopedUserIds = scopedUserIds,
        viewerId = null,
        period = "7d",
        metric = AnalyticsMetric.PLAYS,
        utcDay = 20_000L,
    )

private class RecordingListener : StatsCacheListener {
    val lookups: MutableList<Pair<String, Boolean>> = Collections.synchronizedList(mutableListOf())

    override fun onLookup(
        endpoint: StatsCacheEndpoint<*>,
        hit: Boolean,
    ) {
        lookups += endpoint.label to hit
    }
}

class StatsResultCacheTest :
    FunSpec({
        test("serves a cached payload until it expires and reports hits and misses") {
            val listener = RecordingListener()
            val cache = StatsResultCache(ttlMs = 1_000L).also { it.listener = listener }
            val computations = AtomicInteger()
            val compute = suspend { Either.Right(overview(totalPlays = computations.incrementAndGet().toLong())) }

            cache.getOrCompute(overviewKey(), nowMs = 0L, compute = compute).shouldBeRight().totalPlays shouldBe 1L
            val warm = cache.getOrCompute(overviewKey(), nowMs = 999L, compute = compute).shouldBeRight()
            warm.totalPlays shouldBe 1L
            computations.get() shouldBe 1

            cache.getOrCompute(overviewKey(), nowMs = 1_000L, compute = compute).shouldBeRight().totalPlays shouldBe 2L
            listener.lookups shouldContainExactly listOf("overview" to false, "overview" to true, "overview" to false)
        }

        test("keys entries by every field, so another scope, server, period or day misses") {
            val cache = StatsResultCache()
            val computations = AtomicInteger()
            val compute = suspend { Either.Right(overview(totalPlays = computations.incrementAndGet().toLong())) }
            val keys =
                listOf(
                    overviewKey(),
                    overviewKey(scopedUserIds = emptySet()),
                    overviewKey(scopedUserIds = setOf("u-alice")),
                    overviewKey(scopedUserIds = setOf("u-alice", "u-bob")),
                    overviewKey(serverId = "srv-1"),
                    overviewKey(period = "7d", utcDay = 20_000L),
                    overviewKey(period = "7d", utcDay = 20_001L),
                )

            keys.forEach { cache.getOrCompute(it, nowMs = 0L, compute = compute).shouldBeRight() }
            computations.get() shouldBe keys.size
            keys.forEachIndexed { index, key ->
                cache.getOrCompute(key, nowMs = 0L, compute = compute).shouldBeRight().totalPlays shouldBe index + 1L
            }
            computations.get() shouldBe keys.size
            // Sets compare by content, so a scope resolved again on the next request still hits
            cache.getOrCompute(overviewKey(scopedUserIds = linkedSetOf("u-bob", "u-alice")), nowMs = 0L, compute = compute)
                .shouldBeRight()
                .totalPlays shouldBe 4L
        }

        test("invalidate drops every payload and moves keys to a new generation") {
            val cache = StatsResultCache()
            val computations = AtomicInteger()
            val compute = suspend { Either.Right(overview(totalPlays = computations.incrementAndGet().toLong())) }

            cache.getOrCompute(overviewKey(generation = cache.currentGeneration()), nowMs = 0L, compute = compute).shouldBeRight()
            cache.entryCount() shouldBe 1
            cache.invalidate()
            cache.entryCount() shouldBe 0
            cache.sizeBytes() shouldBe 0L
            cache.currentGeneration() shouldBe 1L

            // A key built before the write finds nothing and stores nothing
            cache.getOrCompute(overviewKey(generation = 0L), nowMs = 0L, compute = compute).shouldBeRight().totalPlays shouldBe 2L
            cache.entryCount() shouldBe 0
            cache.getOrCompute(overviewKey(generation = 1L), nowMs = 0L, compute = compute).shouldBeRight().totalPlays shouldBe 3L
            cache.getOrCompute(overviewKey(generation = 1L), nowMs = 0L, compute = compute).shouldBeRight().totalPlays shouldBe 3L
        }

        test("does not store a payload computed while a write landed") {
            val cache = StatsResultCache()
            val key = overviewKey(generation = cache.currentGeneration())

            cache
                .getOrCompute(key, nowMs = 0L) {
                    cache.invalidate()
                    Either.Right(overview(totalPlays = 1L))
                }.shouldBeRight()

            cache.entryCount() shouldBe 0
        }

        test("never caches errors") {
            val cache = StatsResultCache()
            val computations = AtomicInteger()
            val failing = suspend {
                computations.incrementAndGet()
                Either.Left(MiruError.PersistenceError(operation = "stats", message = "database unavailable"))
            }

            cache.getOrCompute(overviewKey(), nowMs = 0L, compute = failing).shouldBeLeft()
            cache.getOrCompute(overviewKey(), nowMs = 0L, compute = failing).shouldBeLeft()
            computations.get() shouldBe 2
            cache.entryCount() shouldBe 0
        }

        test("evicts the least recently used payload beyond the entry limit") {
            val cache = StatsResultCache(maxEntries = 2)
            val computations = AtomicInteger()
            val compute = suspend { Either.Right(overview(totalPlays = computations.incrementAndGet().toLong())) }
            val first = overviewKey(serverId = "srv-1")
            val second = overviewKey(serverId = "srv-2")
            val third = overviewKey(serverId = "srv-3")

            cache.getOrCompute(first, nowMs = 0L, compute = compute)
            cache.getOrCompute(second, nowMs = 0L, compute = compute)
            // Touching the first makes the second the eldest
            cache.getOrCompute(first, nowMs = 0L, compute = compute)
            cache.getOrCompute(third, nowMs = 0L, compute = compute)

            cache.entryCount() shouldBe 2
            computations.get() shouldBe 3
            cache.getOrCompute(first, nowMs = 0L, compute = compute).shouldBeRight().totalPlays shouldBe 1L
            cache.getOrCompute(second, nowMs = 0L, compute = compute).shouldBeRight().totalPlays shouldBe 4L
        }

        test("stays within the byte budget and skips a payload too large to share it") {
            val cache =
                StatsResultCache(
                    maxBytes = 100L,
                    maxEntryBytes = 60L,
                    weigher = { _, value -> (value as OverviewStats).totalPlays },
                )
            val sized = { weight: Long -> suspend { Either.Right(overview(totalPlays = weight)) } }

            cache.getOrCompute(overviewKey(serverId = "a"), nowMs = 0L, compute = sized(40L))
            cache.getOrCompute(overviewKey(serverId = "b"), nowMs = 0L, compute = sized(40L))
            cache.sizeBytes() shouldBe 80L
            cache.getOrCompute(overviewKey(serverId = "c"), nowMs = 0L, compute = sized(50L))
            cache.sizeBytes() shouldBe 90L
            cache.entryCount() shouldBe 2

            val oversized = cache.getOrCompute(overviewKey(serverId = "d"), nowMs = 0L, compute = sized(61L)).shouldBeRight()
            oversized.totalPlays shouldBe 61L
            cache.sizeBytes() shouldBe 90L
            cache.entryCount() shouldBe 2
        }

        test("pre-compresses large JSON payloads and weighs entries by retained bytes") {
            val smallPayload = StatsCacheEndpoint.Overview.encode(overview(totalPlays = 1L))
            smallPayload.isCompressed shouldBe false
            smallPayload.retainedBytes shouldBeGreaterThan 0L

            val largeDto =
                overview(
                    totalPlays = 1L,
                    titles = (1..200).map { "Title $it — ${"abcdef0123456789".repeat(2)}-${it * 7919}" },
                )
            val largePayload = StatsCacheEndpoint.Overview.encode(largeDto)
            largePayload.isCompressed shouldBe true
            largePayload.uncompressedSize shouldBeGreaterThan PRECOMPRESS_MIN_BYTES
            largePayload.storedSizeBytes shouldBeLessThan (largePayload.uncompressedSize / 2)
            largePayload.retainedBytes shouldBeGreaterThan smallPayload.retainedBytes

            // Round-trip uncompressed streaming matches decoded DTO
            val out = ByteArrayOutputStream()
            largePayload.writeUncompressedTo(out)
            out.size() shouldBe largePayload.uncompressedSize
            StatsCacheEndpoint.Overview.decode(largePayload) shouldBe largeDto

            val smallOut = ByteArrayOutputStream()
            smallPayload.writeUncompressedTo(smallOut)
            smallOut.toString(StandardCharsets.UTF_8).contains("\"totalPlays\":1") shouldBe true

            shouldThrow<ClassCastException> {
                estimatedRetainedBytes(StatsCacheEndpoint.Clients, overview(totalPlays = 1L))
            }
        }

        test("getOrComputeEncoded returns shared pre-encoded bytes on hits and Direct when disabled") {
            val cache = StatsResultCache()
            val computations = AtomicInteger()
            val compute = suspend {
                Either.Right(
                    overview(
                        totalPlays = computations.incrementAndGet().toLong(),
                        titles = (1..50).map { "Movie $it" },
                    ),
                )
            }

            val first =
                cache
                    .getOrComputeEncoded(overviewKey(), nowMs = 0L, compute = compute)
                    .shouldBeRight()
                    .shouldBeInstanceOf<StatsHttpResponse.PreEncoded<OverviewStats>>()
            first.payload.isCompressed shouldBe true

            val second =
                cache
                    .getOrComputeEncoded(overviewKey(), nowMs = 10L, compute = compute)
                    .shouldBeRight()
                    .shouldBeInstanceOf<StatsHttpResponse.PreEncoded<OverviewStats>>()
            second.payload shouldBeSameInstanceAs first.payload
            computations.get() shouldBe 1

            val disabled = StatsResultCache(maxBytes = 0L)
            val direct =
                disabled
                    .getOrComputeEncoded(overviewKey(), nowMs = 0L, compute = compute)
                    .shouldBeRight()
                    .shouldBeInstanceOf<StatsHttpResponse.Direct<OverviewStats>>()
            direct.value.totalPlays shouldBe 2L
        }

        test("runs concurrent misses for one key once and shares the result") {
            runTest {
                val listener = RecordingListener()
                val cache = StatsResultCache().also { it.listener = listener }
                val computations = AtomicInteger()
                val gate = CompletableDeferred<Unit>()
                val payload = overview(totalPlays = 7L)
                val compute = suspend {
                    computations.incrementAndGet()
                    gate.await()
                    Either.Right(payload)
                }

                val callers = (1..8).map { async { cache.getOrCompute(overviewKey(), nowMs = 0L, compute = compute) } }
                testScheduler.runCurrent()
                computations.get() shouldBe 1
                gate.complete(Unit)

                callers.awaitAll().forEach { it.shouldBeRight() shouldBeSameInstanceAs payload }
                computations.get() shouldBe 1
                listener.lookups.count { !it.second } shouldBe 1
                listener.lookups.count { it.second } shouldBe 7
            }
        }

        test("shares an error with the callers waiting on it without caching it") {
            runTest {
                val cache = StatsResultCache()
                val computations = AtomicInteger()
                val gate = CompletableDeferred<Unit>()
                val compute = suspend {
                    computations.incrementAndGet()
                    gate.await()
                    Either.Left(MiruError.PersistenceError(operation = "stats", message = "database unavailable"))
                }

                val callers = (1..3).map { async { cache.getOrCompute(overviewKey(), nowMs = 0L, compute = compute) } }
                testScheduler.runCurrent()
                gate.complete(Unit)

                callers.awaitAll().forEach { it.shouldBeLeft() }
                computations.get() shouldBe 1
                cache.entryCount() shouldBe 0
            }
        }

        test("a waiting caller takes over when the caller running the computation is cancelled") {
            runTest {
                val cache = StatsResultCache()
                val computations = AtomicInteger()
                val leaderGate = CompletableDeferred<Unit>()
                val leader =
                    async {
                        cache.getOrCompute(overviewKey(), nowMs = 0L) {
                            computations.incrementAndGet()
                            leaderGate.await()
                            Either.Right(overview(totalPlays = 1L))
                        }
                    }
                testScheduler.runCurrent()
                val follower =
                    async {
                        cache.getOrCompute(overviewKey(), nowMs = 0L) {
                            computations.incrementAndGet()
                            Either.Right(overview(totalPlays = 2L))
                        }
                    }
                testScheduler.runCurrent()

                leader.cancel()
                follower.await().shouldBeRight().totalPlays shouldBe 2L
                computations.get() shouldBe 2
                cache.getOrCompute(overviewKey(), nowMs = 0L) { error("cached") }.shouldBeRight().totalPlays shouldBe 2L
            }
        }

        test("a waiting caller runs the computation itself when the running one throws") {
            runTest {
                val cache = StatsResultCache()
                val gate = CompletableDeferred<Unit>()
                val leader =
                    async {
                        runCatching {
                            cache.getOrCompute(overviewKey(), nowMs = 0L) {
                                gate.await()
                                error("boom")
                            }
                        }
                    }
                testScheduler.runCurrent()
                val follower = async { cache.getOrCompute(overviewKey(), nowMs = 0L) { Either.Right(overview(totalPlays = 3L)) } }
                testScheduler.runCurrent()
                gate.complete(Unit)

                leader.await().exceptionOrNull()?.message shouldBe "boom"
                follower.await().shouldBeRight().totalPlays shouldBe 3L
            }
        }

        test("a cache with no memory computes every sequential call and still coalesces concurrent requests") {
            runTest {
                val cache = StatsResultCache(maxBytes = 0L)
                val computations = AtomicInteger()
                val gate = CompletableDeferred<Unit>()
                val concurrentCompute = suspend {
                    val count = computations.incrementAndGet()
                    gate.await()
                    Either.Right(overview(totalPlays = count.toLong()))
                }

                cache.enabled shouldBe false
                // 6 concurrent callers on a disabled cache coalesce into 1 compute without persisting
                val concurrent =
                    (1..6).map { async { cache.getOrCompute(overviewKey(), nowMs = 0L, compute = concurrentCompute) } }
                testScheduler.runCurrent()
                computations.get() shouldBe 1
                gate.complete(Unit)
                concurrent.awaitAll().forEach { it.shouldBeRight().totalPlays shouldBe 1L }
                cache.entryCount() shouldBe 0

                // Concurrent encoded calls on an inactive follower also coalesce and return Direct
                val followerActive = AtomicBoolean(false)
                val followerCache = StatsResultCache(isCacheActive = followerActive::get)
                val followerComputes = AtomicInteger()
                val followerGate = CompletableDeferred<Unit>()
                val followerCallers =
                    (1..4).map {
                        async {
                            followerCache.getOrComputeEncoded(overviewKey(), nowMs = 0L) {
                                val c = followerComputes.incrementAndGet()
                                followerGate.await()
                                Either.Right(overview(totalPlays = c.toLong()))
                            }
                        }
                    }
                testScheduler.runCurrent()
                followerComputes.get() shouldBe 1
                followerGate.complete(Unit)
                followerCallers.awaitAll().forEach { res ->
                    res
                        .shouldBeRight()
                        .shouldBeInstanceOf<StatsHttpResponse.Direct<OverviewStats>>()
                        .value.totalPlays shouldBe 1L
                }
                followerCache.entryCount() shouldBe 0

                // Sequential call on disabled cache runs again (nothing persisted)
                val seq =
                    cache.getOrCompute(overviewKey(), nowMs = 0L) {
                        Either.Right(overview(totalPlays = computations.incrementAndGet().toLong()))
                    }
                seq.shouldBeRight().totalPlays shouldBe 2L
                computations.get() shouldBe 2
                cache.entryCount() shouldBe 0
            }
        }

        test("isolates cached entries by timeZoneId") {
            val cache = StatsResultCache()
            val computations = AtomicInteger()
            val compute = suspend { Either.Right(overview(totalPlays = computations.incrementAndGet().toLong())) }
            val tzKeys =
                listOf(
                    overviewKey().copy(timeZoneId = null),
                    overviewKey().copy(timeZoneId = "UTC"),
                    overviewKey().copy(timeZoneId = "America/New_York"),
                )

            tzKeys.forEach { cache.getOrCompute(it, nowMs = 0L, compute = compute).shouldBeRight() }
            computations.get() shouldBe 3

            tzKeys.forEachIndexed { idx, key ->
                cache.getOrCompute(key, nowMs = 0L, compute = compute).shouldBeRight().totalPlays shouldBe (idx + 1).toLong()
            }
            computations.get() shouldBe 3
        }

        test("invalidatePlayback evicts matching server, viewer, and StorageRoi scopes while leaving unrelated servers warm") {
            val cache = StatsResultCache()
            val ovComputes = AtomicInteger()
            val roiComputes = AtomicInteger()
            val ovCompute = suspend { Either.Right(overview(totalPlays = ovComputes.incrementAndGet().toLong())) }
            val roiCompute = suspend { Either.Right(libraryRoi(playCount = roiComputes.incrementAndGet().toLong())) }

            StatsCacheEndpoint.LibraryStorageRoi.isPlaybackBacked.shouldBeTrue()
            StatsCacheEndpoint.SectionStorageRoi.isPlaybackBacked.shouldBeTrue()
            StatsCacheEndpoint.BundleStorageRoi.isPlaybackBacked.shouldBeTrue()

            val allServersAdmin = overviewKey(serverId = null, scopedUserIds = null, period = "30d")
            val srv1Admin = overviewKey(serverId = "srv-1", scopedUserIds = null, period = "30d")
            val srv2Admin = overviewKey(serverId = "srv-2", scopedUserIds = null, period = "30d")
            val srv1Alice = overviewKey(serverId = "srv-1", scopedUserIds = setOf("u-alice"), period = "30d")
            val srv1Bob = overviewKey(serverId = "srv-1", scopedUserIds = setOf("u-bob"), period = "30d")
            val globalAlice = overviewKey(serverId = null, scopedUserIds = setOf("u-alice", "u-alice-jf"), period = "30d")
            val srv1Roi = libraryRoiKey(serverId = "srv-1")
            val srv2Roi = libraryRoiKey(serverId = "srv-2")
            val allRoi = libraryRoiKey(serverId = null)

            listOf(allServersAdmin, srv1Admin, srv2Admin, srv1Alice, srv1Bob, globalAlice).forEach {
                cache.getOrCompute(it, nowMs = 0L, compute = ovCompute).shouldBeRight()
            }
            cache.getOrCompute(srv1Roi, nowMs = 0L, compute = roiCompute).shouldBeRight()
            cache.getOrCompute(srv2Roi, nowMs = 0L, compute = roiCompute).shouldBeRight()
            cache.getOrCompute(allRoi, nowMs = 0L, compute = roiCompute).shouldBeRight()
            ovComputes.get() shouldBe 6
            roiComputes.get() shouldBe 3

            cache.invalidatePlayback(serverId = "srv-1", userId = "u-alice", nowMs = 100L)

            // Unrelated server (overview + StorageRoi) and unrelated viewer stay warm
            cache.getOrCompute(srv2Admin.copy(generation = cache.currentGeneration()), nowMs = 100L, compute = ovCompute)
                .shouldBeRight().totalPlays shouldBe 3L
            cache.getOrCompute(srv1Bob.copy(generation = cache.currentGeneration()), nowMs = 100L, compute = ovCompute)
                .shouldBeRight().totalPlays shouldBe 5L
            cache.getOrCompute(srv2Roi.copy(generation = cache.currentGeneration()), nowMs = 100L, compute = roiCompute)
                .shouldBeRight().playCount shouldBe 2L
            ovComputes.get() shouldBe 6
            roiComputes.get() shouldBe 3

            // Affected entries (global admin, srv-1 admin, srv-1 alice, global alice, srv-1 StorageRoi, global StorageRoi) recompute
            cache.getOrCompute(allServersAdmin.copy(generation = cache.currentGeneration()), nowMs = 100L, compute = ovCompute)
                .shouldBeRight().totalPlays shouldBe 7L
            cache.getOrCompute(srv1Admin.copy(generation = cache.currentGeneration()), nowMs = 100L, compute = ovCompute)
                .shouldBeRight().totalPlays shouldBe 8L
            cache.getOrCompute(srv1Alice.copy(generation = cache.currentGeneration()), nowMs = 100L, compute = ovCompute)
                .shouldBeRight().totalPlays shouldBe 9L
            cache.getOrCompute(globalAlice.copy(generation = cache.currentGeneration()), nowMs = 100L, compute = ovCompute)
                .shouldBeRight().totalPlays shouldBe 10L
            cache.getOrCompute(srv1Roi.copy(generation = cache.currentGeneration()), nowMs = 100L, compute = roiCompute)
                .shouldBeRight().playCount shouldBe 4L
            cache.getOrCompute(allRoi.copy(generation = cache.currentGeneration()), nowMs = 100L, compute = roiCompute)
                .shouldBeRight().playCount shouldBe 5L
        }

        test("invalidateLibrary evicts only affected StorageRoi entries and leaves playback stats and other servers warm") {
            val cache = StatsResultCache()
            val ovComputes = AtomicInteger()
            val roiComputes = AtomicInteger()
            val secComputes = AtomicInteger()

            val srv1Overview = overviewKey(serverId = "srv-1", period = "30d")
            val srv1Roi = libraryRoiKey(serverId = "srv-1")
            val srv2Roi = libraryRoiKey(serverId = "srv-2")
            val allRoi = libraryRoiKey(serverId = null)
            val srv1Sec = sectionRoiKey(serverId = "srv-1")
            val srv2Sec = sectionRoiKey(serverId = "srv-2")

            cache.getOrCompute(srv1Overview, nowMs = 0L) { Either.Right(overview(ovComputes.incrementAndGet().toLong())) }.shouldBeRight()
            cache.getOrCompute(srv1Roi, nowMs = 0L) { Either.Right(libraryRoi(roiComputes.incrementAndGet().toLong())) }.shouldBeRight()
            cache.getOrCompute(srv2Roi, nowMs = 0L) { Either.Right(libraryRoi(roiComputes.incrementAndGet().toLong())) }.shouldBeRight()
            cache.getOrCompute(allRoi, nowMs = 0L) { Either.Right(libraryRoi(roiComputes.incrementAndGet().toLong())) }.shouldBeRight()
            cache.getOrCompute(srv1Sec, nowMs = 0L) { Either.Right(sectionRoi("srv-1", secComputes.incrementAndGet().toLong())) }
                .shouldBeRight()
            cache.getOrCompute(srv2Sec, nowMs = 0L) { Either.Right(sectionRoi("srv-2", secComputes.incrementAndGet().toLong())) }
                .shouldBeRight()

            cache.invalidateLibrary(serverId = "srv-1", nowMs = 100L)

            // Playback overview and srv-2 StorageRoi remain warm
            cache.getOrCompute(srv1Overview.copy(generation = cache.currentGeneration()), nowMs = 100L) {
                Either.Right(overview(ovComputes.incrementAndGet().toLong()))
            }.shouldBeRight().totalPlays shouldBe 1L
            cache.getOrCompute(srv2Roi.copy(generation = cache.currentGeneration()), nowMs = 100L) {
                Either.Right(libraryRoi(roiComputes.incrementAndGet().toLong()))
            }.shouldBeRight().playCount shouldBe 2L
            cache.getOrCompute(srv2Sec.copy(generation = cache.currentGeneration()), nowMs = 100L) {
                Either.Right(sectionRoi("srv-2", secComputes.incrementAndGet().toLong()))
            }.shouldBeRight().playCount shouldBe 2L
            ovComputes.get() shouldBe 1
            roiComputes.get() shouldBe 3
            secComputes.get() shouldBe 2

            // srv-1 and cross-server StorageRoi recompute
            cache.getOrCompute(srv1Roi.copy(generation = cache.currentGeneration()), nowMs = 100L) {
                Either.Right(libraryRoi(roiComputes.incrementAndGet().toLong()))
            }.shouldBeRight().playCount shouldBe 4L
            cache.getOrCompute(allRoi.copy(generation = cache.currentGeneration()), nowMs = 100L) {
                Either.Right(libraryRoi(roiComputes.incrementAndGet().toLong()))
            }.shouldBeRight().playCount shouldBe 5L
            cache.getOrCompute(srv1Sec.copy(generation = cache.currentGeneration()), nowMs = 100L) {
                Either.Right(sectionRoi("srv-1", secComputes.incrementAndGet().toLong()))
            }.shouldBeRight().playCount shouldBe 3L
        }

        test("scoped invalidation rejects storing concurrent affected reads while allowing unaffected reads to cache") {
            val cache = StatsResultCache()
            val affectedKey = overviewKey(generation = cache.currentGeneration(), serverId = "srv-1", scopedUserIds = setOf("u-alice"))
            cache.getOrCompute(affectedKey, nowMs = 0L) {
                cache.invalidatePlayback(serverId = "srv-1", userId = "u-alice", nowMs = 10L)
                Either.Right(overview(totalPlays = 1L))
            }.shouldBeRight()
            cache.entryCount() shouldBe 0

            val unaffectedKey = overviewKey(generation = cache.currentGeneration(), serverId = "srv-2", scopedUserIds = setOf("u-bob"))
            cache.getOrCompute(unaffectedKey, nowMs = 20L) {
                cache.invalidatePlayback(serverId = "srv-1", userId = "u-alice", nowMs = 25L)
                Either.Right(overview(totalPlays = 99L))
            }.shouldBeRight()
            cache.entryCount() shouldBe 1
            cache.getOrCompute(unaffectedKey.copy(generation = cache.currentGeneration()), nowMs = 30L) {
                error("should have cached unaffected read")
            }.shouldBeRight().totalPlays shouldBe 99L
        }

        test("SWR eligibility targets coarse ranges, wrapped, and storage-roi while excluding short ranges and heatmap") {
            overviewKey(period = "365d").isStaleWhileRevalidateEligible().shouldBeTrue()
            overviewKey(period = "all").isStaleWhileRevalidateEligible().shouldBeTrue()
            overviewKey(period = "7d").isStaleWhileRevalidateEligible().shouldBeFalse()
            overviewKey(period = "30d").isStaleWhileRevalidateEligible().shouldBeFalse()
            overviewKey(period = "90d").isStaleWhileRevalidateEligible().shouldBeFalse()
            wrappedKey().isStaleWhileRevalidateEligible().shouldBeTrue()
            libraryRoiKey(period = "30d").isStaleWhileRevalidateEligible().shouldBeTrue()
            sectionRoiKey(serverId = "srv-1").isStaleWhileRevalidateEligible().shouldBeTrue()
            heatmapKey().isStaleWhileRevalidateEligible().shouldBeFalse()
        }

        test("SWR serves pre-gzipped stale payload immediately, coalesces background refresh, and hard-expires after grace") {
            runTest {
                val now = AtomicLong(0L)
                val cache =
                    StatsResultCache(
                        ttlMs = 10_000L,
                        staleWhileRevalidateMs = 5_000L,
                        refreshScope = backgroundScope,
                        clock = now::get,
                    )
                val key = overviewKey(period = "all")
                val computes = AtomicInteger()
                val refreshStarted = CompletableDeferred<Unit>()
                val allowRefreshFinish = CompletableDeferred<Unit>()

                val initial =
                    cache
                        .getOrComputeEncoded(key.copy(generation = cache.currentGeneration()), nowMs = now.get()) {
                            computes.incrementAndGet()
                            Either.Right(overview(totalPlays = 10L, titles = (1..40).map { "Movie $it" }))
                        }.shouldBeRight()
                        .shouldBeInstanceOf<StatsHttpResponse.PreEncoded<OverviewStats>>()
                initial.payload.isCompressed.shouldBeTrue()
                computes.get() shouldBe 1

                // Soft playback invalidation marks coarse entry stale rather than evicting it
                now.set(2_000L)
                cache.invalidatePlayback(serverId = "srv-1", userId = "u-alice", nowMs = now.get())

                // Multiple concurrent callers during stale window all receive stale pre-gzipped bytes immediately
                // and coalesce onto a SINGLE background refresh
                val stale1 =
                    cache
                        .getOrComputeEncoded(key.copy(generation = cache.currentGeneration()), nowMs = now.get()) {
                            computes.incrementAndGet()
                            refreshStarted.complete(Unit)
                            allowRefreshFinish.await()
                            Either.Right(overview(totalPlays = 11L, titles = (1..40).map { "Movie $it" }))
                        }.shouldBeRight()
                        .shouldBeInstanceOf<StatsHttpResponse.PreEncoded<OverviewStats>>()
                val stale2 =
                    cache
                        .getOrComputeEncoded(key.copy(generation = cache.currentGeneration()), nowMs = now.get()) {
                            computes.incrementAndGet()
                            Either.Right(overview(totalPlays = 999L))
                        }.shouldBeRight()
                        .shouldBeInstanceOf<StatsHttpResponse.PreEncoded<OverviewStats>>()

                stale1.payload shouldBeSameInstanceAs initial.payload
                stale2.payload shouldBeSameInstanceAs initial.payload

                testScheduler.runCurrent()
                withTimeout(5_000L) { refreshStarted.await() }
                computes.get() shouldBe 2

                allowRefreshFinish.complete(Unit)
                testScheduler.runCurrent()

                // Next read serves the freshly refreshed payload
                cache.getOrCompute(key.copy(generation = cache.currentGeneration()), nowMs = 2_500L) {
                    error("should hit freshly refreshed entry")
                }.shouldBeRight().totalPlays shouldBe 11L

                // TTL expiry at 2_500 + 10_000 = 12_500 enters SWR grace until 17_500
                now.set(13_000L)
                val ttlStale =
                    cache.getOrCompute(key.copy(generation = cache.currentGeneration()), nowMs = now.get()) {
                        computes.incrementAndGet()
                        Either.Right(overview(totalPlays = 12L))
                    }.shouldBeRight()
                ttlStale.totalPlays shouldBe 11L
                testScheduler.runCurrent()
                computes.get() shouldBe 3
                cache.getOrCompute(key.copy(generation = cache.currentGeneration()), nowMs = 13_100L) {
                    error("should hit TTL-refreshed entry")
                }.shouldBeRight().totalPlays shouldBe 12L

                // Repeated burst mutations do NOT extend the bounded grace deadline beyond first mutation + SWR
                now.set(14_000L)
                cache.invalidatePlayback(serverId = "srv-1", userId = "u-alice", nowMs = 14_000L)
                now.set(18_500L)
                cache.invalidatePlayback(serverId = "srv-1", userId = "u-alice", nowMs = 18_500L)
                // Past 14_000 + 5_000 = 19_000: hard-expired -> synchronous foreground recompute
                now.set(19_000L)
                cache.getOrCompute(key.copy(generation = cache.currentGeneration()), nowMs = now.get()) {
                    computes.incrementAndGet()
                    Either.Right(overview(totalPlays = 20L))
                }.shouldBeRight().totalPlays shouldBe 20L
                computes.get() shouldBe 4
            }
        }

        test("hard invalidation (invalidateAll and invalidateUser) never serves stale payloads even with SWR enabled") {
            runTest {
                val now = AtomicLong(0L)
                val cache =
                    StatsResultCache(
                        ttlMs = 60_000L,
                        staleWhileRevalidateMs = 30_000L,
                        refreshScope = backgroundScope,
                        clock = now::get,
                    )
                val aliceAll = overviewKey(period = "all", scopedUserIds = setOf("u-alice"))
                val bobAll = overviewKey(period = "all", scopedUserIds = setOf("u-bob"))
                val wrapped = wrappedKey(scopedUserIds = setOf("u-alice"))

                cache.getOrCompute(aliceAll, nowMs = 0L) { Either.Right(overview(1L)) }.shouldBeRight()
                cache.getOrCompute(bobAll, nowMs = 0L) { Either.Right(overview(2L)) }.shouldBeRight()
                cache.getOrCompute(wrapped, nowMs = 0L) { Either.Right(wrappedPayload(3L)) }.shouldBeRight()

                // invalidateUser hard-evicts alice's coarse entries while keeping bob warm
                cache.invalidateUser(userId = "u-alice", serverId = "srv-1", nowMs = 1_000L)
                cache.getOrCompute(bobAll.copy(generation = cache.currentGeneration()), nowMs = 1_000L) {
                    error("bob should remain cached")
                }.shouldBeRight().totalPlays shouldBe 2L
                cache.getOrCompute(aliceAll.copy(generation = cache.currentGeneration()), nowMs = 1_000L) {
                    Either.Right(overview(10L))
                }.shouldBeRight().totalPlays shouldBe 10L
                cache.getOrCompute(wrapped.copy(generation = cache.currentGeneration()), nowMs = 1_000L) {
                    Either.Right(wrappedPayload(30L))
                }.shouldBeRight().totalPlays shouldBe 30L

                // invalidateAll hard-evicts everything immediately
                cache.invalidateAll()
                cache.entryCount() shouldBe 0
                cache.getOrCompute(bobAll.copy(generation = cache.currentGeneration()), nowMs = 1_000L) {
                    Either.Right(overview(20L))
                }.shouldBeRight().totalPlays shouldBe 20L
            }
        }

        test("SWR background refresh respects AnalyticsReadBulkhead and leaves stale entry servable when shed") {
            runTest {
                val now = AtomicLong(0L)
                val bulkhead = AnalyticsReadBulkhead(maxConcurrent = 1, acquireTimeoutMs = 0L)
                val cache =
                    StatsResultCache(
                        ttlMs = 10_000L,
                        staleWhileRevalidateMs = 5_000L,
                        readBulkhead = bulkhead,
                        refreshScope = backgroundScope,
                        clock = now::get,
                    )
                val key = overviewKey(period = "all")
                val computes = AtomicInteger()

                cache.getOrCompute(key, nowMs = 0L) {
                    computes.incrementAndGet()
                    Either.Right(overview(1L))
                }.shouldBeRight()

                now.set(1_000L)
                cache.invalidatePlayback(serverId = "srv-1", userId = "u-alice", nowMs = 1_000L)

                // Occupy the single bulkhead permit so background SWR refresh is shed
                val holderReady = CompletableDeferred<Unit>()
                val releaseHolder = CompletableDeferred<Unit>()
                val holder =
                    async {
                        bulkhead.withPermit("other") {
                            holderReady.complete(Unit)
                            releaseHolder.await()
                            Either.Right(Unit)
                        }
                    }
                testScheduler.runCurrent()
                holderReady.await()

                val served =
                    cache.getOrCompute(key.copy(generation = cache.currentGeneration()), nowMs = 1_000L) {
                        computes.incrementAndGet()
                        Either.Right(overview(2L))
                    }.shouldBeRight()
                served.totalPlays shouldBe 1L
                testScheduler.runCurrent()
                // Background refresh was shed by bulkhead -> compute was not entered
                computes.get() shouldBe 1

                releaseHolder.complete(Unit)
                holder.await().shouldBeRight()

                // Next stale hit triggers background refresh now that a permit is free
                cache.getOrCompute(key.copy(generation = cache.currentGeneration()), nowMs = 1_500L) {
                    computes.incrementAndGet()
                    Either.Right(overview(2L))
                }.shouldBeRight().totalPlays shouldBe 1L
                testScheduler.runCurrent()
                computes.get() shouldBe 2
                cache.getOrCompute(key.copy(generation = cache.currentGeneration()), nowMs = 2_000L) {
                    error("should serve refreshed entry")
                }.shouldBeRight().totalPlays shouldBe 2L
            }
        }

        test("SWR background refreshes are cancelled on close() and on invalidateAll(), and followers bypass cache") {
            val now = AtomicLong(0L)
            val isLeader = AtomicBoolean(true)
            val cache =
                StatsResultCache(
                    ttlMs = 10_000L,
                    staleWhileRevalidateMs = 30_000L,
                    isCacheActive = isLeader::get,
                    clock = now::get,
                )
            val key = overviewKey(period = "all")

            try {
                cache.getOrCompute(key, nowMs = 0L) { Either.Right(overview(1L)) }.shouldBeRight()
                now.set(1_000L)
                cache.invalidatePlayback(serverId = "srv-1", userId = "u-alice", nowMs = 1_000L)

                val refreshStarted = CompletableDeferred<Unit>()
                val refreshCancelled = CompletableDeferred<Unit>()
                cache.getOrCompute(key.copy(generation = cache.currentGeneration()), nowMs = 1_000L) {
                    refreshStarted.complete(Unit)
                    try {
                        delay(60_000L)
                        Either.Right(overview(2L))
                    } catch (ce: CancellationException) {
                        refreshCancelled.complete(Unit)
                        throw ce
                    }
                }.shouldBeRight().totalPlays shouldBe 1L

                withTimeout(5_000L) { refreshStarted.await() }
                cache.activeBackgroundRefreshCount() shouldBe 1

                // Leadership loss + invalidateAll cancels in-flight background refresh and clears cache
                isLeader.set(false)
                cache.invalidateAll()
                withTimeout(5_000L) { refreshCancelled.await() }
                cache.entryCount() shouldBe 0

                // Follower bypasses cache completely
                val followerComputes = AtomicInteger()
                cache.getOrCompute(key.copy(generation = cache.currentGeneration()), nowMs = 2_000L) {
                    Either.Right(overview(followerComputes.incrementAndGet().toLong()))
                }.shouldBeRight().totalPlays shouldBe 1L
                cache.getOrCompute(key.copy(generation = cache.currentGeneration()), nowMs = 2_000L) {
                    Either.Right(overview(followerComputes.incrementAndGet().toLong()))
                }.shouldBeRight().totalPlays shouldBe 2L
                cache.entryCount() shouldBe 0

                // Re-promote to leader and verify close() cancels an active background refresh & shuts down managed scope
                isLeader.set(true)
                cache.getOrCompute(key.copy(generation = cache.currentGeneration()), nowMs = 3_000L) {
                    Either.Right(overview(5L))
                }.shouldBeRight()
                now.set(4_000L)
                cache.invalidatePlayback(serverId = "srv-1", userId = "u-alice", nowMs = 4_000L)

                val secondStarted = CompletableDeferred<Unit>()
                val secondCancelled = CompletableDeferred<Unit>()
                cache.getOrCompute(key.copy(generation = cache.currentGeneration()), nowMs = 4_000L) {
                    secondStarted.complete(Unit)
                    try {
                        delay(60_000L)
                        Either.Right(overview(6L))
                    } catch (ce: CancellationException) {
                        secondCancelled.complete(Unit)
                        throw ce
                    }
                }.shouldBeRight().totalPlays shouldBe 5L

                withTimeout(5_000L) { secondStarted.await() }
                cache.close()
                withTimeout(5_000L) { secondCancelled.await() }
                cache.managedRefreshScope?.isActive shouldBe false
            } finally {
                cache.close()
            }
        }

        test("SWR concurrent soft mutation mid-refresh advances payload while keeping entry stale for final refresh") {
            runTest {
                val now = AtomicLong(0L)
                val cache =
                    StatsResultCache(
                        ttlMs = 60_000L,
                        staleWhileRevalidateMs = 10_000L,
                        refreshScope = backgroundScope,
                        clock = now::get,
                    )
                val key = overviewKey(period = "all")

                cache.getOrCompute(key, nowMs = 0L) { Either.Right(overview(1L)) }.shouldBeRight()
                now.set(1_000L)
                cache.invalidatePlayback(serverId = "srv-1", userId = "u-alice", nowMs = 1_000L)

                val refresh1Started = CompletableDeferred<Unit>()
                val allowRefresh1 = CompletableDeferred<Unit>()
                cache.getOrCompute(key.copy(generation = cache.currentGeneration()), nowMs = 1_000L) {
                    refresh1Started.complete(Unit)
                    allowRefresh1.await()
                    Either.Right(overview(2L))
                }.shouldBeRight().totalPlays shouldBe 1L

                testScheduler.runCurrent()
                refresh1Started.await()

                // Another play lands while refresh #1 is in flight
                now.set(1_500L)
                cache.invalidatePlayback(serverId = "srv-1", userId = "u-alice", nowMs = 1_500L)
                allowRefresh1.complete(Unit)
                testScheduler.runCurrent()

                // Entry moved forward to 2L, and remains stale so the next read triggers refresh #2
                val computes = AtomicInteger()
                cache.getOrCompute(key.copy(generation = cache.currentGeneration()), nowMs = 2_000L) {
                    computes.incrementAndGet()
                    Either.Right(overview(3L))
                }.shouldBeRight().totalPlays shouldBe 2L
                testScheduler.runCurrent()
                computes.get() shouldBe 1

                // Clean refresh #2 settles -> entry is now fresh at 3L
                cache.getOrCompute(key.copy(generation = cache.currentGeneration()), nowMs = 2_500L) {
                    error("should be fresh at 3L")
                }.shouldBeRight().totalPlays shouldBe 3L
            }
        }

        test("invalidateLibraries handles empty and multi-server batches and hard-evicts StorageRoi even with SWR enabled") {
            runTest {
                val now = AtomicLong(0L)
                val cache =
                    StatsResultCache(
                        ttlMs = 10_000L,
                        staleWhileRevalidateMs = 30_000L,
                        refreshScope = backgroundScope,
                        clock = now::get,
                    )
                val genBefore = cache.currentGeneration()
                cache.invalidateLibraries(emptySet())
                cache.currentGeneration() shouldBe genBefore

                val srv1 = libraryRoiKey(serverId = "srv-1")
                val srv2 = libraryRoiKey(serverId = "srv-2")
                val srv3 = libraryRoiKey(serverId = "srv-3")
                cache.getOrCompute(srv1, nowMs = 0L) { Either.Right(libraryRoi(1L)) }.shouldBeRight()
                cache.getOrCompute(srv2, nowMs = 0L) { Either.Right(libraryRoi(2L)) }.shouldBeRight()
                cache.getOrCompute(srv3, nowMs = 0L) { Either.Right(libraryRoi(3L)) }.shouldBeRight()

                // Library sync hard-evicts affected StorageRoi immediately even when SWR is enabled
                cache.invalidateLibraries(setOf("srv-1", "srv-2"), nowMs = 1_000L)
                cache.currentGeneration() shouldBe genBefore + 1L
                cache.entryCount() shouldBe 1
                cache.getOrCompute(srv1.copy(generation = cache.currentGeneration()), nowMs = 1_000L) {
                    Either.Right(libraryRoi(10L))
                }.shouldBeRight().playCount shouldBe 10L
                cache.getOrCompute(srv3.copy(generation = cache.currentGeneration()), nowMs = 1_000L) {
                    error("srv-3 should stay cached")
                }.shouldBeRight().playCount shouldBe 3L

                // StorageRoi still serves stale-while-revalidate on TTL expiry
                now.set(12_000L)
                val computes = AtomicInteger()
                cache.getOrCompute(srv3.copy(generation = cache.currentGeneration()), nowMs = 12_000L) {
                    computes.incrementAndGet()
                    Either.Right(libraryRoi(30L))
                }.shouldBeRight().playCount shouldBe 3L
                testScheduler.runCurrent()
                computes.get() shouldBe 1
                cache.getOrCompute(srv3.copy(generation = cache.currentGeneration()), nowMs = 12_500L) {
                    error("should serve TTL-refreshed StorageRoi")
                }.shouldBeRight().playCount shouldBe 30L
            }

            val externalScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val cache = StatsResultCache(staleWhileRevalidateMs = 0L, refreshScope = externalScope)
                cache.close()
                // External scope is NOT cancelled by cache.close()
                externalScope.isActive.shouldBeTrue()
            } finally {
                externalScope.cancel()
            }
        }

        test("notifies StatsCacheListener on stale hits, capacity/expiry evictions, and scoped invalidations") {
            runTest {
                val staleHits = mutableListOf<String>()
                val evictions = mutableListOf<StatsCacheEvictionReason>()
                val invalidations = mutableListOf<StatsCacheInvalidationScope>()
                val now = AtomicLong(0L)
                val cache =
                    StatsResultCache(
                        maxEntries = 2,
                        ttlMs = 1_000L,
                        staleWhileRevalidateMs = 5_000L,
                        refreshScope = backgroundScope,
                        clock = now::get,
                    )
                cache.listener =
                    object : StatsCacheListener {
                        override fun onLookup(
                            endpoint: StatsCacheEndpoint<*>,
                            hit: Boolean,
                        ) = Unit

                        override fun onStaleHit(endpoint: StatsCacheEndpoint<*>) {
                            staleHits += endpoint.label
                        }

                        override fun onEviction(reason: StatsCacheEvictionReason) {
                            evictions += reason
                        }

                        override fun onInvalidation(scope: StatsCacheInvalidationScope) {
                            invalidations += scope
                        }
                    }

                // Trigger capacity eviction (maxEntries = 2)
                cache.getOrCompute(overviewKey(serverId = "s1", period = "30d"), nowMs = 0L) { Either.Right(overview(1L)) }.shouldBeRight()
                cache.getOrCompute(overviewKey(serverId = "s2", period = "30d"), nowMs = 0L) { Either.Right(overview(2L)) }.shouldBeRight()
                cache.getOrCompute(overviewKey(serverId = "s3", period = "all"), nowMs = 0L) { Either.Right(overview(3L)) }.shouldBeRight()

                // Trigger expired eviction on short-range s2 (non-SWR)
                now.set(2_000L)
                cache.getOrCompute(overviewKey(serverId = "s2", period = "30d"), nowMs = 2_000L) {
                    Either.Right(overview(4L))
                }.shouldBeRight()

                // Trigger SWR stale hit on coarse s3 (all)
                cache.getOrCompute(overviewKey(serverId = "s3", period = "all"), nowMs = 2_000L) {
                    Either.Right(overview(5L))
                }.shouldBeRight()
                testScheduler.runCurrent()

                // Trigger all 4 invalidation scopes
                cache.invalidatePlayback("s3", "u-1", nowMs = 2_000L)
                cache.invalidateLibrary("s3", nowMs = 2_000L)
                cache.invalidateUser("u-1", "s3", nowMs = 2_000L)
                cache.invalidateAll()

                staleHits shouldContainExactly listOf("overview")
                evictions shouldContainExactly listOf(StatsCacheEvictionReason.CAPACITY, StatsCacheEvictionReason.EXPIRED)
                invalidations shouldContainExactly
                    listOf(
                        StatsCacheInvalidationScope.PLAYBACK,
                        StatsCacheInvalidationScope.LIBRARY,
                        StatsCacheInvalidationScope.USER,
                        StatsCacheInvalidationScope.ALL,
                    )
            }
        }
    })
