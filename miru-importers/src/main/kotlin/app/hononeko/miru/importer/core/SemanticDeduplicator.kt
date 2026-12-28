package app.hononeko.miru.importer.core

import app.hononeko.miru.domain.foldTitleForGraph
import kotlin.math.abs

const val DEFAULT_SEMANTIC_DEDUP_TOLERANCE_MS = 300_000L
const val DEFAULT_TRACK_SEMANTIC_DEDUP_TOLERANCE_MS = 30_000L
const val DEFAULT_MIN_INTERVAL_SPAN_MS = 60_000L
private const val MIN_INTERVAL_OVERLAP_CAP_MS = 60_000L
private const val MIN_INTERVAL_OVERLAP_RATIO = 0.25
private const val INITIAL_BUCKET_CAPACITY = 4
private const val SMALL_RUN_THRESHOLD = 32
private const val INITIAL_RUN_SLOTS = 4

/**
 * Canonical media identity key for Tier-2 semantic playback deduplication.
 *
 * Because `history_media_dim.media_entity_id` maps every episode of a series to its show's
 * `media_entities.id`, episodes carry an [episodeDiscriminator] (`ep:<season>:<episode>` when
 * indices exist, or `epTitle:<foldedTitle>` fallback) so consecutive episodes in a binge-watch
 * never collide while still matching across Plex, Jellyfin, and Silo.
 *
 * Tracks carry [isTrack] = `true` so [SemanticDeduplicator] applies the tighter
 * [DEFAULT_TRACK_SEMANTIC_DEDUP_TOLERANCE_MS] cap rather than the 5-minute video window.
 */
data class SemanticMediaKey(
    val mediaEntityId: Long,
    val episodeDiscriminator: String = "",
    val isTrack: Boolean = false,
)

/**
 * Primary and optional fallback-title keys derived for a single play.
 *
 * - For non-episodes: [primary] is `(mediaEntityId, "")`, [titleKey] is `null`, [hasEpisodeIndices] is `false`.
 * - For episodes with both season & episode indices: [primary] is `(showEntityId, "ep:S:E")`,
 *   [titleKey] is `(showEntityId, "epTitle:<foldedTitle>")` when title is non-blank, and [hasEpisodeIndices] is `true`.
 * - For episodes missing indices: [primary] is `(showEntityId, "epTitle:<foldedTitle>")`,
 *   [titleKey] is `null`, and [hasEpisodeIndices] is `false`.
 */
data class SemanticPlayMediaKeys(
    val primary: SemanticMediaKey,
    val titleKey: SemanticMediaKey? = null,
    val hasEpisodeIndices: Boolean = false,
)

/**
 * Playback time window `(startedAtMs, stoppedAtMs)` used by [SemanticDeduplicator].
 */
data class SemanticPlayWindow(
    val startedAtMs: Long,
    val stoppedAtMs: Long,
) {
    val effectiveStartMs: Long
        get() = minOf(startedAtMs, stoppedAtMs).coerceAtLeast(0L)

    val effectiveStopMs: Long
        get() = maxOf(startedAtMs, stoppedAtMs).coerceAtLeast(0L)

    val spanMs: Long
        get() = effectiveStopMs - effectiveStartMs
}

/**
 * Pure ADR-004 §5.2 semantic play-matching predicate and canonical episode key derivation.
 */
object SemanticDeduplicator {
    fun buildMediaKeys(
        mediaEntityId: Long,
        mediaType: String,
        parentIndex: Int?,
        mediaIndex: Int?,
        title: String,
    ): SemanticPlayMediaKeys {
        val normalizedType = mediaType.trim().lowercase()
        if (normalizedType != "episode") {
            return SemanticPlayMediaKeys(
                primary = SemanticMediaKey(mediaEntityId = mediaEntityId, isTrack = normalizedType == "track"),
            )
        }
        val foldedTitle = foldTitleForGraph(title)
        val titleKey =
            if (foldedTitle.isNotEmpty()) {
                SemanticMediaKey(mediaEntityId = mediaEntityId, episodeDiscriminator = "epTitle:$foldedTitle")
            } else {
                null
            }
        val hasIndices = parentIndex != null && mediaIndex != null && parentIndex >= 0 && mediaIndex >= 0
        return if (hasIndices) {
            SemanticPlayMediaKeys(
                primary = SemanticMediaKey(mediaEntityId = mediaEntityId, episodeDiscriminator = "ep:$parentIndex:$mediaIndex"),
                titleKey = titleKey,
                hasEpisodeIndices = true,
            )
        } else {
            SemanticPlayMediaKeys(
                primary = titleKey ?: SemanticMediaKey(mediaEntityId = mediaEntityId, episodeDiscriminator = "ep:unknown"),
                titleKey = null,
                hasEpisodeIndices = false,
            )
        }
    }

