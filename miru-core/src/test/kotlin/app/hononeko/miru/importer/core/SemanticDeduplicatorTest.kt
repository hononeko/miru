package app.hononeko.miru.importer.core

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.DelegatingMediaServerAdapter
import app.hononeko.miru.adapter.HistoryExportMode
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerHistoryEntry
import app.hononeko.miru.adapter.MediaServerHistoryPage
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk

private const val BASE_TS = 1_750_000_000_000L
private const val ONE_SEC = 1_000L
private const val ONE_MIN = 60_000L

class SemanticDeduplicatorTest :
    FunSpec({
        context("SemanticDeduplicator.isMatch") {
            test("interval vs interval matches overlapping windows above minimum overlap threshold") {
                val a = SemanticPlayWindow(BASE_TS, BASE_TS + 22 * ONE_MIN)
                val b = SemanticPlayWindow(BASE_TS + 10 * ONE_MIN, BASE_TS + 32 * ONE_MIN)
                SemanticDeduplicator.isMatch(a, b) shouldBe true
            }

            test("interval vs interval enforces 25% of shorter span capped at 60s when starts and stops are outside tolerance") {
                // 2-minute clip: 25% = 30s required overlap; starts and stops differ by > 5m if b is longer
                val a = SemanticPlayWindow(BASE_TS, BASE_TS + 2 * ONE_MIN)
                val bOverlap30s = SemanticPlayWindow(BASE_TS + 90 * ONE_SEC, BASE_TS + 15 * ONE_MIN)
                val bOverlap29s = SemanticPlayWindow(BASE_TS + 91 * ONE_SEC, BASE_TS + 15 * ONE_MIN)
                SemanticDeduplicator.isMatch(a, bOverlap30s, toleranceMs = 10 * ONE_SEC) shouldBe true
                SemanticDeduplicator.isMatch(a, bOverlap29s, toleranceMs = 10 * ONE_SEC) shouldBe false

                // 30-minute clips: required overlap capped at 60s
                val longA = SemanticPlayWindow(BASE_TS, BASE_TS + 30 * ONE_MIN)
                val longB60s = SemanticPlayWindow(BASE_TS + 29 * ONE_MIN, BASE_TS + 59 * ONE_MIN)
                val longB59s = SemanticPlayWindow(BASE_TS + 29 * ONE_MIN + ONE_SEC, BASE_TS + 59 * ONE_MIN)
                SemanticDeduplicator.isMatch(longA, longB60s, toleranceMs = 10 * ONE_SEC) shouldBe true
                SemanticDeduplicator.isMatch(longA, longB59s, toleranceMs = 10 * ONE_SEC) shouldBe false
            }

            test("interval vs interval matches start-only or stop-only alignment within tolerance") {
                val a = SemanticPlayWindow(BASE_TS, BASE_TS + 45 * ONE_MIN)
                // Same start within 4m, stopped early (no overlap if shorter, or drifted stop)
                val startAligned = SemanticPlayWindow(BASE_TS + 4 * ONE_MIN, BASE_TS + 6 * ONE_MIN)
                SemanticDeduplicator.isMatch(a, startAligned) shouldBe true

                // Same stop within 5m, different start (e.g. estimated start from different runtime)
                val stopAligned = SemanticPlayWindow(BASE_TS + 50 * ONE_MIN, BASE_TS + 45 * ONE_MIN + 5 * ONE_MIN)
                SemanticDeduplicator.isMatch(a, stopAligned) shouldBe true
            }

            test("back-to-back 22-minute episode rewatch is NOT collapsed") {
                val first = SemanticPlayWindow(BASE_TS, BASE_TS + 22 * ONE_MIN)
                val second = SemanticPlayWindow(BASE_TS + 28 * ONE_MIN, BASE_TS + 50 * ONE_MIN)
                SemanticDeduplicator.isMatch(first, second) shouldBe false
            }

            test("point vs interval matches inside tolerance-padded interval and rejects 1ms outside") {
                val interval = SemanticPlayWindow(BASE_TS + 10 * ONE_MIN, BASE_TS + 55 * ONE_MIN)
                val atLowerBound = SemanticPlayWindow(BASE_TS + 5 * ONE_MIN, BASE_TS + 5 * ONE_MIN)
                val belowLowerBound = SemanticPlayWindow(BASE_TS + 5 * ONE_MIN - 1L, BASE_TS + 5 * ONE_MIN - 1L)
                val inside = SemanticPlayWindow(BASE_TS + 30 * ONE_MIN, BASE_TS + 30 * ONE_MIN)
                val atUpperBound = SemanticPlayWindow(BASE_TS + 60 * ONE_MIN, BASE_TS + 60 * ONE_MIN)
                val aboveUpperBound = SemanticPlayWindow(BASE_TS + 60 * ONE_MIN + 1L, BASE_TS + 60 * ONE_MIN + 1L)

                // Incoming point vs existing interval
                SemanticDeduplicator.isMatch(atLowerBound, interval) shouldBe true
                SemanticDeduplicator.isMatch(belowLowerBound, interval) shouldBe false
                SemanticDeduplicator.isMatch(inside, interval) shouldBe true
                SemanticDeduplicator.isMatch(atUpperBound, interval) shouldBe true
                SemanticDeduplicator.isMatch(aboveUpperBound, interval) shouldBe false

                // Incoming interval vs existing point (symmetric)
                SemanticDeduplicator.isMatch(interval, atLowerBound) shouldBe true
                SemanticDeduplicator.isMatch(interval, belowLowerBound) shouldBe false
                SemanticDeduplicator.isMatch(interval, atUpperBound) shouldBe true
                SemanticDeduplicator.isMatch(interval, aboveUpperBound) shouldBe false
            }

            test("point vs point matches within exact tolerance boundary") {
                val a = SemanticPlayWindow(BASE_TS, BASE_TS)
                val atEdgeTs = BASE_TS + DEFAULT_SEMANTIC_DEDUP_TOLERANCE_MS
                val exactBoundary = SemanticPlayWindow(atEdgeTs, atEdgeTs)
                val outside = SemanticPlayWindow(atEdgeTs + 1L, atEdgeTs + 1L)

                SemanticDeduplicator.isMatch(a, exactBoundary) shouldBe true
                SemanticDeduplicator.isMatch(a, outside) shouldBe false
            }
        }

        context("SemanticDedupIndex") {
            test("rejects invalid constructor bounds") {
                shouldThrow<IllegalArgumentException> { SemanticDedupIndex(toleranceMs = -1L) }
                shouldThrow<IllegalArgumentException> { SemanticDedupIndex(minIntervalSpanMs = 0L) }
            }

            test("distinguishes consecutive episodes of the same show during a binge-watch") {
                val index = SemanticDedupIndex()
                val ep1Keys = SemanticDeduplicator.buildMediaKeys(100L, "episode", 1, 1, "Pilot")
                val ep2Keys = SemanticDeduplicator.buildMediaKeys(100L, "episode", 1, 2, "Second Episode")

                val ep1Window = SemanticPlayWindow(BASE_TS, BASE_TS + 22 * ONE_MIN)
                val ep2Window = SemanticPlayWindow(BASE_TS + 22 * ONE_MIN, BASE_TS + 44 * ONE_MIN)
                val ep1Overlap = SemanticPlayWindow(BASE_TS + 2 * ONE_MIN, BASE_TS + 22 * ONE_MIN)
                index.checkAndRecord("account:alice", ep1Keys, ep1Window) shouldBe false
                index.checkAndRecord("account:alice", ep2Keys, ep2Window) shouldBe false
                // Re-importing ep1 in same window IS detected as duplicate
                index.checkAndRecord("account:alice", ep1Keys, ep1Overlap) shouldBe true
                index.entryCount shouldBe 2
            }

            test("matches indexed vs unindexed episodes by folded title without colliding distinct numbered episodes") {
                val index = SemanticDedupIndex()
                val s01e01 = SemanticDeduplicator.buildMediaKeys(200L, "episode", 1, 1, "Café Pilot")
                val s02e01SameTitle = SemanticDeduplicator.buildMediaKeys(200L, "episode", 2, 1, "Cafe Pilot")
                val unindexed = SemanticDeduplicator.buildMediaKeys(200L, "episode", null, null, "Cafe Pilot")

                val window = SemanticPlayWindow(BASE_TS, BASE_TS + 40 * ONE_MIN)
                index.add("account:alice", s01e01, window)

                val stopPoint = SemanticPlayWindow(BASE_TS + 40 * ONE_MIN, BASE_TS + 40 * ONE_MIN)
                // Unindexed incoming matches existing indexed S01E01
                index.hasMatch("account:alice", unindexed, stopPoint) shouldBe true
                // Different numbered episode with same title does NOT collide with S01E01
                index.hasMatch("account:alice", s02e01SameTitle, window) shouldBe false

                // Reverse: unindexed existing matches indexed incoming
                val reverseIndex = SemanticDedupIndex()
                reverseIndex.add("account:bob", unindexed, window)
                reverseIndex.hasMatch("account:bob", s01e01, stopPoint) shouldBe true
            }

            test("handles blank-title unindexed episode and isolates viewers") {
                val index = SemanticDedupIndex()
                val unknownEp = SemanticDeduplicator.buildMediaKeys(300L, "episode", null, null, "   ")
                val movieKeys = SemanticDeduplicator.buildMediaKeys(400L, "movie", null, null, "Dune")
                val window = SemanticPlayWindow(BASE_TS, BASE_TS + 120 * ONE_MIN)

                index.checkAndRecord("user:u1", unknownEp, window) shouldBe false
                index.checkAndRecord("user:u1", unknownEp, window) shouldBe true
                index.checkAndRecord("user:u2", unknownEp, window) shouldBe false

                index.checkAndRecord("account:a1", movieKeys, window) shouldBe false
                index.checkAndRecord("account:a2", movieKeys, window) shouldBe false
            }

            test("grows buckets and maintains exact binary search across out-of-order and long-span intervals") {
                val index = SemanticDedupIndex()
                val movieKeys = SemanticDeduplicator.buildMediaKeys(500L, "movie", null, null, "Epic")

                // Insert 20 plays out of chronological order, including a 4-hour play early on
                val longPlay = SemanticPlayWindow(BASE_TS, BASE_TS + 240 * ONE_MIN)
                index.add("account:alice", movieKeys, longPlay)
                for (i in 20 downTo 1) {
                    val start = BASE_TS + (i * 10L) * 60 * ONE_MIN
                    index.add("account:alice", movieKeys, SemanticPlayWindow(start, start + 30 * ONE_MIN))
                }
                index.entryCount shouldBe 21

                // Point near the end of the 4-hour play (far after its start) MUST still match via maxSpanMs lower bound
                val nearLongEnd = SemanticPlayWindow(BASE_TS + 240 * ONE_MIN, BASE_TS + 240 * ONE_MIN)
                val gapWindow = SemanticPlayWindow(BASE_TS + 400 * ONE_MIN, BASE_TS + 430 * ONE_MIN)
                index.hasMatch("account:alice", movieKeys, nearLongEnd) shouldBe true
                // Gap between plays does NOT match
                index.hasMatch("account:alice", movieKeys, gapWindow) shouldBe false
                // Play #15 matches
                val target15 = BASE_TS + (15 * 10L) * 60 * ONE_MIN
                val point15 = SemanticPlayWindow(target15 + 15 * ONE_MIN, target15 + 15 * ONE_MIN)
                index.hasMatch("account:alice", movieKeys, point15) shouldBe true
            }
        }

        context("HistoryBatchImportSink Tier-1 and Tier-2 interaction") {
            test("runs Tier-1 before Tier-2, tracks exact vs semantic counts, and supports multi-batch dryRun") {
                val repo = mockk<PlaybackWriteRepository>()
                coEvery { repo.findExistingImportKeys(any()) } returns Either.Right(setOf("key-existing"))
                coEvery { repo.insertBatchIfAbsentByImportKey(any()) } answers {
                    Either.Right(firstArg<List<PlaybackHistoryRecord>>().size)
                }

                val seenBySemantic = mutableListOf<String>()
                val semantic =
                    BatchSemanticDeduplicator { records ->
                        seenBySemantic += records.map { it.id }
                        Either.Right(records.filter { it.id == "rec-sem" }.map { it.id }.toSet())
                    }

                val deltas = mutableListOf<BatchFlushDelta>()
                val sink =
                    HistoryBatchImportSink(
                        playbackHistoryRepository = repo,
                        dryRun = false,
                        batchSize = 10,
                        semanticDeduplicator = semantic,
                        onBatchFlushed = { deltas += it },
                    )

                sink.add(sampleHistoryRecord("rec-existing", "u1", "key-existing")).shouldBeRight()
                sink.add(sampleHistoryRecord("rec-inbatch-1", "u1", "key-dup")).shouldBeRight()
                sink.add(sampleHistoryRecord("rec-inbatch-2", "u1", "key-dup")).shouldBeRight()
                sink.add(sampleHistoryRecord("rec-sem", "u2", "key-sem")).shouldBeRight()
                sink.add(sampleHistoryRecord("rec-new", "u2", "key-new")).shouldBeRight()
                sink.flush().shouldBeRight()

                // Tier-1 dupes (rec-existing, rec-inbatch-2) must NOT reach semantic deduplicator
                seenBySemantic shouldBe listOf("rec-inbatch-1", "rec-sem", "rec-new")
                sink.importedCount shouldBe 2
                sink.skippedExactDuplicateCount shouldBe 2
                sink.skippedSemanticDuplicateCount shouldBe 1
                sink.skippedDuplicateCount shouldBe 3
                deltas.single().skippedExactDuplicate shouldBe 2
                deltas.single().skippedSemanticDuplicate shouldBe 1

                val tallies = sink.userTalliesSnapshot()
                tallies["u1"] shouldBe SinkUserTallies(imported = 1, skippedExactDuplicate = 2, skippedSemanticDuplicate = 0)
                tallies["u2"] shouldBe SinkUserTallies(imported = 1, skippedExactDuplicate = 0, skippedSemanticDuplicate = 1)

                // Dry-run across multiple batches tracks keys across batches and never writes
                val dryRepo = mockk<PlaybackWriteRepository>()
                coEvery { dryRepo.findExistingImportKeys(any()) } returns Either.Right(emptySet())
                val drySink =
                    HistoryBatchImportSink(
                        playbackHistoryRepository = dryRepo,
                        dryRun = true,
                        batchSize = 1,
                        semanticDeduplicator = BatchSemanticDeduplicator { Either.Right(emptySet()) },
                    )
                drySink.add(sampleHistoryRecord("d1", "u1", "same-key")).shouldBeRight() shouldBe true
                drySink.add(sampleHistoryRecord("d2", "u1", "same-key")).shouldBeRight() shouldBe true
                drySink.importedCount shouldBe 1
                drySink.skippedExactDuplicateCount shouldBe 1
                coVerify(exactly = 0) { dryRepo.insertBatchIfAbsentByImportKey(any()) }
            }
        }

        context("MediaServerAdapter history export contract") {
            test("default fetchPlaybackHistory returns UpstreamUnavailable and DelegatingMediaServerAdapter forwards calls") {
                val baseAdapter = FakeMinimalAdapter()
                baseAdapter.capabilities.historyExportMode shouldBe HistoryExportMode.NONE
                val err = baseAdapter.fetchPlaybackHistory(cursor = "c1", pageSize = 50, sinceMs = 100L).shouldBeLeft()
                err.shouldBeInstanceOf<MiruError.UpstreamUnavailable>()

                val expectedPage =
                    MediaServerHistoryPage(
                        items =
                            listOf(
                                MediaServerHistoryEntry(
                                    sourcePlayId = "e1",
                                    userExternalId = "u1",
                                    media =
                                        StreamMedia(
                                            ratingKey = "rk1",
                                            mediaType = MediaType.MOVIE,
                                            title = "Arrival",
                                            durationMs = 116 * ONE_MIN,
                                        ),
                                    startedAtMs = BASE_TS,
                                    stoppedAtMs = BASE_TS + 116 * ONE_MIN,
                                ),
                            ),
                        nextCursor = "cursor-2",
                        totalEstimated = 10,
                    )
                val historyAdapter = FakeMinimalAdapter(historyPage = expectedPage)
                val delegating = DelegatingMediaServerAdapter(historyAdapter)
                delegating.capabilities.historyExportMode shouldBe HistoryExportMode.PER_PLAY_LOG
                delegating
                    .fetchPlaybackHistory(
                        cursor = "c0",
                        pageSize = 25,
                        sinceMs = 500L,
                        excludedSectionKeys = setOf("sec-1"),
                    ).shouldBeRight() shouldBe expectedPage
                historyAdapter.lastCursor shouldBe "c0"
                historyAdapter.lastPageSize shouldBe 25
                historyAdapter.lastSinceMs shouldBe 500L
                historyAdapter.lastExcluded shouldBe setOf("sec-1")
            }
        }
    })

