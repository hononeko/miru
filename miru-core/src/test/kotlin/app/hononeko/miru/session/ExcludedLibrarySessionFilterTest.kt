package app.hononeko.miru.session

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.MediaDetailsCapability
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.persistence.repository.LibraryRepository
import arrow.core.right
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private fun snapshotFor(
    ratingKey: String,
    librarySectionId: String? = null,
): ActiveStreamSnapshot =
    ActiveStreamSnapshot(
        sessionId = "sess-$ratingKey",
        sessionKey = "key-$ratingKey",
        state = PlaybackState.PLAYING,
        viewOffsetMs = 1_000L,
        media =
            StreamMedia(
                ratingKey = ratingKey,
                mediaType = MediaType.MOVIE,
                title = "Title $ratingKey",
                librarySectionId = librarySectionId,
                durationMs = 120_000L,
            ),
        user = StreamUser(externalId = "u-1", username = "alice"),
        player = StreamPlayer(machineIdentifier = "p-1", product = "Web", location = StreamLocation.LAN, isLocal = true),
        technical = StreamTechnicalInfo(decision = StreamDecision.DIRECT_PLAY),
    )

private class FilterRecordingSink : ActiveSessionsSink {
    var lastSnapshots: List<ActiveStreamSnapshot> = emptyList()

    override suspend fun onSnapshots(
        snapshots: List<ActiveStreamSnapshot>,
        trigger: ReconcileTrigger,
        stopped: Set<StoppedPlayback>,
    ) {
        lastSnapshots = snapshots
    }

    override suspend fun tryApplyPlayingEvent(event: MediaServerEvent.PlayingEvent): Boolean = false
}

private fun stubLibraryRepo(
    lookup: (serverId: String, ratingKey: String) -> String?,
    callCount: AtomicInteger,
): LibraryRepository =
    Proxy.newProxyInstance(
        LibraryRepository::class.java.classLoader,
        arrayOf(LibraryRepository::class.java),
    ) { _, method, args ->
        when (method.name) {
            "findSectionKeyForRatingKey" -> {
                callCount.incrementAndGet()
                lookup(args[0] as String, args[1] as String).right()
            }

            "toString" -> "StubLibraryRepository"
            else -> error("Unexpected LibraryRepository call in test: ${method.name}")
        }
    } as LibraryRepository

private fun stubSectionAdapter(
    lookup: (ratingKey: String) -> String?,
    callCount: AtomicInteger,
): MediaServerAdapter =
    Proxy.newProxyInstance(
        MediaServerAdapter::class.java.classLoader,
        arrayOf(MediaServerAdapter::class.java, MediaDetailsCapability::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            "getServerType" -> "jellyfin"
            "getMediaDetails" -> proxy
            "fetchMediaSectionKey" -> {
                callCount.incrementAndGet()
                lookup(args[0] as String).right()
            }

            "toString" -> "StubMediaServerAdapter"
            else -> error("Unexpected MediaServerAdapter call in test: ${method.name}")
        }
    } as MediaServerAdapter