    /**
     * Evaluates whether [incoming] and [existing] represent the same play for the same canonical
     * viewer and media item under ADR-004 §5.2:
     * - Effective tolerance is capped to [DEFAULT_TRACK_SEMANTIC_DEDUP_TOLERANCE_MS] when [isTrack] is `true`.
     * - **Interval vs. Interval:** unpadded overlap >= `min(60s, 25% of shorter span)` OR
     *   `|startA - startB| <= boundaryTol` OR `|stopA - stopB| <= boundaryTol`, where
     *   `boundaryTol = min(effectiveTolerance, max(0, shorterSpan / 2 - 1))` so back-to-back plays
     *   of short items (e.g., 3-minute songs or 5-minute episodes) never collapse.
     * - **Point vs. Interval:** timestamp-only point (`span == 0`) inside `[interval.start - effectiveTol, interval.stop + effectiveTol]`;
     *   positive-span short play requires overlap or proportionally capped boundary proximity.
     * - **Point vs. Point:** two positive-span short plays require overlap or proportionally capped boundary proximity;
     *   if either is a timestamp-only point (`span == 0`), `|tA - tB| <= effectiveTol`.
     */
    fun isMatch(
        incoming: SemanticPlayWindow,
        existing: SemanticPlayWindow,
        toleranceMs: Long = DEFAULT_SEMANTIC_DEDUP_TOLERANCE_MS,
        minIntervalSpanMs: Long = DEFAULT_MIN_INTERVAL_SPAN_MS,
        isTrack: Boolean = false,
    ): Boolean =
        isMatchRaw(
            aStart = incoming.effectiveStartMs,
            aStop = incoming.effectiveStopMs,
            bStart = existing.effectiveStartMs,
            bStop = existing.effectiveStopMs,
            toleranceMs = effectiveToleranceFor(toleranceMs, isTrack),
            minIntervalSpanMs = minIntervalSpanMs.coerceAtLeast(1L),
        )

    internal fun effectiveToleranceFor(
        toleranceMs: Long,
        isTrack: Boolean,
    ): Long {
        val safeTolerance = toleranceMs.coerceAtLeast(0L)
        return if (isTrack) minOf(safeTolerance, DEFAULT_TRACK_SEMANTIC_DEDUP_TOLERANCE_MS) else safeTolerance
    }

    internal fun isMatchRaw(
        aStart: Long,
        aStop: Long,
        bStart: Long,
        bStop: Long,
        toleranceMs: Long,
        minIntervalSpanMs: Long,
    ): Boolean {
        val aSpan = aStop - aStart
        val bSpan = bStop - bStart
        val aIsInterval = aSpan >= minIntervalSpanMs
        val bIsInterval = bSpan >= minIntervalSpanMs

        return when {
            aIsInterval && bIsInterval ->
                matchesTwoSpans(
                    aStart = aStart,
                    aStop = aStop,
                    aSpan = aSpan,
                    bStart = bStart,
                    bStop = bStop,
                    bSpan = bSpan,
                    effectiveToleranceMs = toleranceMs,
                    overlapCapMs = MIN_INTERVAL_OVERLAP_CAP_MS,
                )

            aIsInterval ->
                matchesPointAndInterval(
                    intStart = aStart,
                    intStop = aStop,
                    intSpan = aSpan,
                    ptStart = bStart,
                    ptStop = bStop,
                    ptSpan = bSpan,
                    effectiveToleranceMs = toleranceMs,
                )

            bIsInterval ->
                matchesPointAndInterval(
                    intStart = bStart,
                    intStop = bStop,
                    intSpan = bSpan,
                    ptStart = aStart,
                    ptStop = aStop,
                    ptSpan = aSpan,
                    effectiveToleranceMs = toleranceMs,
                )

            aSpan > 0L && bSpan > 0L ->
                matchesTwoSpans(
                    aStart = aStart,
                    aStop = aStop,
                    aSpan = aSpan,
                    bStart = bStart,
                    bStop = bStop,
                    bSpan = bSpan,
                    effectiveToleranceMs = toleranceMs,
                    overlapCapMs = MIN_INTERVAL_OVERLAP_CAP_MS,
                )

            else -> abs(aStop - bStop) <= toleranceMs
        }
    }