private fun sampleHistoryRecord(
    id: String,
    userId: String,
    importKey: String,
): PlaybackHistoryRecord =
    PlaybackHistoryRecord(
        id = id,
        serverId = "srv-1",
        userId = userId,
        externalImportKey = importKey,
        media =
            MediaMetadataRecord(
                ratingKey = "rk-$id",
                mediaType = "movie",
                title = "Movie $id",
                durationMs = 5_400_000L,
            ),
        viewOffsetMs = 5_400_000L,
        watchedDurationSec = 5_400,
        completionPercent = 100.0,
        isWatched = true,
        streamTech = StreamTechRecord(streamDecision = "direct_play"),
        player = PlayerRecord(),
        startedAtMs = BASE_TS,
        stoppedAtMs = BASE_TS + 5_400_000L,
    )

private class FakeMinimalAdapter(
    private val historyPage: MediaServerHistoryPage? = null,
) : MediaServerAdapter {
    var lastCursor: String? = null
    var lastPageSize: Int? = null
    var lastSinceMs: Long? = null
    var lastExcluded: Set<String>? = null

    override val serverType: String = "plex"

    override val capabilities: MediaServerCapabilities =
        MediaServerCapabilities(
            historyExportMode = if (historyPage != null) HistoryExportMode.PER_PLAY_LOG else HistoryExportMode.NONE,
        )

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        Either.Left(MiruError.UpstreamUnavailable(serverType, "unused"))

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = Either.Right(emptyList())

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = Either.Right(emptyList())

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> = Either.Right(emptyList())

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> = Either.Right(0)

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> = Either.Right(LibraryItemsPage(totalSize = 0, offset = 0, items = emptyList()))

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
        Either.Left(MiruError.UpstreamUnavailable(serverType, "unused"))

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = Either.Left(MiruError.UpstreamUnavailable(serverType, "unused"))

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = null

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> = Either.Right(Unit)

    override suspend fun fetchPlaybackHistory(
        cursor: String?,
        pageSize: Int,
        sinceMs: Long?,
        excludedSectionKeys: Set<String>,
    ): Either<MiruError, MediaServerHistoryPage> {
        lastCursor = cursor
        lastPageSize = pageSize
        lastSinceMs = sinceMs
        lastExcluded = excludedSectionKeys
        return historyPage?.let { Either.Right(it) }
            ?: super.fetchPlaybackHistory(cursor, pageSize, sinceMs, excludedSectionKeys)
    }
}
