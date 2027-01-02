@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.hononeko.miru.library.collector

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.LibraryCatalogCapability
import app.hononeko.miru.adapter.LibraryCursorPage
import app.hononeko.miru.adapter.LibraryItemInfo
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionCounts
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.RealtimeEventSource
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.CachedSectionStatsRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import app.hononeko.miru.library.LibrarySyncMode

private class ConcurrencyCatalogAdapter(
    private val eventsFlow: Flow<MediaServerEvent> = MutableSharedFlow(extraBufferCapacity = 16),
    private val sectionsProvider: () -> List<LibrarySectionInfo> = {
        listOf(LibrarySectionInfo(sectionKey = "1", title = "Movies", type = LibrarySectionType.MOVIE))
    },
    private val onFetchCount: suspend (String, LibraryItemType?) -> Either<MiruError, Int> = { _, _ -> 1.right() },
    private val onFetchItems: suspend (String, Int, Int, LibraryItemType?) -> Either<MiruError, LibraryItemsPage> =
        { _, start, _, _ -> LibraryItemsPage(0, start, emptyList()).right() },
    private val onFetchRecent: suspend (String, Int, Int, LibraryItemType?) -> Either<MiruError, LibraryItemsPage> =
        { _, start, _, _ -> LibraryItemsPage(0, start, emptyList()).right() },
) : MediaServerAdapter,
    LibraryCatalogCapability {
    override val serverType: String = "plex"
    override val capabilities: MediaServerCapabilities =
        MediaServerCapabilities(
            supportsLibraries = true,
            supportsLibraryAccess = false,
            supportsUserRoster = false,
            supportsTermination = false,
            supportsRealtime = true,
        )
    override val realtimeEvents: RealtimeEventSource = RealtimeEventSource { eventsFlow }

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        ServerIdentity("mid-lib", "Plex", "1.42").right()

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
        emptyList<ActiveStreamSnapshot>().right()

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = MiruError.NotFound("Artwork", path).left()

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = null

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> =
        sectionsProvider().right()

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> = onFetchCount(sectionKey, itemType)

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> = onFetchItems(sectionKey, start, size, itemType)

    override suspend fun fetchRecentLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> = onFetchRecent(sectionKey, start, size, itemType)
}

private fun testMovie(
    ratingKey: String,
    sectionKey: String = "1",
    title: String = "Movie $ratingKey",
): LibraryItemInfo =
    LibraryItemInfo(
        ratingKey = ratingKey,
        sectionKey = sectionKey,
        mediaType = MediaType.MOVIE,
        title = title,
        year = 2025,
        fileSizeBytes = 1_000L,
        durationMs = 60_000L,
        videoResolution = "1080p",
        videoCodec = "h264",
        audioCodec = "aac",
        addedAtEpochSeconds = 1_700_000_000L,
    )

private fun testEpisode(
    ratingKey: String,
    showTitle: String,
    seasonTitle: String?,
    title: String,
): LibraryItemInfo =
    LibraryItemInfo(
        ratingKey = ratingKey,
        sectionKey = "2",
        mediaType = MediaType.EPISODE,
        title = title,
        parentTitle = seasonTitle,
        grandparentTitle = showTitle,
        grandparentRatingKey = "show-1",
        year = 2025,
        fileSizeBytes = 500L,
        durationMs = 30_000L,
        videoResolution = "1080p",
        videoCodec = "hevc",
        audioCodec = "eac3",
        addedAtEpochSeconds = 1_700_000_000L,
    )