    private fun proportionalBoundaryTolerance(
        effectiveToleranceMs: Long,
        shorterSpanMs: Long,
    ): Long {
        val halfSpanCap = ((shorterSpanMs / 2L) - 1L).coerceAtLeast(0L)
        return minOf(effectiveToleranceMs, halfSpanCap)
    }

    private fun matchesTwoSpans(
        aStart: Long,
        aStop: Long,
        aSpan: Long,
        bStart: Long,
        bStop: Long,
        bSpan: Long,
        effectiveToleranceMs: Long,
        overlapCapMs: Long,
    ): Boolean {
        val overlapMs = minOf(aStop, bStop) - maxOf(aStart, bStart)
        val shorterSpan = minOf(aSpan, bSpan)
        val requiredOverlapMs =
            minOf(
                overlapCapMs,
                (shorterSpan * MIN_INTERVAL_OVERLAP_RATIO).toLong(),
            ).coerceAtLeast(1L)
        val boundaryToleranceMs = proportionalBoundaryTolerance(effectiveToleranceMs, shorterSpan)
        return overlapMs >= requiredOverlapMs ||
            abs(aStart - bStart) <= boundaryToleranceMs ||
            abs(aStop - bStop) <= boundaryToleranceMs
    }

    private fun matchesPointAndInterval(
        intStart: Long,
        intStop: Long,
        intSpan: Long,
        ptStart: Long,
        ptStop: Long,
        ptSpan: Long,
        effectiveToleranceMs: Long,
    ): Boolean {
        if (ptSpan == 0L) {
            val lo = (intStart - effectiveToleranceMs).coerceAtLeast(0L)
            val hi = intStop + effectiveToleranceMs
            return ptStop in lo..hi
        }
        val overlapMs = minOf(intStop, ptStop) - maxOf(intStart, ptStart)
        if (overlapMs > 0L) {
            return true
        }
        val pad = proportionalBoundaryTolerance(effectiveToleranceMs, minOf(intSpan, ptSpan))
        return abs(ptStart - intStart) <= pad || abs(ptStop - intStop) <= pad
    }
}

/**
 * Compact in-memory index of existing and intra-import play windows keyed by
 * `(canonicalViewerKey, SemanticMediaKey)` using primitive [LongArray] pairs (`16 bytes` per play)
 * sorted by `startedAtMs` for exact O(log N) lookups without per-row database queries.
 */