class ExcludedLibrarySessionFilterTest :
    FunSpec({
        test("fast path skips DB and adapter lookups completely when no sections are excluded") {
            val sink = FilterRecordingSink()
            val dbCalls = AtomicInteger(0)
            val adapterCalls = AtomicInteger(0)
            val filter =
                ExcludedLibrarySessionFilter(
                    delegate = sink,
                    serverIdProvider = { "srv-1".right() },
                    excludedSectionsProvider = { emptySet() },
                    adapter = stubSectionAdapter({ "sec-1" }, adapterCalls),
                    libraryRepository = stubLibraryRepo({ _, _ -> "sec-1" }, dbCalls),
                )

            val snaps = listOf(snapshotFor("m-1", null), snapshotFor("m-2", "1"))
            filter.onSnapshots(snaps, ReconcileTrigger.NOTIFICATION, emptySet())
            sink.lastSnapshots.map { it.media.ratingKey } shouldContainExactly listOf("m-1", "m-2")
            dbCalls.get() shouldBe 0
            adapterCalls.get() shouldBe 0
        }

        test("filters Plex streams using direct librarySectionId without hitting DB or adapter") {
            val sink = FilterRecordingSink()
            val dbCalls = AtomicInteger(0)
            val adapterCalls = AtomicInteger(0)
            val filter =
                ExcludedLibrarySessionFilter(
                    delegate = sink,
                    serverIdProvider = { "srv-1".right() },
                    excludedSectionsProvider = { setOf("2") },
                    adapter = stubSectionAdapter({ null }, adapterCalls),
                    libraryRepository = stubLibraryRepo({ _, _ -> null }, dbCalls),
                )

            filter.onSnapshots(
                listOf(
                    snapshotFor("m-keep", librarySectionId = "1"),
                    snapshotFor("m-excl", librarySectionId = "2"),
                ),
                ReconcileTrigger.NOTIFICATION,
                emptySet(),
            )
            sink.lastSnapshots.map { it.media.ratingKey } shouldContainExactly listOf("m-keep")
            dbCalls.get() shouldBe 0
            adapterCalls.get() shouldBe 0
        }

        test("resolves Jellyfin/Silo streams via DB cache and adapter fallback with LRU caching, enrichment, and TTL expiry") {
            val clockMs = AtomicLong(10_000L)
            val sink = FilterRecordingSink()
            val dbCalls = AtomicInteger(0)
            val adapterCalls = AtomicInteger(0)
            var transientSection: String? = null
            val filter =
                ExcludedLibrarySessionFilter(
                    delegate = sink,
                    serverIdProvider = { "srv-jf".right() },
                    excludedSectionsProvider = { setOf("sec-home") },
                    adapter =
                        stubSectionAdapter(
                            lookup = { rk ->
                                when (rk) {
                                    "jf-adapter" -> "sec-home"
                                    "jf-transient" -> transientSection
                                    else -> "sec-movies"
                                }
                            },
                            callCount = adapterCalls,
                        ),
                    libraryRepository =
                        stubLibraryRepo(
                            lookup = { _, rk -> if (rk == "jf-db") "sec-home" else null },
                            callCount = dbCalls,
                        ),
                    clock = { clockMs.get() },
                    cacheTtlMs = 60_000L,
                )

            val batch =
                listOf(
                    snapshotFor("jf-db", null),
                    snapshotFor("jf-adapter", null),
                    snapshotFor("jf-movies", null),
                    snapshotFor("jf-transient", null),
                )

            // First poll: jf-db resolved in DB (no adapter call), jf-adapter & jf-movies & jf-transient hit adapter.
            // Surviving snapshot jf-movies also gets enriched with resolved librarySectionId = "sec-movies".
            filter.onSnapshots(batch, ReconcileTrigger.NOTIFICATION, emptySet())
            sink.lastSnapshots.map { it.media.ratingKey to it.media.librarySectionId } shouldContainExactly
                listOf("jf-movies" to "sec-movies", "jf-transient" to null)
            dbCalls.get() shouldBe 4
            adapterCalls.get() shouldBe 3

            // Second poll 5 seconds later: served from LRU cache (0 new DB/adapter calls).
            clockMs.addAndGet(5_000L)
            filter.onSnapshots(batch, ReconcileTrigger.NOTIFICATION, emptySet())
            sink.lastSnapshots.map { it.media.ratingKey } shouldContainExactly listOf("jf-movies", "jf-transient")
            dbCalls.get() shouldBe 4
            adapterCalls.get() shouldBe 3

            // After TTL expiry, entries refresh and jf-transient now resolves to excluded "sec-home".
            transientSection = "sec-home"
            clockMs.addAndGet(61_000L)
            filter.onSnapshots(batch, ReconcileTrigger.NOTIFICATION, emptySet())
            sink.lastSnapshots.map { it.media.ratingKey } shouldContainExactly listOf("jf-movies")
            dbCalls.get() shouldBe 8
            adapterCalls.get() shouldBe 6

            // clearCache() evicts cached entries cleanly.
            filter.clearCache()
            filter.resolveSectionKeyForRatingKey("srv-jf", "jf-db") shouldBe "sec-home"
            dbCalls.get() shouldBe 9
        }
    })