private fun stubLibraryRepository(
    existingKeys: MutableSet<String> = linkedSetOf(),
    seededSection: LibrarySectionRecord? = null,
    seededSnapshot: LibrarySnapshotRecord? = null,
): LibraryRepository =
    mockk(relaxed = true) {
        coEvery { findSectionsByServerIncludingExcluded(any()) } answers {
            listOfNotNull(seededSection).right()
        }
        coEvery { findSection(any(), any()) } answers { seededSection.right() }
        coEvery { findSnapshots(any(), any(), any(), isNull(), isNull()) } answers {
            listOfNotNull(seededSnapshot).right()
        }
        coEvery { findRecentlyAdded(any(), any(), any()) } answers {
            if (existingKeys.isEmpty()) {
                emptyList<MediaItemCacheRecord>().right()
            } else {
                listOf(
                    MediaItemCacheRecord(
                        serverId = "srv-1",
                        ratingKey = existingKeys.first(),
                        sectionKey = "1",
                        mediaType = "movie",
                        title = "Seeded",
                        addedAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).right()
            }
        }
        coEvery { findExistingRatingKeys(any(), any(), any()) } answers {
            val requested = thirdArg<Set<String>>()
            requested.intersect(existingKeys).right()
        }
        coEvery { upsertMediaItems(any()) } answers {
            val items = firstArg<List<MediaItemCacheRecord>>()
            items.forEach { rec -> existingKeys += rec.ratingKey }
            items.size.right()
        }
        coEvery { upsertSection(any()) } returns Unit.right()
        coEvery { deleteItemsUpdatedBefore(any(), any(), any()) } returns 0.right()
        coEvery { insertSnapshot(any()) } returns Unit.right()
        coEvery { summarizeCachedSectionMedia(any(), any()) } returns (1_000L to 60_000L).right()
        coEvery { findSectionKeysNeedingMetadataEnrichment(any()) } returns setOf("1").right()
        coEvery { lacksGrandparentKeys(any()) } returns false.right()
        coEvery { lacksEpisodeIndices(any()) } returns false.right()
        coEvery { findUnsnapshottedNonEmptySectionKeys(any()) } returns emptySet<String>().right()
    }

class LibraryStatsCollectorConcurrencyAndBoundsTest :
    FunSpec({
        test("concurrent manual triggers fail-fast with Conflict and timeline incremental coalesces while deep sync is active") {
            val deepEntered = CompletableDeferred<Unit>()
            val releaseDeep = CompletableDeferred<Unit>()
            val deepCalls = AtomicInteger(0)
            val webhookEvents = CopyOnWriteArrayList<WebhookEvent>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

            val adapter =
                ConcurrencyCatalogAdapter(
                    onFetchItems = { _, start, _, _ ->
                        if (deepCalls.incrementAndGet() == 1) {
                            deepEntered.complete(Unit)
                            releaseDeep.await()
                        }
                        LibraryItemsPage(totalSize = 1, offset = start, items = listOf(testMovie("m-1"))).right()
                    },
                )
            val collector =
                LibraryStatsCollector(
                    adapter = adapter,
                    serverIdProvider = { "srv-1".right() },
                    libraryRepository = stubLibraryRepository(),
                    scope = scope,
                    clock = { 10_000L },
                    webhookEmitter = WebhookEmitter { webhookEvents.add(it) },
                    enablePeriodicLoop = false,
                )

            try {
                val activeDeep = async { collector.syncDeep() }
                withTimeout(2.seconds) { deepEntered.await() }

                // Concurrent manual deep & fast syncs fail-fast with Conflict instead of queuing behind the deep sync.
                withTimeout(1.seconds) {
                    collector.triggerSync(deep = true, sectionKey = null).shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
                    collector.triggerSync(deep = false, sectionKey = null).shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
                    collector.syncFastCounts(sectionKeyFilter = "1").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
                    collector.enrichMetadataIfNeeded().shouldBeRight() shouldBe null
                }

                // Concurrent timeline incremental sync coalesces without blocking or returning an error.
                val coalescedTimeline =
                    withTimeout(1.seconds) {
                        collector.syncTimelineIncremental(sectionKeyFilter = "1").shouldBeRight()
                    }
                coalescedTimeline.mode shouldBe LibrarySyncMode.FAST
                coalescedTimeline.syncedSections shouldBe 0

                // Conflict / coalescing rejections must not emit spurious library.sync_failed webhooks.
                webhookEvents.filterIsInstance<WebhookEvent.LibrarySyncFailed>().shouldBeEmpty()

                releaseDeep.complete(Unit)
                withTimeout(2.seconds) { activeDeep.await().shouldBeRight().syncedSections shouldBe 1 }
                deepCalls.get() shouldBe 1

                // Once deep sync completes, subsequent manual triggers succeed normally.
                collector.triggerSync(deep = false, sectionKey = null).shouldBeRight().syncedSections shouldBe 1
            } finally {
                scope.cancel()
            }
        }

        test("actor defers timeline sync during active deep scan and runs coalesced catch-up immediately after deep scan finishes") {
            val eventStream = MutableSharedFlow<MediaServerEvent>(extraBufferCapacity = 32)
            val deepEntered = CompletableDeferred<Unit>()
            val releaseDeep = CompletableDeferred<Unit>()
            val recentSyncDone = CompletableDeferred<Unit>()
            val recentCalls = AtomicInteger(0)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

            val seededSection =
                LibrarySectionRecord(
                    serverId = "srv-1",
                    sectionKey = "1",
                    title = "Movies",
                    sectionType = "movie",
                    itemCount = 1,
                    leafCount = 1,
                    totalSizeBytes = 1_000L,
                    totalDurationMs = 60_000L,
                    lastSyncedAtMs = 5_000L,
                    updatedAtMs = 5_000L,
                )
            val seededSnapshot =
                LibrarySnapshotRecord(
                    id = "snap-1",
                    serverId = "srv-1",
                    sectionKey = "1",
                    capturedAtMs = 5_000L,
                    itemCount = 1,
                    childCount = 0,
                    leafCount = 1,
                    totalSizeBytes = 1_000L,
                    totalDurationMs = 60_000L,
                    aggregatesJson = "{}",
                )
            val repo =
                stubLibraryRepository(
                    existingKeys = linkedSetOf("m-1"),
                    seededSection = seededSection,
                    seededSnapshot = seededSnapshot,
                )

            val adapter =
                ConcurrencyCatalogAdapter(
                    eventsFlow = eventStream,
                    onFetchItems = { _, start, _, _ ->
                        deepEntered.complete(Unit)
                        releaseDeep.await()
                        LibraryItemsPage(totalSize = 1, offset = start, items = listOf(testMovie("m-1"))).right()
                    },
                    onFetchRecent = { _, start, _, _ ->
                        recentCalls.incrementAndGet()
                        recentSyncDone.complete(Unit)
                        LibraryItemsPage(totalSize = 1, offset = start, items = listOf(testMovie("m-2"))).right()
                    },
                )
            val initialSynced = CompletableDeferred<Unit>()
            val clockMs = AtomicLong(10_000L)
            val collector =
                LibraryStatsCollector(
                    adapter = adapter,
                    serverIdProvider = { "srv-1".right() },
                    libraryRepository = repo,
                    scope = scope,
                    timelineDebounceWindow = 25.milliseconds,
                    timelineMaxWait = 60.milliseconds,
                    clock = { clockMs.get() },
                    enablePeriodicLoop = false,
                    onLibrarySynced = { initialSynced.complete(Unit) },
                )

            collector.start()
            try {
                // Deterministically wait for both the timeline subscription and initial fast sync to be ready.
                withTimeout(3.seconds) {
                    while (eventStream.subscriptionCount.value == 0) {
                        delay(10.milliseconds)
                    }
                    initialSynced.await()
                }

                // Start a manual deep sync and hold it mid-scan.
                val deepJob = async { collector.syncDeep() }
                withTimeout(3.seconds) { deepEntered.await() }

                // Emit multiple timeline events while deep sync is active; debounce fires during the deep scan.
                eventStream.emit(MediaServerEvent.TimelineEvent(itemId = "m-2", sectionId = "1", metadataState = "created"))
                eventStream.emit(MediaServerEvent.TimelineEvent(itemId = "m-3", sectionId = "1", metadataState = "created"))
                delay(120.milliseconds)
                recentCalls.get() shouldBe 0

                // Releasing the deep scan must automatically wake the actor and run the coalesced incremental catch-up.
                releaseDeep.complete(Unit)
                withTimeout(3.seconds) { deepJob.await().shouldBeRight() }
                withTimeout(3.seconds) { recentSyncDone.await() }
                recentCalls.get() shouldBe 1
            } finally {
                collector.stop()
                scope.cancel()
            }
        }

        test("short fast sync does not cause concurrent syncDeep to fail-fast") {
            val fastEntered = CompletableDeferred<Unit>()
            val releaseFast = CompletableDeferred<Unit>()
            val countCalls = AtomicInteger(0)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

            val adapter =
                ConcurrencyCatalogAdapter(
                    onFetchCount = { _, _ ->
                        if (countCalls.incrementAndGet() == 1) {
                            fastEntered.complete(Unit)
                            releaseFast.await()
                        }
                        1.right()
                    },
                    onFetchItems = { _, start, _, _ ->
                        LibraryItemsPage(totalSize = 1, offset = start, items = listOf(testMovie("m-1"))).right()
                    },
                )
            val collector =
                LibraryStatsCollector(
                    adapter = adapter,
                    serverIdProvider = { "srv-1".right() },
                    libraryRepository = stubLibraryRepository(),
                    scope = scope,
                    clock = { 10_000L },
                    enablePeriodicLoop = false,
                )

            try {
                val fastJob = async { collector.syncFastCounts() }
                withTimeout(2.seconds) { fastEntered.await() }
                val deepJob = async { collector.syncDeep() }
                delay(30.milliseconds)
                releaseFast.complete(Unit)

                withTimeout(2.seconds) { fastJob.await().shouldBeRight().mode shouldBe LibrarySyncMode.FAST }
                withTimeout(2.seconds) { deepJob.await().shouldBeRight().mode shouldBe LibrarySyncMode.DEEP }
            } finally {
                scope.cancel()
            }
        }

        test("BoundedNewlyAddedAggregator groups incrementally, tracks uniform parent, caps titles and distinct groups") {
            val section = LibrarySectionInfo("2", "TV Shows", LibrarySectionType.SHOW)
            val aggregator = BoundedNewlyAddedAggregator(maxGroups = 3)

            // Group 1: 30 episodes of Severance Season 2 -> 1 group, addedCount=30, itemTitles capped at 25, uniform parent
            for (i in 1..30) {
                aggregator.record(testEpisode("ep-$i", showTitle = "Severance", seasonTitle = "Season 2", title = "Episode $i"))
            }
            // Group 2: 2 episodes across 2 seasons -> parentTitle becomes null
            aggregator.record(testEpisode("ep-a", showTitle = "Andor", seasonTitle = "Season 1", title = "Kassa"))
            aggregator.record(testEpisode("ep-b", showTitle = "Andor", seasonTitle = "Season 2", title = "One Year Later"))
            // Group 3: 1 episode with blank title -> falls back to firstTitle
            aggregator.record(testEpisode("ep-c", showTitle = "Silo", seasonTitle = null, title = "   "))
            // Overflow groups beyond maxGroups=3 -> omitted without growing map, while existing groups still update
            aggregator.record(testMovie("m-overflow-1"))
            aggregator.record(testMovie("m-overflow-2"))
            aggregator.record(testEpisode("ep-31", showTitle = "Severance", seasonTitle = "Season 2", title = "Episode 31"))

            aggregator.groupCount shouldBe 3
            aggregator.omittedItemCount shouldBe 2
            aggregator.totalRecordedItems shouldBe 36

            val events = aggregator.buildEvents(serverId = "srv-1", section = section, timestampMs = 99_000L)
            events shouldHaveSize 3

            val severance = events[0]
            severance.grandparentTitle shouldBe "Severance"
            severance.parentTitle shouldBe "Season 2"
            severance.addedCount shouldBe 31
            severance.itemTitles shouldHaveSize 25

            val andor = events[1]
            andor.grandparentTitle shouldBe "Andor"
            andor.parentTitle shouldBe null
            andor.addedCount shouldBe 2

            val silo = events[2]
            silo.grandparentTitle shouldBe "Silo"
            silo.itemTitles shouldHaveSize 1

            // Helper buildLibraryItemAddedEvents also respects maxGroups bound
            val helperEvents =
                buildLibraryItemAddedEvents(
                    serverId = "srv-1",
                    section = LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE),
                    newlyAdded = (1..10).map { testMovie("m-$it") },
                    timestampMs = 99_000L,
                    maxGroups = 4,
                )
            helperEvents shouldHaveSize 4
        }

        test("syncSectionDeep bounds newlyAdded webhook aggregation across multi-page deep scan while persisting all items") {
            val existingKeys = linkedSetOf("m-baseline")
            val repo = stubLibraryRepository(existingKeys = existingKeys)
            val webhookEvents = CopyOnWriteArrayList<WebhookEvent>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

            val allMovies = listOf(testMovie("m-baseline")) + (1..15).map { testMovie("m-new-$it") }
            val adapter =
                ConcurrencyCatalogAdapter(
                    onFetchCount = { _, _ -> allMovies.size.right() },
                    onFetchItems = { _, start, size, _ ->
                        LibraryItemsPage(
                            totalSize = allMovies.size,
                            offset = start,
                            items = allMovies.drop(start).take(size),
                        ).right()
                    },
                )
            val collector =
                LibraryStatsCollector(
                    adapter = adapter,
                    serverIdProvider = { "srv-1".right() },
                    libraryRepository = repo,
                    scope = scope,
                    pageSize = 4,
                    clock = { 20_000L },
                    webhookEmitter = WebhookEmitter { webhookEvents.add(it) },
                    enablePeriodicLoop = false,
                    maxNewlyAddedGroups = 5,
                )

            try {
                val summary = collector.syncDeep().shouldBeRight()
                // All 16 items across 4 pages are persisted in DB, but emitted LibraryItemAdded events stay capped at 5.
                summary.totalItemsSynced shouldBe 16
                existingKeys.size shouldBe 16
                val addedEvents = webhookEvents.filterIsInstance<WebhookEvent.LibraryItemAdded>()
                addedEvents shouldHaveSize 5
                addedEvents.map { it.ratingKey } shouldBe listOf("m-new-1", "m-new-2", "m-new-3", "m-new-4", "m-new-5")
            } finally {
                scope.cancel()
            }
        }

        test("fetchSectionParentMetadata caps entries and deduplicates repeated metadata strings") {
            val shows =
                (1..5).map { idx ->
                    LibraryItemInfo(
                        ratingKey = "show-$idx",
                        sectionKey = "2",
                        mediaType = MediaType.SHOW,
                        title = "Show $idx",
                        genres = listOf(String("Drama".toCharArray()), String("Sci-Fi".toCharArray())),
                        directors = listOf(String("Director A".toCharArray())),
                        cast = listOf(String("Actor A".toCharArray())),
                        studio = String("HBO".toCharArray()),
                        providerGuid = "tvdb://$idx",
                        externalGuids = listOf("tvdb://$idx"),
                    )
                }
            val catalog =
                ConcurrencyCatalogAdapter(
                    onFetchItems = { _, start, size, _ ->
                        LibraryItemsPage(
                            totalSize = shows.size,
                            offset = start,
                            items = shows.drop(start).take(size),
                        ).right()
                    },
                )
            val logger = org.slf4j.LoggerFactory.getLogger("test-parent-metadata")
            val parentResult =
                fetchSectionParentMetadata(
                    catalog = catalog,
                    sectionKey = "2",
                    parentItemType = LibraryItemType.SHOW,
                    pageSize = 2,
                    logger = logger,
                    maxEntries = 3,
                )
            val result = parentResult.metadataByKey

            parentResult.fetchSucceeded shouldBe true
            parentResult.distinctParentCount shouldBe 5
            result.size shouldBe 3
            result.keys.toList() shouldBe listOf("show-1", "show-2", "show-3")
            val first = result.getValue("show-1")
            val second = result.getValue("show-2")
            first.studio shouldBeSameInstanceAs second.studio
            first.genres.first() shouldBeSameInstanceAs second.genres.first()
            first.directors.first() shouldBeSameInstanceAs second.directors.first()
            first.cast.first() shouldBeSameInstanceAs second.cast.first()
        }

        test("SectionCountAccumulator and deriveIncrementalSectionCounts handle ARTIST branches accurately") {
            val acc = SectionCountAccumulator(LibrarySectionType.ARTIST)
            acc.record(
                LibraryItemInfo(
                    ratingKey = "t-1",
                    sectionKey = "3",
                    mediaType = MediaType.TRACK,
                    title = "Track 1",
                    parentTitle = "Greatest Hits",
                    grandparentTitle = "Artist One",
                    grandparentRatingKey = "artist:1",
                ),
            )
            acc.record(
                LibraryItemInfo(
                    ratingKey = "t-2",
                    sectionKey = "3",
                    mediaType = MediaType.TRACK,
                    title = "Track 2",
                    parentTitle = "greatest hits",
                    grandparentTitle = "Artist One",
                    grandparentRatingKey = "artist:1",
                ),
            )
            acc.record(
                LibraryItemInfo(
                    ratingKey = "t-3",
                    sectionKey = "3",
                    mediaType = MediaType.TRACK,
                    title = "Track 3",
                    parentTitle = "Solo Album",
                    grandparentTitle = "Unlinked Artist",
                    grandparentRatingKey = "  ",
                ),
            )
            acc.record(
                LibraryItemInfo(
                    ratingKey = "t-4",
                    sectionKey = "3",
                    mediaType = MediaType.TRACK,
                    title = "Track 4",
                    parentTitle = "  ",
                    grandparentTitle = "Artist Two",
                    grandparentRatingKey = "artist:2",
                ),
            )
            val parentMeta = ParentMetadataResult(emptyMap(), distinctParentCount = 3, fetchSucceeded = true)
            acc.buildCounts(itemsSynced = 4, parentMeta = parentMeta, sectionCountHint = 99) shouldBe
                LibrarySectionCounts(itemCount = 3, childCount = 2, leafCount = 4)
            SectionCountAccumulator(LibrarySectionType.ARTIST)
                .buildCounts(itemsSynced = 0, parentMeta = ParentMetadataResult.EMPTY, sectionCountHint = 27) shouldBe
                LibrarySectionCounts(itemCount = 0, childCount = 0, leafCount = 27)

            val existing = LibrarySectionRecord("srv-1", "3", "Music", "artist", 5, 2, 10, 0L, 0L, 1L, 1L)
            val hintedSection = LibrarySectionInfo("3", "Audiobooks", LibrarySectionType.ARTIST, count = 27)
            val plainSection = LibrarySectionInfo("3", "Music", LibrarySectionType.ARTIST, count = null)
            deriveIncrementalSectionCounts(hintedSection, existing, CachedSectionStatsRecord(0, 0, 0, 0L, 0L)) shouldBe
                LibrarySectionCounts(itemCount = 0, childCount = 0, leafCount = 27)
            deriveIncrementalSectionCounts(plainSection, existing, CachedSectionStatsRecord(3, 2, 10, 100L, 200L)) shouldBe
                LibrarySectionCounts(itemCount = 5, childCount = 2, leafCount = 10)
            deriveIncrementalSectionCounts(plainSection, existing, CachedSectionStatsRecord(7, 3, 12, 100L, 200L)) shouldBe
                LibrarySectionCounts(itemCount = 7, childCount = 3, leafCount = 12)
        }

        test("fetchSectionParentMetadata skips empty pages, aborts on repeated cursor, and bounds consecutive empty pages") {
            val logger = org.slf4j.LoggerFactory.getLogger("test-parent-metadata-cursor")
            val emptyThenRepeat =
                object : LibraryCatalogCapability by ConcurrencyCatalogAdapter() {
                    override suspend fun fetchLibraryItemsPage(
                        sectionKey: String,
                        cursor: String?,
                        size: Int,
                        itemType: LibraryItemType?,
                    ): Either<MiruError, LibraryCursorPage> =
                        when (cursor) {
                            null ->
                                LibraryCursorPage(
                                    items =
                                        listOf(
                                            LibraryItemInfo(
                                                ratingKey = "show-1",
                                                sectionKey = "2",
                                                mediaType = MediaType.SHOW,
                                                title = "Show 1",
                                                genres = listOf("Drama"),
                                            ),
                                        ),
                                    nextCursor = "empty-page",
                                ).right()
                            "empty-page" -> LibraryCursorPage(items = emptyList(), nextCursor = "repeat").right()
                            "repeat" -> LibraryCursorPage(items = emptyList(), nextCursor = "repeat").right()
                            else -> error("Unexpected cursor $cursor")
                        }
                }
            val partial =
                fetchSectionParentMetadata(emptyThenRepeat, "2", LibraryItemType.SHOW, pageSize = 1, logger = logger, provider = "silo")
            partial.fetchSucceeded shouldBe false
            partial.distinctParentCount shouldBe 1
            partial.metadataByKey.keys shouldBe setOf("show-1")

            var endlessCalls = 0
            val endlessEmpty =
                object : LibraryCatalogCapability by ConcurrencyCatalogAdapter() {
                    override suspend fun fetchLibraryItemsPage(
                        sectionKey: String,
                        cursor: String?,
                        size: Int,
                        itemType: LibraryItemType?,
                    ): Either<MiruError, LibraryCursorPage> {
                        endlessCalls++
                        return LibraryCursorPage(items = emptyList(), nextCursor = "e-$endlessCalls").right()
                    }
                }
            val bounded =
                fetchSectionParentMetadata(
                    catalog = endlessEmpty,
                    sectionKey = "2",
                    parentItemType = LibraryItemType.SHOW,
                    pageSize = 1,
                    logger = logger,
                    provider = "silo",
                    maxConsecutiveEmptyPages = 3,
                )
            bounded.fetchSucceeded shouldBe false
            endlessCalls shouldBe 3
        }

        test("EmptyParentTracker enforces maxSections LRU bound, prunes immutably, and ignores oversized key sets") {
            val tracker = EmptyParentTracker(maxSections = 2, maxKeysPerSection = 3)
            tracker.replace("srv-1", "s1", setOf("a", "b"))
            tracker.replace("srv-1", "s2", setOf("c"))
            tracker.hasSection("srv-1", "s1") shouldBe true
            tracker.prunePopulatedAndGetCount("srv-1", "s1", setOf("a")) shouldBe 1
            tracker.prunePopulatedAndGetCount("srv-1", "s1", setOf("missing")) shouldBe 1
            // Updating s1 moved it to MRU tail, so adding s3 evicts s2 (not s1)
            tracker.replace("srv-1", "s3", setOf("d"))
            tracker.hasSection("srv-1", "s2") shouldBe false
            tracker.hasSection("srv-1", "s1") shouldBe true
            tracker.hasSection("srv-1", "s3") shouldBe true
            // Oversized set removes tracked entry rather than holding unbounded keys
            tracker.replace("srv-1", "s1", setOf("1", "2", "3", "4"))
            tracker.hasSection("srv-1", "s1") shouldBe false
            tracker.prunePopulatedAndGetCount("srv-1", "s1", setOf("1")) shouldBe null
        }

        test("syncSectionDeep does not mutate EmptyParentTracker when prune or upsertSection fails") {
            val showsInitial =
                listOf(
                    LibraryItemInfo("s-1", "2", MediaType.SHOW, "Show 1"),
                    LibraryItemInfo("s-empty", "2", MediaType.SHOW, "Empty Show"),
                )
            var currentShows = showsInitial
            var failPrune = false
            var failUpsertSection = false
            val ep1 =
                testEpisode("ep-1", showTitle = "Show 1", seasonTitle = "Season 1", title = "Pilot").copy(grandparentRatingKey = "s-1")
            val epNew =
                testEpisode("ep-new", showTitle = "Show 3", seasonTitle = "Season 1", title = "Intro").copy(grandparentRatingKey = "s-3")
            var currentRecent = listOf(ep1)
            val cachedItems = linkedMapOf<String, MediaItemCacheRecord>()
            val persistedSections = linkedMapOf<Pair<String, String>, LibrarySectionRecord>()
            val persistedSnapshots = linkedMapOf<Pair<String, String>, LibrarySnapshotRecord>()
            val repo =
                mockk<LibraryRepository>(relaxed = true) {
                    coEvery { findSectionsByServerIncludingExcluded(any()) } answers { persistedSections.values.toList().right() }
                    coEvery { findSection(any(), any()) } answers { persistedSections[firstArg<String>() to secondArg<String>()].right() }
                    coEvery { findSnapshots(any(), any(), any(), isNull(), isNull()) } answers {
                        listOfNotNull(persistedSnapshots[firstArg<String>() to secondArg<String>()]).right()
                    }
                    coEvery { findRecentlyAdded(any(), any(), any()) } answers { cachedItems.values.toList().right() }
                    coEvery { findExistingRatingKeys(any(), any(), any()) } answers {
                        thirdArg<Set<String>>().intersect(cachedItems.keys).right()
                    }
                    coEvery { upsertMediaItems(any()) } answers {
                        firstArg<List<MediaItemCacheRecord>>().forEach { rec -> cachedItems[rec.ratingKey] = rec }
                        firstArg<List<MediaItemCacheRecord>>().size.right()
                    }
                    coEvery { findShowEnrichedMetadata(any()) } returns
                        emptyMap<Pair<String, String>, app.hononeko.miru.persistence.model.MediaItemEnrichedMetadataRecord>().right()
                    coEvery { deleteItemsUpdatedBefore(any(), any(), any()) } answers {
                        if (failPrune) MiruError.PersistenceError("deleteItemsUpdatedBefore", "prune failed").left() else 0.right()
                    }
                    coEvery { upsertSection(any()) } answers {
                        if (failUpsertSection) {
                            MiruError.PersistenceError("upsertSection", "upsert failed").left()
                        } else {
                            val sec = firstArg<LibrarySectionRecord>()
                            persistedSections[sec.serverId to sec.sectionKey] = sec
                            Unit.right()
                        }
                    }
                    coEvery { insertSnapshot(any()) } answers {
                        val snap = firstArg<LibrarySnapshotRecord>()
                        persistedSnapshots[snap.serverId to snap.sectionKey] = snap
                        Unit.right()
                    }
                    coEvery { summarizeCachedSectionStats(any(), any(), any()) } answers {
                        val gps = cachedItems.values.mapNotNull { rec -> rec.grandparentRatingKey }.toSet()
                        CachedSectionStatsRecord(gps.size, gps.size, cachedItems.size, 500L, 30_000L).right()
                    }
                }
            val adapter =
                object : MediaServerAdapter, LibraryCatalogCapability {
                    override val serverType: String = "silo"
                    override val declaredCapabilities: MediaServerCapabilities =
                        MediaServerCapabilities.FULL.copy(hasFastSectionCounts = false)
                    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> = error("unused")
                    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = error("unused")
                    override suspend fun fetchArtwork(path: String, width: Int?, height: Int?): Either<MiruError, ArtworkData> =
                        error("unused")
                    override fun mediaArtworkPath(ratingKey: String, isBackdrop: Boolean): String? = null
                    override suspend fun fetchLibrarySections() =
                        listOf(LibrarySectionInfo("2", "TV Shows", LibrarySectionType.SHOW)).right()
                    override suspend fun fetchLibraryCount(sectionKey: String, itemType: LibraryItemType?) = error("unused")
                    override suspend fun fetchLibraryItems(
                        sectionKey: String,
                        start: Int,
                        size: Int,
                        itemType: LibraryItemType?,
                    ): Either<MiruError, LibraryItemsPage> = error("unused")
                    override suspend fun fetchLibraryItemsPage(
                        sectionKey: String,
                        cursor: String?,
                        size: Int,
                        itemType: LibraryItemType?,
                    ): Either<MiruError, LibraryCursorPage> =
                        if (itemType == LibraryItemType.SHOW) {
                            LibraryCursorPage(currentShows, nextCursor = null).right()
                        } else {
                            LibraryCursorPage(listOf(ep1), nextCursor = null).right()
                        }
                    override suspend fun fetchRecentLibraryItemsPage(
                        sectionKey: String,
                        cursor: String?,
                        size: Int,
                        itemType: LibraryItemType?,
                    ): Either<MiruError, LibraryCursorPage> = LibraryCursorPage(currentRecent, nextCursor = null).right()
                }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val collector =
                    LibraryStatsCollector(
                        adapter = adapter,
                        serverIdProvider = { "srv-1".right() },
                        libraryRepository = repo,
                        scope = scope,
                        clock = { 10_000L },
                        enablePeriodicLoop = false,
                    )
                // Initial deep sync tracks {s-empty} and persists itemCount = 2
                collector.syncDeep("2").shouldBeRight()
                persistedSections["srv-1" to "2"]?.itemCount shouldBe 2

                // Subsequent deep sync reports NO empty shows, but deleteItemsUpdatedBefore fails -> {s-empty} must remain tracked
                currentShows = listOf(showsInitial.first())
                failPrune = true
                collector.syncDeep("2").shouldBeLeft().shouldBeInstanceOf<MiruError.PersistenceError>()
                failPrune = false

                // Same when upsertSection fails -> {s-empty} must still remain tracked
                failUpsertSection = true
                collector.syncDeep("2").shouldBeLeft().shouldBeInstanceOf<MiruError.PersistenceError>()
                failUpsertSection = false

                // Incremental sync adds s-3: because {s-empty} was NOT prematurely overwritten, itemCount = 2 (s-1, s-3) + 1 (s-empty) = 3!
                currentRecent = listOf(epNew, ep1)
                collector.syncTimelineIncremental("2").shouldBeRight()
                persistedSections["srv-1" to "2"]?.itemCount shouldBe 3
            } finally {
                scope.cancel()
            }
        }

        test("syncLibraryAccess skips replaceUserLibraryAccess and onLibrarySynced when grants are unchanged") {
            var storedAccess = emptyList<app.hononeko.miru.persistence.model.UserLibraryAccessRecord>()
            var replaceCalls = 0
            var syncedCallbacks = 0
            val repo =
                mockk<LibraryRepository>(relaxed = true).apply {
                    coEvery { findUserLibraryAccessByServer("srv-1") } answers { storedAccess.right() }
                    coEvery { replaceUserLibraryAccess("srv-1", any()) } answers {
                        replaceCalls += 1
                        storedAccess = secondArg()
                        Unit.right()
                    }
                }
            var grants =
                listOf(
                    app.hononeko.miru.adapter.MediaUserLibraryAccess(
                        externalUserId = "ext-1",
                        allLibraries = false,
                        sectionKeys = setOf("1", "2"),
                    ),
                )
            val adapter =
                object : MediaServerAdapter, LibraryCatalogCapability {
                    override val serverType: String = "plex"
                    override val capabilities = MediaServerCapabilities(supportsLibraries = true, supportsLibraryAccess = true)

                    override suspend fun checkHealth() = ServerIdentity("m", "Plex", "1").right()

                    override suspend fun fetchActiveSessions() = emptyList<ActiveStreamSnapshot>().right()

                    override fun mediaArtworkPath(
                        ratingKey: String,
                        isBackdrop: Boolean,
                    ): String? = null

                    override suspend fun fetchArtwork(
                        path: String,
                        width: Int?,
                        height: Int?,
                    ) = MiruError.NotFound("art", path).left()

                    override suspend fun fetchLibrarySections() = emptyList<LibrarySectionInfo>().right()

                    override suspend fun fetchLibraryCount(
                        sectionKey: String,
                        itemType: LibraryItemType?,
                    ) = 0.right()

                    override suspend fun fetchLibraryItems(
                        sectionKey: String,
                        start: Int,
                        size: Int,
                        itemType: LibraryItemType?,
                    ) = LibraryItemsPage(0, start, emptyList()).right()

                    override suspend fun fetchUserLibraryAccess() = grants.right()
                }
            val nowMs = AtomicLong(1_000L)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val collector =
                    LibraryStatsCollector(
                        adapter = adapter,
                        serverIdProvider = { "srv-1".right() },
                        libraryRepository = repo,
                        scope = scope,
                        clock = { nowMs.get() },
                        enablePeriodicLoop = false,
                        onLibrarySynced = { syncedCallbacks += 1 },
                    )

                collector.syncLibraryAccess().shouldBeRight() shouldBe 1
                replaceCalls shouldBe 1
                syncedCallbacks shouldBe 1

                // Same grants with advancing clock: zero DB writes and zero cache invalidation callbacks
                nowMs.set(50_000L)
                collector.syncLibraryAccess().shouldBeRight() shouldBe 1
                replaceCalls shouldBe 1
                syncedCallbacks shouldBe 1

                // Changed grant triggers replace and invalidation callback
                grants =
                    listOf(
                        app.hononeko.miru.adapter.MediaUserLibraryAccess(
                            externalUserId = "ext-1",
                            allLibraries = true,
                            sectionKeys = emptySet(),
                        ),
                    )
                nowMs.set(60_000L)
                collector.syncLibraryAccess().shouldBeRight() shouldBe 1
                replaceCalls shouldBe 2
                syncedCallbacks shouldBe 2
            } finally {
                scope.cancel()
            }
        }
    })