class SemanticDedupIndex(
    private val toleranceMs: Long = DEFAULT_SEMANTIC_DEDUP_TOLERANCE_MS,
    private val minIntervalSpanMs: Long = DEFAULT_MIN_INTERVAL_SPAN_MS,
) {
    init {
        require(toleranceMs >= 0L) { "toleranceMs must be >= 0" }
        require(minIntervalSpanMs >= 1L) { "minIntervalSpanMs must be >= 1" }
    }

    private data class BucketKey(
        val viewerKey: String,
        val mediaKey: SemanticMediaKey,
    )

    private class SortedRun(
        val starts: LongArray,
        val stops: LongArray,
        val count: Int,
        val maxSpanMs: Long,
    )

    /**
     * Hybrid play-window bucket achieving O(1) amortized appends on both ascending and descending
     * streams (even under interleaved [checkAndRecord] calls) via dual monotonic primitive arrays,
     * paired with Bentley-Saxe log-tiered sorted runs for arbitrary out-of-order inserts:
     * - [ascStarts]/[ascStops]: non-decreasing `(startMs, stopMs)` sequence (ascending appends).
     * - [descStarts]/[descStops]: non-increasing `(startMs, stopMs)` sequence (descending appends),
     *   allocated lazily on the first reverse-chronological insert.
     * - [smallStarts]/[smallStops] + [runs]: lazily allocated sorted buffer promoted into
     *   power-of-two sorted runs (`O(log B)` amortized insert, `O(log^2 B)` worst-case lookup).
     */
    private class WindowBucket {
        private var ascStarts = LongArray(INITIAL_BUCKET_CAPACITY)
        private var ascStops = LongArray(INITIAL_BUCKET_CAPACITY)
        private var ascCount = 0
        private var ascMaxSpanMs = 0L

        private var descStarts: LongArray? = null
        private var descStops: LongArray? = null
        private var descCount = 0
        private var descMaxSpanMs = 0L

        private var smallStarts: LongArray? = null
        private var smallStops: LongArray? = null
        private var smallCount = 0
        private var smallMaxSpanMs = 0L
        private var runs: Array<SortedRun?>? = null

        fun add(
            startMs: Long,
            stopMs: Long,
        ) {
            val span = stopMs - startMs
            if (ascCount == 0 || comparePairs(startMs, stopMs, ascStarts[ascCount - 1], ascStops[ascCount - 1]) >= 0) {
                appendAscending(startMs, stopMs, span)
                return
            }
            if (canAppendDescending(startMs, stopMs)) {
                appendDescending(startMs, stopMs, span)
                return
            }
            addOutOfOrder(startMs, stopMs, span)
        }

        private fun canAppendDescending(
            startMs: Long,
            stopMs: Long,
        ): Boolean {
            if (descCount == 0) return true
            val dStarts = descStarts ?: return false
            val dStops = descStops ?: return false
            return comparePairs(startMs, stopMs, dStarts[descCount - 1], dStops[descCount - 1]) <= 0
        }

        fun hasMatch(
            inStart: Long,
            inStop: Long,
            toleranceMs: Long,
            minIntervalSpanMs: Long,
        ): Boolean {
            if (hasMatchAscending(ascStarts, ascStops, ascCount, ascMaxSpanMs, inStart, inStop, toleranceMs, minIntervalSpanMs)) {
                return true
            }
            if (hasDescendingMatch(inStart, inStop, toleranceMs, minIntervalSpanMs)) {
                return true
            }
            if (hasSmallMatch(inStart, inStop, toleranceMs, minIntervalSpanMs)) {
                return true
            }
            val existingRuns = runs ?: return false
            for (run in existingRuns) {
                if (run != null &&
                    hasMatchAscending(run.starts, run.stops, run.count, run.maxSpanMs, inStart, inStop, toleranceMs, minIntervalSpanMs)
                ) {
                    return true
                }
            }
            return false
        }

        private fun hasDescendingMatch(
            inStart: Long,
            inStop: Long,
            toleranceMs: Long,
            minIntervalSpanMs: Long,
        ): Boolean {
            val dStarts = descStarts ?: return false
            val dStops = descStops ?: return false
            if (descCount == 0) return false
            return hasMatchDescending(dStarts, dStops, descCount, descMaxSpanMs, inStart, inStop, toleranceMs, minIntervalSpanMs)
        }

        private fun hasSmallMatch(
            inStart: Long,
            inStop: Long,
            toleranceMs: Long,
            minIntervalSpanMs: Long,
        ): Boolean {
            val sStarts = smallStarts ?: return false
            val sStops = smallStops ?: return false
            if (smallCount == 0) return false
            return hasMatchAscending(sStarts, sStops, smallCount, smallMaxSpanMs, inStart, inStop, toleranceMs, minIntervalSpanMs)
        }

        private fun appendAscending(
            startMs: Long,
            stopMs: Long,
            span: Long,
        ) {
            if (ascCount == ascStarts.size) {
                val newCap = ascStarts.size * 2
                ascStarts = ascStarts.copyOf(newCap)
                ascStops = ascStops.copyOf(newCap)
            }
            ascStarts[ascCount] = startMs
            ascStops[ascCount] = stopMs
            ascCount++
            if (span > ascMaxSpanMs) ascMaxSpanMs = span
        }

        private fun appendDescending(
            startMs: Long,
            stopMs: Long,
            span: Long,
        ) {
            var dStarts = descStarts
            var dStops = descStops
            if (dStarts == null || dStops == null) {
                dStarts = LongArray(INITIAL_BUCKET_CAPACITY)
                dStops = LongArray(INITIAL_BUCKET_CAPACITY)
                descStarts = dStarts
                descStops = dStops
            } else if (descCount == dStarts.size) {
                val newCap = dStarts.size * 2
                dStarts = dStarts.copyOf(newCap)
                dStops = dStops.copyOf(newCap)
                descStarts = dStarts
                descStops = dStops
            }
            dStarts[descCount] = startMs
            dStops[descCount] = stopMs
            descCount++
            if (span > descMaxSpanMs) descMaxSpanMs = span
        }

        private fun addOutOfOrder(
            startMs: Long,
            stopMs: Long,
            span: Long,
        ) {
            var sStarts = smallStarts
            var sStops = smallStops
            if (sStarts == null || sStops == null) {
                sStarts = LongArray(SMALL_RUN_THRESHOLD)
                sStops = LongArray(SMALL_RUN_THRESHOLD)
                smallStarts = sStarts
                smallStops = sStops
            }
            val insertIdx = findInsertionIndex(sStarts, sStops, smallCount, startMs, stopMs)
            if (insertIdx < smallCount) {
                System.arraycopy(sStarts, insertIdx, sStarts, insertIdx + 1, smallCount - insertIdx)
                System.arraycopy(sStops, insertIdx, sStops, insertIdx + 1, smallCount - insertIdx)
            }
            sStarts[insertIdx] = startMs
            sStops[insertIdx] = stopMs
            smallCount++
            if (span > smallMaxSpanMs) smallMaxSpanMs = span
            if (smallCount == SMALL_RUN_THRESHOLD) {
                promoteSmallRun(sStarts, sStops)
            }
        }

        private fun promoteSmallRun(
            sStarts: LongArray,
            sStops: LongArray,
        ) {
            var carry =
                SortedRun(
                    starts = sStarts.copyOf(smallCount),
                    stops = sStops.copyOf(smallCount),
                    count = smallCount,
                    maxSpanMs = smallMaxSpanMs,
                )
            smallCount = 0
            smallMaxSpanMs = 0L

            var existingRuns = runs
            if (existingRuns == null) {
                existingRuns = arrayOfNulls(INITIAL_RUN_SLOTS)
                existingRuns[0] = carry
                runs = existingRuns
                return
            }
            var level = 0
            while (level < existingRuns.size) {
                val occupant = existingRuns[level] ?: break
                existingRuns[level] = null
                carry = mergeSortedRuns(occupant, carry)
                level++
            }
            if (level == existingRuns.size) {
                val expanded = existingRuns.copyOf(level + 1)
                expanded[level] = carry
                runs = expanded
            } else {
                existingRuns[level] = carry
            }
        }

        private fun mergeSortedRuns(
            a: SortedRun,
            b: SortedRun,
        ): SortedRun {
            val total = a.count + b.count
            val mergedStarts = LongArray(total)
            val mergedStops = LongArray(total)
            var i = 0
            var j = 0
            var k = 0
            while (i < a.count && j < b.count) {
                if (comparePairs(a.starts[i], a.stops[i], b.starts[j], b.stops[j]) <= 0) {
                    mergedStarts[k] = a.starts[i]
                    mergedStops[k] = a.stops[i]
                    i++
                } else {
                    mergedStarts[k] = b.starts[j]
                    mergedStops[k] = b.stops[j]
                    j++
                }
                k++
            }
            if (i < a.count) {
                val remaining = a.count - i
                System.arraycopy(a.starts, i, mergedStarts, k, remaining)
                System.arraycopy(a.stops, i, mergedStops, k, remaining)
            } else if (j < b.count) {
                val remaining = b.count - j
                System.arraycopy(b.starts, j, mergedStarts, k, remaining)
                System.arraycopy(b.stops, j, mergedStops, k, remaining)
            }
            return SortedRun(
                starts = mergedStarts,
                stops = mergedStops,
                count = total,
                maxSpanMs = maxOf(a.maxSpanMs, b.maxSpanMs),
            )
        }

        @Suppress("LongParameterList")
        private fun hasMatchAscending(
            starts: LongArray,
            stops: LongArray,
            count: Int,
            maxSpanMs: Long,
            inStart: Long,
            inStop: Long,
            toleranceMs: Long,
            minIntervalSpanMs: Long,
        ): Boolean {
            if (count == 0) return false
            val minPossibleStart = computeMinPossibleStart(inStart, toleranceMs, maxSpanMs)
            val maxPossibleStart = computeMaxPossibleStart(inStop, toleranceMs)
            var idx = lowerBoundStartAscending(starts, count, minPossibleStart)
            while (idx < count && starts[idx] <= maxPossibleStart) {
                if (SemanticDeduplicator.isMatchRaw(
                        aStart = inStart,
                        aStop = inStop,
                        bStart = starts[idx],
                        bStop = stops[idx],
                        toleranceMs = toleranceMs,
                        minIntervalSpanMs = minIntervalSpanMs,
                    )
                ) {
                    return true
                }
                idx++
            }
            return false
        }

        @Suppress("LongParameterList")
        private fun hasMatchDescending(
            starts: LongArray,
            stops: LongArray,
            count: Int,
            maxSpanMs: Long,
            inStart: Long,
            inStop: Long,
            toleranceMs: Long,
            minIntervalSpanMs: Long,
        ): Boolean {
            if (count == 0) return false
            val minPossibleStart = computeMinPossibleStart(inStart, toleranceMs, maxSpanMs)
            val maxPossibleStart = computeMaxPossibleStart(inStop, toleranceMs)
            var idx = firstAtOrBelowStartDescending(starts, count, maxPossibleStart)
            while (idx < count && starts[idx] >= minPossibleStart) {
                if (SemanticDeduplicator.isMatchRaw(
                        aStart = inStart,
                        aStop = inStop,
                        bStart = starts[idx],
                        bStop = stops[idx],
                        toleranceMs = toleranceMs,
                        minIntervalSpanMs = minIntervalSpanMs,
                    )
                ) {
                    return true
                }
                idx++
            }
            return false
        }

        private fun lowerBoundStartAscending(
            starts: LongArray,
            count: Int,
            targetStart: Long,
        ): Int {
            var lo = 0
            var hi = count
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (starts[mid] < targetStart) {
                    lo = mid + 1
                } else {
                    hi = mid
                }
            }
            return lo
        }

        private fun firstAtOrBelowStartDescending(
            starts: LongArray,
            count: Int,
            targetStart: Long,
        ): Int {
            var lo = 0
            var hi = count
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (starts[mid] > targetStart) {
                    lo = mid + 1
                } else {
                    hi = mid
                }
            }
            return lo
        }

        private fun findInsertionIndex(
            starts: LongArray,
            stops: LongArray,
            count: Int,
            startMs: Long,
            stopMs: Long,
        ): Int {
            var lo = 0
            var hi = count
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (comparePairs(starts[mid], stops[mid], startMs, stopMs) < 0) {
                    lo = mid + 1
                } else {
                    hi = mid
                }
            }
            return lo
        }

        private fun comparePairs(
            aStart: Long,
            aStop: Long,
            bStart: Long,
            bStop: Long,
        ): Int =
            when {
                aStart < bStart -> -1
                aStart > bStart -> 1
                aStop < bStop -> -1
                aStop > bStop -> 1
                else -> 0
            }

        private fun computeMinPossibleStart(
            inStart: Long,
            toleranceMs: Long,
            maxSpanMs: Long,
        ): Long {
            val afterTol = if (inStart > toleranceMs) inStart - toleranceMs else return 0L
            return if (afterTol > maxSpanMs) afterTol - maxSpanMs else 0L
        }

        private fun computeMaxPossibleStart(
            inStop: Long,
            toleranceMs: Long,
        ): Long = if (Long.MAX_VALUE - inStop < toleranceMs) Long.MAX_VALUE else inStop + toleranceMs
    }

    private val primaryBuckets = HashMap<BucketKey, WindowBucket>()

    // Holds episode plays indexed by folded title ONLY for entries that lacked season/episode indices,
    // so an indexed incoming episode can still match an unindexed existing episode without colliding
    // with a different numbered episode sharing the same title (e.g. "Pilot" in S01E01 vs S02E01).
    private val unindexedTitleBuckets = HashMap<BucketKey, WindowBucket>()

    // Holds ALL episode plays (indexed and unindexed) by folded title so an unindexed incoming episode
    // can still match an existing indexed episode of the same show.
    private val allTitleBuckets = HashMap<BucketKey, WindowBucket>()

    var entryCount: Int = 0
        private set

    fun add(
        viewerKey: String,
        mediaKeys: SemanticPlayMediaKeys,
        window: SemanticPlayWindow,
    ) {
        val start = window.effectiveStartMs
        val stop = window.effectiveStopMs
        primaryBuckets
            .getOrPut(BucketKey(viewerKey, mediaKeys.primary)) { WindowBucket() }
            .add(start, stop)

        if (mediaKeys.hasEpisodeIndices) {
            mediaKeys.titleKey?.let { titleKey ->
                allTitleBuckets
                    .getOrPut(BucketKey(viewerKey, titleKey)) { WindowBucket() }
                    .add(start, stop)
            }
        } else if (mediaKeys.primary.episodeDiscriminator.startsWith("epTitle:")) {
            unindexedTitleBuckets
                .getOrPut(BucketKey(viewerKey, mediaKeys.primary)) { WindowBucket() }
                .add(start, stop)
            allTitleBuckets
                .getOrPut(BucketKey(viewerKey, mediaKeys.primary)) { WindowBucket() }
                .add(start, stop)
        }
        entryCount++
    }

    fun hasMatch(
        viewerKey: String,
        mediaKeys: SemanticPlayMediaKeys,
        window: SemanticPlayWindow,
    ): Boolean {
        val start = window.effectiveStartMs
        val stop = window.effectiveStopMs
        val effectiveTolerance = SemanticDeduplicator.effectiveToleranceFor(toleranceMs, mediaKeys.primary.isTrack)
        if (mediaKeys.hasEpisodeIndices) {
            if (primaryBuckets[BucketKey(viewerKey, mediaKeys.primary)]
                    ?.hasMatch(start, stop, effectiveTolerance, minIntervalSpanMs) == true
            ) {
                return true
            }
            val titleKey = mediaKeys.titleKey ?: return false
            return unindexedTitleBuckets[BucketKey(viewerKey, titleKey)]
                ?.hasMatch(start, stop, effectiveTolerance, minIntervalSpanMs) == true
        }
        if (mediaKeys.primary.episodeDiscriminator.startsWith("epTitle:")) {
            return allTitleBuckets[BucketKey(viewerKey, mediaKeys.primary)]
                ?.hasMatch(start, stop, effectiveTolerance, minIntervalSpanMs) == true
        }
        return primaryBuckets[BucketKey(viewerKey, mediaKeys.primary)]
            ?.hasMatch(start, stop, effectiveTolerance, minIntervalSpanMs) == true
    }

    /**
     * Checks whether [window] matches an existing entry for `(viewerKey, mediaKeys)`; if not,
     * records it in the index (for intra-import deduplication) and returns `false`.
     */
    fun checkAndRecord(
        viewerKey: String,
        mediaKeys: SemanticPlayMediaKeys,
        window: SemanticPlayWindow,
    ): Boolean {
        val start = window.effectiveStartMs
        val stop = window.effectiveStopMs
        val effectiveTolerance = SemanticDeduplicator.effectiveToleranceFor(toleranceMs, mediaKeys.primary.isTrack)
        val primaryKey = BucketKey(viewerKey, mediaKeys.primary)
        val existingPrimary = primaryBuckets[primaryKey]

        if (mediaKeys.hasEpisodeIndices) {
            if (existingPrimary?.hasMatch(start, stop, effectiveTolerance, minIntervalSpanMs) == true) {
                return true
            }
            val titleBucketKey = mediaKeys.titleKey?.let { BucketKey(viewerKey, it) }
            if (titleBucketKey != null &&
                unindexedTitleBuckets[titleBucketKey]?.hasMatch(start, stop, effectiveTolerance, minIntervalSpanMs) == true
            ) {
                return true
            }
            (existingPrimary ?: WindowBucket().also { primaryBuckets[primaryKey] = it }).add(start, stop)
            if (titleBucketKey != null) {
                allTitleBuckets.getOrPut(titleBucketKey) { WindowBucket() }.add(start, stop)
            }
            entryCount++
            return false
        }

        if (mediaKeys.primary.episodeDiscriminator.startsWith("epTitle:")) {
            val existingAll = allTitleBuckets[primaryKey]
            if (existingAll?.hasMatch(start, stop, effectiveTolerance, minIntervalSpanMs) == true) {
                return true
            }
            (existingPrimary ?: WindowBucket().also { primaryBuckets[primaryKey] = it }).add(start, stop)
            unindexedTitleBuckets.getOrPut(primaryKey) { WindowBucket() }.add(start, stop)
            (existingAll ?: WindowBucket().also { allTitleBuckets[primaryKey] = it }).add(start, stop)
            entryCount++
            return false
        }

        if (existingPrimary?.hasMatch(start, stop, effectiveTolerance, minIntervalSpanMs) == true) {
            return true
        }
        (existingPrimary ?: WindowBucket().also { primaryBuckets[primaryKey] = it }).add(start, stop)
        entryCount++
        return false
    }
}
