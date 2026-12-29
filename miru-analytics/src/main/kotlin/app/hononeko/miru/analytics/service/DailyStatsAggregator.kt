package app.hononeko.miru.analytics.service

import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.analytics.cache.CachedStatsPlan
import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsCacheKey
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.normalizeLiveTvChannelTitle
import app.hononeko.miru.domain.normalizeShowTitle
import app.hononeko.miru.domain.normalizeTrackKey
import app.hononeko.miru.persistence.model.DailyMediaBucketRow
import app.hononeko.miru.persistence.model.DailyMediaPlayRow
import app.hononeko.miru.persistence.model.DailyUserRollupBucket
import app.hononeko.miru.persistence.model.MovieTargetLookup
import app.hononeko.miru.persistence.model.ShowTargetLookup
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.identity.ResolvedViewer
import app.hononeko.miru.identity.ViewerIdentityResolver
import app.hononeko.miru.identity.ViewerIdentityResolver.withShownName
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TreeMap

private const val DAILY_MEDIA_LIMIT = 10
private const val DENSE_DAY_SPAN_LIMIT = 20_000
private const val LINEAR_DAY_USER_THRESHOLD = 32
private const val DAYS_PER_WEEK = 7L
private const val EPOCH_THURSDAY_TO_MONDAY_OFFSET = 3L
private const val MONTHS_PER_YEAR = 12

/**
 * Accumulates short-range (`7d`/`30d`/`90d`) per-day media tooltips and local-day play totals from plays
 * in any order, choosing the play with the highest `(stoppedAtMs, id)` (and highest `(stoppedAtMs, id)`
 * with a non-blank thumb) as the deterministic representative title and ratingKey.
 */
class DailyMediaAccumulator(
    private val canonicalUserIdFor: (String) -> String,
    private val zone: ZoneId = ZoneOffset.UTC,
) {
    private val mediaByDay = HashMap<Long, HashMap<String, DailyMediaBucket>>()
    private val totalsByDayUser = HashMap<Pair<Long, String>, CountDuration>()

    fun record(row: DailyMediaPlayRow) {
        recordEntry(
            userId = row.userId,
            mediaType = row.mediaType,
            ratingKey = row.ratingKey,
            title = row.title,
            grandparentTitle = row.grandparentTitle,
            thumbPath = row.thumbPath,
            playCount = 1L,
            watchDurationSec = row.watchedDurationSec.toLong(),
            stoppedAtMs = row.stoppedAtMs,
            serverId = row.serverId,
            id = row.id,
        )
    }

    fun recordBucket(bucket: DailyMediaBucketRow) {
        if (bucket.playCount <= 0L) return
        recordEntry(
            userId = bucket.userId,
            mediaType = bucket.mediaType,
            ratingKey = bucket.ratingKey,
            title = bucket.title,
            grandparentTitle = bucket.grandparentTitle,
            thumbPath = bucket.thumbPath,
            playCount = bucket.playCount,
            watchDurationSec = bucket.watchDurationSec,
            stoppedAtMs = bucket.maxStoppedAtMs,
            serverId = bucket.serverId,
            id = bucket.maxId,
        )
    }

    private fun recordEntry(
        userId: String,
        mediaType: String,
        ratingKey: String,
        title: String,
        grandparentTitle: String?,
        thumbPath: String?,
        playCount: Long,
        watchDurationSec: Long,
        stoppedAtMs: Long,
        serverId: String?,
        id: String,
    ) {
        val epochDay = localEpochDay(stoppedAtMs, zone)
        totalsByDayUser.getOrPut(epochDay to userId) { CountDuration() }.add(playCount, watchDurationSec)
        val mediaMap = mediaByDay.getOrPut(epochDay) { HashMap() }
        val isEpisode = mediaType.equals("episode", ignoreCase = true)
        val isTrack = MediaPlaybackSemantics.isTrack(mediaType)
        val isLiveTv = MediaPlaybackSemantics.isLiveTv(mediaType)
        val artist = if (isTrack) grandparentTitle?.trim()?.takeIf { it.isNotEmpty() } else null
        val displayTitle =
            when {
                isEpisode -> normalizeShowTitle(grandparentTitle, title)
                isLiveTv -> normalizeLiveTvChannelTitle(grandparentTitle, title)
                else -> title
            }
        val mediaKey =
            when {
                isEpisode -> "show:${displayTitle.lowercase()}"
                isTrack -> "track:${normalizeTrackKey(artist, title)}"
                isLiveTv -> "live_tv:${displayTitle.lowercase()}"
                else -> "${mediaType.lowercase()}:$serverId:$ratingKey"
            }

        val mediaBucket =
            mediaMap.getOrPut(mediaKey) {
                DailyMediaBucket(
                    isEpisode = isEpisode,
                    mediaType = if (isEpisode) "show" else mediaType.lowercase(),
                    lastRatingKey = ratingKey,
                    lastServerId = serverId,
                    lastTitle = displayTitle,
                    lastGrandparentTitle = artist,
                    lastStoppedAtMs = stoppedAtMs,
                    lastId = id,
                )
            }
        mediaBucket.playCount += playCount
        mediaBucket.watchDurationSec += watchDurationSec
        if (isLaterOrEqualPlay(stoppedAtMs, id, mediaBucket.lastStoppedAtMs, mediaBucket.lastId)) {
            mediaBucket.lastStoppedAtMs = stoppedAtMs
            mediaBucket.lastId = id
            mediaBucket.lastRatingKey = ratingKey
            mediaBucket.lastServerId = serverId
            mediaBucket.lastTitle = displayTitle
            if (artist != null) {
                mediaBucket.lastGrandparentTitle = artist
            }
        } else if (artist != null && mediaBucket.lastGrandparentTitle == null) {
            mediaBucket.lastGrandparentTitle = artist
        }
        if (
            !thumbPath.isNullOrBlank() &&
            isLaterOrEqualPlay(stoppedAtMs, id, mediaBucket.latestThumbStoppedAtMs, mediaBucket.latestThumbId)
        ) {
            mediaBucket.latestThumbStoppedAtMs = stoppedAtMs
            mediaBucket.latestThumbId = id
            mediaBucket.latestThumbRatingKey = ratingKey
            mediaBucket.latestThumbServerId = serverId
        }
        val viewerId = canonicalUserIdFor(userId)
        mediaBucket.userStats.getOrPut(viewerId) { CountDuration() }.add(playCount, watchDurationSec)
    }

    private fun isLaterOrEqualPlay(
        candidateStoppedAtMs: Long,
        candidateId: String,
        currentStoppedAtMs: Long,
        currentId: String,
    ): Boolean =
        when {
            candidateStoppedAtMs != currentStoppedAtMs -> candidateStoppedAtMs > currentStoppedAtMs
            candidateId.isEmpty() && currentId.isEmpty() -> true
            else -> candidateId >= currentId
        }

    /** Returns local-calendar-day playback buckets matching the accumulated plays in [zone]. */
    fun toDailyUserRollupBuckets(includePerDayUsers: Boolean): List<DailyUserRollupBucket> {
        if (includePerDayUsers) {
            return totalsByDayUser.entries.map { (key, totals) ->
                DailyUserRollupBucket(
                    utcDay = key.first,
                    userId = key.second,
                    playCount = totals.playCount,
                    watchDurationSec = totals.watchDurationSec,
                )
            }
        }
        val byDay = HashMap<Long, CountDuration>()
        for ((key, totals) in totalsByDayUser) {
            byDay.getOrPut(key.first) { CountDuration() }.add(totals.playCount, totals.watchDurationSec)
        }
        return byDay.entries.map { (epochDay, totals) ->
            DailyUserRollupBucket(
                utcDay = epochDay,
                userId = null,
                playCount = totals.playCount,
                watchDurationSec = totals.watchDurationSec,
            )
        }
    }

    /** Resolves live show and movie targets for the top daily media buckets across all accumulated days. */
    internal suspend fun resolveLiveTargets(
        scopeSupport: AnalyticsScopeSupport,
        metric: AnalyticsMetric,
        fallbackServerId: String? = null,
    ) {
        val showLookups = LinkedHashSet<ShowTargetLookup>()
        val movieLookups = LinkedHashSet<MovieTargetLookup>()
        val topBuckets = collectLiveTargetLookups(metric, fallbackServerId, showLookups, movieLookups)
        val showTargets = scopeSupport.resolveLiveShowTargets(showLookups, scopeServerId = fallbackServerId)
        val movieTargets = scopeSupport.resolveLiveMovieTargets(movieLookups, scopeServerId = fallbackServerId)
        applyResolvedLiveTargets(topBuckets, fallbackServerId, showTargets, movieTargets)
    }

    /** Collects live show and movie target lookups for the top daily media buckets so callers can batch them with top media. */
    internal fun collectLiveTargetLookups(
        metric: AnalyticsMetric,
        fallbackServerId: String?,
        showLookups: MutableSet<ShowTargetLookup>,
        movieLookups: MutableSet<MovieTargetLookup>,
    ): List<DailyMediaBucket> {
        val topBuckets = ArrayList<DailyMediaBucket>()
        for (mediaBuckets in mediaByDay.values) {
            mediaBuckets.values
                .sortedWith(bucketComparator(metric))
                .take(DAILY_MEDIA_LIMIT)
                .forEach { bucket ->
                    topBuckets += bucket
                    val (sid, rk) = bucket.resolveKey(fallbackServerId)
                    when {
                        bucket.isEpisode || bucket.mediaType.equals("show", ignoreCase = true) ->
                            showLookups += ShowTargetLookup(sid, rk, bucket.lastTitle)
                        bucket.mediaType.equals("movie", ignoreCase = true) ->
                            movieLookups += MovieTargetLookup(sid, rk, bucket.lastTitle)
                    }
                }
        }
        return topBuckets
    }

    /** Applies pre-resolved live show and movie targets to [topBuckets]. */
    internal fun applyResolvedLiveTargets(
        topBuckets: List<DailyMediaBucket>,
        fallbackServerId: String?,
        showTargets: Map<ShowTargetLookup, app.hononeko.miru.persistence.model.ResolvedMediaTarget>,
        movieTargets: Map<MovieTargetLookup, app.hononeko.miru.persistence.model.ResolvedMediaTarget>,
    ) {
        for (bucket in topBuckets) {
            val (sid, rk) = bucket.resolveKey(fallbackServerId)
            val resolved =
                when {
                    bucket.isEpisode || bucket.mediaType.equals("show", ignoreCase = true) ->
                        showTargets[ShowTargetLookup(sid, rk, bucket.lastTitle)]
                    bucket.mediaType.equals("movie", ignoreCase = true) ->
                        movieTargets[MovieTargetLookup(sid, rk, bucket.lastTitle)]
                    else -> null
                }
            if (resolved != null) {
                bucket.resolvedServerId = resolved.serverId
                bucket.resolvedRatingKey = resolved.ratingKey
            }
        }
    }

    /** Collects the resolved `(serverId, ratingKey)` pairs of the top daily media items across all accumulated days. */
    fun collectAvailabilityKeys(
        metric: AnalyticsMetric,
        fallbackServerId: String? = null,
        target: MutableSet<Pair<String?, String>>,
    ) {
        for (mediaBuckets in mediaByDay.values) {
            mediaBuckets.values
                .sortedWith(bucketComparator(metric))
                .take(DAILY_MEDIA_LIMIT)
                .forEach { bucket ->
                    if (MediaPlaybackSemantics.tracksCanonicalMediaEntity(bucket.mediaType)) {
                        val (sid, rk) = bucket.resolveKey(fallbackServerId)
                        target += sid to rk
                    }
                }
        }
    }

    fun buildForDay(
        epochDay: Long,
        usersById: Map<String, UserRecord>,
        metric: AnalyticsMetric,
        availability: Map<Pair<String?, String>, Boolean> = emptyMap(),
        fallbackServerId: String? = null,
        excludedUserIds: Set<String> = emptySet(),
    ): List<DailyMediaPlay> {
        val mediaBuckets = mediaByDay[epochDay] ?: return emptyList()
        return mediaBuckets.values
            .sortedWith(bucketComparator(metric))
            .take(DAILY_MEDIA_LIMIT)
            .map { bucket ->
                val (resolvedServerId, resolvedRatingKey) = bucket.resolveKey(fallbackServerId)
                val viewers =
                    bucket.userStats.entries
                        .asSequence()
                        .filter { (userId, _) -> userId !in excludedUserIds }
                        .map { (userId, stats) ->
                            Triple(resolveViewerLabel(usersById, userId), stats.playCount, stats.watchDurationSec)
                        }.sortedWith(viewerComparator(metric))
                        .map { it.first }
                        .distinct()
                        .toList()
                DailyMediaPlay(
                    ratingKey = resolvedRatingKey,
                    mediaType = bucket.mediaType,
                    title = bucket.lastTitle,
                    grandparentTitle = bucket.lastGrandparentTitle,
                    playCount = bucket.playCount,
                    watchDurationSec = bucket.watchDurationSec,
                    users = viewers,
                    mediaAvailable =
                        if (MediaPlaybackSemantics.tracksCanonicalMediaEntity(bucket.mediaType)) {
                            availability[resolvedServerId to resolvedRatingKey]
                        } else {
                            null
                        },
                    serverId = resolvedServerId,
                )
            }
    }

    private fun bucketComparator(metric: AnalyticsMetric): Comparator<DailyMediaBucket> =
        when (metric) {
            AnalyticsMetric.PLAYS ->
                compareByDescending<DailyMediaBucket> { it.playCount }
                    .thenByDescending { it.watchDurationSec }
                    .thenBy { it.lastTitle.lowercase() }
            AnalyticsMetric.DURATION ->
                compareByDescending<DailyMediaBucket> { it.watchDurationSec }
                    .thenByDescending { it.playCount }
                    .thenBy { it.lastTitle.lowercase() }
        }

    internal class DailyMediaBucket(
        val isEpisode: Boolean,
        val mediaType: String,
        var lastRatingKey: String,
        var lastServerId: String?,
        var lastTitle: String,
        var lastGrandparentTitle: String? = null,
        var lastStoppedAtMs: Long = Long.MIN_VALUE,
        var lastId: String = "",
    ) {
        var latestThumbRatingKey: String? = null
        var latestThumbServerId: String? = null
        var latestThumbStoppedAtMs: Long = Long.MIN_VALUE
        var latestThumbId: String = ""
        var resolvedServerId: String? = null
        var resolvedRatingKey: String? = null
        var playCount: Long = 0L
        var watchDurationSec: Long = 0L
        val userStats: HashMap<String, CountDuration> = HashMap()

        fun resolveKey(fallbackServerId: String?): Pair<String?, String> {
            val resolvedKey = resolvedRatingKey
            if (resolvedKey != null) {
                return (resolvedServerId ?: fallbackServerId) to resolvedKey
            }
            val thumbKey = latestThumbRatingKey
            return if (isEpisode && thumbKey != null) {
                (latestThumbServerId ?: lastServerId ?: fallbackServerId) to thumbKey
            } else {
                (lastServerId ?: fallbackServerId) to lastRatingKey
            }
        }
    }
}

fun buildDailyPlayStatsFromRollup(
    dailyBuckets: List<DailyUserRollupBucket>,
    usersById: Map<String, UserRecord>,
    metric: AnalyticsMetric,
    canonicalUserIdFor: (String) -> String = { it },
    fixedCanonicalUserId: String? = null,
    dailyMedia: DailyMediaAccumulator? = null,
    mediaAvailability: Map<Pair<String?, String>, Boolean> = emptyMap(),
    fallbackServerId: String? = null,
    excludedRawUserIds: Set<String> = emptySet(),
): List<DailyPlayStat> {
    if (dailyBuckets.isEmpty()) return emptyList()

    if (fixedCanonicalUserId != null) {
        val user = usersById[fixedCanonicalUserId]
        val username = user?.username ?: fixedCanonicalUserId
        val displayName = user?.shownName
        val deactivated = user?.isDeactivated == true
        val dayTotals = HashMap<Long, CountDuration>(dailyBuckets.size)
        for (bucket in dailyBuckets) {
            dayTotals.getOrPut(bucket.utcDay) { CountDuration() }.add(bucket.playCount, bucket.watchDurationSec)
        }
        return dayTotals.keys.sorted().map { epochDay ->
            val totals = dayTotals.getValue(epochDay)
            val date = LocalDate.ofEpochDay(epochDay).toString()
            DailyPlayStat(
                date = date,
                playCount = totals.playCount,
                watchDurationSec = totals.watchDurationSec,
                media = dailyMedia?.buildForDay(epochDay, usersById, metric, mediaAvailability, fallbackServerId).orEmpty(),
                users =
                    listOf(
                        DailyUserPlay(
                            userId = fixedCanonicalUserId,
                            username = username,
                            displayName = displayName,
                            deactivated = deactivated,
                            playCount = totals.playCount,
                            watchDurationSec = totals.watchDurationSec,
                        ),
                    ),
            )
        }
    }

    val viewerTable = DailyViewerTable(usersById, canonicalUserIdFor)
    var minDay = Long.MAX_VALUE
    var maxDay = Long.MIN_VALUE
    for (bucket in dailyBuckets) {
        if (bucket.utcDay < minDay) minDay = bucket.utcDay
        if (bucket.utcDay > maxDay) maxDay = bucket.utcDay
    }
    val span = maxDay - minDay
    if (span in 0L until DENSE_DAY_SPAN_LIMIT.toLong()) {
        val slots = arrayOfNulls<DaySlot>(span.toInt() + 1)
        var activeDays = 0
        for (bucket in dailyBuckets) {
            val offset = (bucket.utcDay - minDay).toInt()
            var slot = slots[offset]
            if (slot == null) {
                slot = DaySlot()
                slots[offset] = slot
                activeDays++
            }
            val viewerIdx =
                bucket.userId
                    ?.takeUnless { it in excludedRawUserIds }
                    ?.let { viewerTable.indexFor(it) }
                    ?: -1
            slot.add(viewerIdx, bucket.playCount, bucket.watchDurationSec)
        }
        val result = ArrayList<DailyPlayStat>(activeDays)
        for (offset in slots.indices) {
            val slot = slots[offset] ?: continue
            val epochDay = minDay + offset
            result +=
                DailyPlayStat(
                    date = LocalDate.ofEpochDay(epochDay).toString(),
                    playCount = slot.playCount,
                    watchDurationSec = slot.watchDurationSec,
                    media =
                        dailyMedia
                            ?.buildForDay(epochDay, usersById, metric, mediaAvailability, fallbackServerId, excludedRawUserIds)
                            .orEmpty(),
                    users = slot.buildUsers(viewerTable, metric),
                )
        }
        return result
    }

    val slotsByDay = TreeMap<Long, DaySlot>()
    for (bucket in dailyBuckets) {
        val slot = slotsByDay.getOrPut(bucket.utcDay) { DaySlot() }
        val viewerIdx =
            bucket.userId
                ?.takeUnless { it in excludedRawUserIds }
                ?.let { viewerTable.indexFor(it) }
                ?: -1
        slot.add(viewerIdx, bucket.playCount, bucket.watchDurationSec)
    }
    return slotsByDay.entries.map { (epochDay, slot) ->
        DailyPlayStat(
            date = LocalDate.ofEpochDay(epochDay).toString(),
            playCount = slot.playCount,
            watchDurationSec = slot.watchDurationSec,
            media =
                dailyMedia
                    ?.buildForDay(epochDay, usersById, metric, mediaAvailability, fallbackServerId, excludedRawUserIds)
                    .orEmpty(),
            users = slot.buildUsers(viewerTable, metric),
        )
    }
}

/**
 * Aggregates daily playback buckets into coarse ISO-week (Monday–Sunday) or calendar-month buckets
 * with omitted per-bucket `users` and `media` breakdowns, keeping long-range responses compact.
 */
internal fun buildCoarsePlayStatsFromRollup(
    dailyBuckets: List<DailyUserRollupBucket>,
    granularity: StatsGranularity,
): List<DailyPlayStat> {
    if (dailyBuckets.isEmpty()) return emptyList()
    return when (granularity) {
        StatsGranularity.WEEK -> {
            val byWeek = TreeMap<Long, CountDuration>()
            for (bucket in dailyBuckets) {
                val weekStartEpochDay =
                    bucket.utcDay - Math.floorMod(bucket.utcDay + EPOCH_THURSDAY_TO_MONDAY_OFFSET, DAYS_PER_WEEK)
                byWeek.getOrPut(weekStartEpochDay) { CountDuration() }.add(bucket.playCount, bucket.watchDurationSec)
            }
            byWeek.entries.map { (weekStartEpochDay, totals) ->
                DailyPlayStat(
                    date = LocalDate.ofEpochDay(weekStartEpochDay).toString(),
                    endDate = LocalDate.ofEpochDay(weekStartEpochDay + DAYS_PER_WEEK - 1L).toString(),
                    playCount = totals.playCount,
                    watchDurationSec = totals.watchDurationSec,
                )
            }
        }
        StatsGranularity.MONTH -> {
            val byMonth = TreeMap<Int, CountDuration>()
            for (bucket in dailyBuckets) {
                val localDate = LocalDate.ofEpochDay(bucket.utcDay)
                val monthKey = localDate.year * MONTHS_PER_YEAR + (localDate.monthValue - 1)
                byMonth.getOrPut(monthKey) { CountDuration() }.add(bucket.playCount, bucket.watchDurationSec)
            }
            byMonth.entries.map { (monthKey, totals) ->
                val year = Math.floorDiv(monthKey, MONTHS_PER_YEAR)
                val month = Math.floorMod(monthKey, MONTHS_PER_YEAR) + 1
                val monthStart = LocalDate.of(year, month, 1)
                val monthEnd = monthStart.withDayOfMonth(monthStart.lengthOfMonth())
                DailyPlayStat(
                    date = monthStart.toString(),
                    endDate = monthEnd.toString(),
                    playCount = totals.playCount,
                    watchDurationSec = totals.watchDurationSec,
                )
            }
        }
        StatsGranularity.DAY -> error("buildCoarsePlayStatsFromRollup requires WEEK or MONTH granularity")
    }
}

/** Computes the peak single-day play count directly from daily buckets (unaffected by coarse response bucketing). */
internal fun computeMaxDailyPlays(dailyBuckets: List<DailyUserRollupBucket>): Int {
    if (dailyBuckets.isEmpty()) return 0
    val byDay = HashMap<Long, Long>(dailyBuckets.size)
    var maxPlays = 0L
    for (bucket in dailyBuckets) {
        val next = (byDay[bucket.utcDay] ?: 0L) + bucket.playCount
        byDay[bucket.utcDay] = next
        if (next > maxPlays) maxPlays = next
    }
    return maxPlays.toInt()
}

private class DailyViewerTable(
    private val usersById: Map<String, UserRecord>,
    private val canonicalUserIdFor: (String) -> String,
) {
    private val rawToIdx = HashMap<String, Int>(32)
    private val canonicalToIdx = HashMap<String, Int>(32)
    val userIds = ArrayList<String>(16)
    val usernames = ArrayList<String>(16)
    val displayNames = ArrayList<String?>(16)
    val deactivated = ArrayList<Boolean>(16)
    val sortKeys = ArrayList<String>(16)

    fun indexFor(rawUserId: String): Int =
        rawToIdx.getOrPut(rawUserId) {
            val canonical = canonicalUserIdFor(rawUserId)
            canonicalToIdx.getOrPut(canonical) {
                val idx = userIds.size
                val user = usersById[canonical]
                val username = user?.username ?: canonical
                val displayName = user?.shownName
                userIds += canonical
                usernames += username
                displayNames += displayName
                deactivated += (user?.isDeactivated == true)
                sortKeys += (displayName ?: username).lowercase()
                idx
            }
        }
}

private class DaySlot {
    var playCount: Long = 0L
    var watchDurationSec: Long = 0L
    var userCount: Int = 0
    var userIndices: IntArray = IntArray(4)
    var userPlays: LongArray = LongArray(4)
    var userDurations: LongArray = LongArray(4)
    // Stores 1-based slot positions indexed by dense viewerIdx once a day exceeds LINEAR_DAY_USER_THRESHOLD viewers.
    private var slotPosByViewer: IntArray? = null

    fun add(
        viewerIdx: Int,
        plays: Long,
        duration: Long,
    ) {
        playCount += plays
        watchDurationSec += duration
        if (viewerIdx < 0) return
        val existingPos = findPosition(viewerIdx)
        if (existingPos >= 0) {
            userPlays[existingPos] += plays
            userDurations[existingPos] += duration
            return
        }
        if (userCount == userIndices.size) {
            val newCap = userIndices.size * 2
            userIndices = userIndices.copyOf(newCap)
            userPlays = userPlays.copyOf(newCap)
            userDurations = userDurations.copyOf(newCap)
        }
        val pos = userCount++
        userIndices[pos] = viewerIdx
        userPlays[pos] = plays
        userDurations[pos] = duration
        val lookup = slotPosByViewer
        if (lookup != null) {
            recordSlotPosition(lookup, viewerIdx, pos)
        } else if (userCount > LINEAR_DAY_USER_THRESHOLD) {
            var maxIdx = viewerIdx
            for (i in 0 until userCount) {
                if (userIndices[i] > maxIdx) maxIdx = userIndices[i]
            }
            val newLookup = IntArray((maxIdx + 1).coerceAtLeast(userCount * 2))
            for (i in 0 until userCount) {
                newLookup[userIndices[i]] = i + 1
            }
            slotPosByViewer = newLookup
        }
    }

    private fun recordSlotPosition(
        current: IntArray,
        viewerIdx: Int,
        pos: Int,
    ) {
        val target =
            if (viewerIdx < current.size) {
                current
            } else {
                current.copyOf((viewerIdx + 1).coerceAtLeast(current.size * 2)).also { slotPosByViewer = it }
            }
        target[viewerIdx] = pos + 1
    }

    private fun findPosition(viewerIdx: Int): Int {
        val lookup = slotPosByViewer
        if (lookup != null) {
            return if (viewerIdx < lookup.size) lookup[viewerIdx] - 1 else -1
        }
        for (i in 0 until userCount) {
            if (userIndices[i] == viewerIdx) return i
        }
        return -1
    }

    fun buildUsers(
        table: DailyViewerTable,
        metric: AnalyticsMetric,
    ): List<DailyUserPlay> {
        if (userCount == 0) return emptyList()
        val sortKeys = table.sortKeys
        if (userCount <= LINEAR_DAY_USER_THRESHOLD) {
            for (i in 1 until userCount) {
                val idx = userIndices[i]
                val plays = userPlays[i]
                val dur = userDurations[i]
                val key = sortKeys[idx]
                var j = i - 1
                while (j >= 0 && isUserBefore(metric, plays, dur, key, userPlays[j], userDurations[j], sortKeys[userIndices[j]])) {
                    userIndices[j + 1] = userIndices[j]
                    userPlays[j + 1] = userPlays[j]
                    userDurations[j + 1] = userDurations[j]
                    j--
                }
                userIndices[j + 1] = idx
                userPlays[j + 1] = plays
                userDurations[j + 1] = dur
            }
            val result = ArrayList<DailyUserPlay>(userCount)
            for (i in 0 until userCount) {
                val idx = userIndices[i]
                result +=
                    DailyUserPlay(
                        userId = table.userIds[idx],
                        username = table.usernames[idx],
                        displayName = table.displayNames[idx],
                        deactivated = table.deactivated[idx],
                        playCount = userPlays[i],
                        watchDurationSec = userDurations[i],
                    )
            }
            return result
        }
        val order = Array(userCount) { it }
        order.sortWith { a, b ->
            compareUsers(
                metric = metric,
                playsA = userPlays[a],
                durA = userDurations[a],
                sortKeyA = sortKeys[userIndices[a]],
                playsB = userPlays[b],
                durB = userDurations[b],
                sortKeyB = sortKeys[userIndices[b]],
            )
        }
        val result = ArrayList<DailyUserPlay>(userCount)
        for (pos in order) {
            val idx = userIndices[pos]
            result +=
                DailyUserPlay(
                    userId = table.userIds[idx],
                    username = table.usernames[idx],
                    displayName = table.displayNames[idx],
                    deactivated = table.deactivated[idx],
                    playCount = userPlays[pos],
                    watchDurationSec = userDurations[pos],
                )
        }
        return result
    }
}

private fun isUserBefore(
    metric: AnalyticsMetric,
    playsA: Long,
    durA: Long,
    sortKeyA: String,
    playsB: Long,
    durB: Long,
    sortKeyB: String,
): Boolean = compareUsers(metric, playsA, durA, sortKeyA, playsB, durB, sortKeyB) < 0

private fun compareUsers(
    metric: AnalyticsMetric,
    playsA: Long,
    durA: Long,
    sortKeyA: String,
    playsB: Long,
    durB: Long,
    sortKeyB: String,
): Int {
    val primary =
        when (metric) {
            AnalyticsMetric.PLAYS -> playsB.compareTo(playsA)
            AnalyticsMetric.DURATION -> durB.compareTo(durA)
        }
    if (primary != 0) return primary
    val secondary =
        when (metric) {
            AnalyticsMetric.PLAYS -> durB.compareTo(durA)
            AnalyticsMetric.DURATION -> playsB.compareTo(playsA)
        }
    if (secondary != 0) return secondary
    return sortKeyA.compareTo(sortKeyB)
}

private fun viewerComparator(metric: AnalyticsMetric): Comparator<Triple<String, Long, Long>> =
    when (metric) {
        AnalyticsMetric.PLAYS ->
            compareByDescending<Triple<String, Long, Long>> { it.second }
                .thenByDescending { it.third }
                .thenBy { it.first.lowercase() }
        AnalyticsMetric.DURATION ->
            compareByDescending<Triple<String, Long, Long>> { it.third }
                .thenByDescending { it.second }
                .thenBy { it.first.lowercase() }
    }

private fun resolveViewerLabel(
    usersById: Map<String, UserRecord>,
    userId: String,
): String {
    val user = usersById[userId]
    return user?.shownName ?: user?.username ?: userId
}

internal class DailyMediaDeps(
    val analyticsQueryRepository: AnalyticsQueryRepository,
    val userRepository: UserRepository,
    val authAccountRepository: AuthAccountRepository?,
    val scopeSupport: AnalyticsScopeSupport,
    val transactionRunner: DatabaseTransactionRunner,
    val capabilitiesForServer: (suspend (String) -> MediaServerCapabilities)?,
)

internal fun buildOverviewDailyMediaPlan(
    deps: DailyMediaDeps,
    principal: MiruPrincipal,
    dateRaw: String?,
    metricRaw: String?,
    serverId: String?,
    tzRaw: String?,
): CachedStatsPlan<ZoneId, DailyMediaResult> =
    CachedStatsPlan(
        endpoint = StatsCacheEndpoint.OverviewDailyMedia.label,
        range = "1d",
        resolveKeyAndContext = { generation ->
            val localDate = parseIsoDate(dateRaw).bind()
            val metric = parseMetric(metricRaw).bind()
            val normalizedServerId = deps.scopeSupport.resolveServerId(serverId).bind()
            val effectiveZone = deps.scopeSupport.resolveCallerTimeZone(principal, tzRaw).bind() ?: ZoneOffset.UTC
            val key =
                StatsCacheKey(
                    generation = generation,
                    endpoint = StatsCacheEndpoint.OverviewDailyMedia,
                    serverId = normalizedServerId,
                    scopedUserIds = principal.scopedMediaUserIds(),
                    viewerId = null,
                    period = "1d",
                    metric = metric,
                    utcDay = localDate.toEpochDay(),
                    timeZoneId = normalizedTimeZoneId(effectiveZone),
                )
            key to effectiveZone
        },
        compute = { preloadedZone ->
            computeOverviewDailyMedia(
                deps = deps,
                principal = principal,
                dateRaw = dateRaw,
                metricRaw = metricRaw,
                serverId = serverId,
                tzRaw = tzRaw,
                preloadedZone = preloadedZone,
            )
        },
    )

internal fun buildUserDailyMediaPlan(
    deps: DailyMediaDeps,
    principal: MiruPrincipal,
    userId: String,
    dateRaw: String?,
    metricRaw: String?,
    serverId: String?,
    tzRaw: String?,
): CachedStatsPlan<Pair<ZoneId, ResolvedViewer>, DailyMediaResult> =
    CachedStatsPlan(
        endpoint = StatsCacheEndpoint.UserDailyMedia.label,
        range = "1d",
        resolveKeyAndContext = { generation ->
            val trimmedUserId =
                userId.trim().takeIf { it.isNotEmpty() }
                    ?: raise(MiruError.ValidationError("Invalid user id", mapOf("userId" to "Must not be blank")))
            val localDate = parseIsoDate(dateRaw).bind()
            val metric = parseMetric(metricRaw).bind()
            val normalizedServerId = deps.scopeSupport.resolveServerId(serverId).bind()
            val effectiveZone = deps.scopeSupport.resolveCallerTimeZone(principal, tzRaw).bind() ?: ZoneOffset.UTC
            val resolvedViewer = deps.scopeSupport.resolveViewer(principal, trimmedUserId, normalizedServerId).bind()
            val key =
                StatsCacheKey(
                    generation = generation,
                    endpoint = StatsCacheEndpoint.UserDailyMedia,
                    serverId = normalizedServerId,
                    scopedUserIds = resolvedViewer.targetMediaUserIds,
                    viewerId = resolvedViewer.canonicalId,
                    period = "1d",
                    metric = metric,
                    utcDay = localDate.toEpochDay(),
                    timeZoneId = normalizedTimeZoneId(effectiveZone),
                )
            key to (effectiveZone to resolvedViewer)
        },
        compute = { ctx ->
            computeUserDailyMedia(
                deps = deps,
                principal = principal,
                userId = userId,
                dateRaw = dateRaw,
                metricRaw = metricRaw,
                serverId = serverId,
                tzRaw = tzRaw,
                preloadedZone = ctx?.first,
                preloadedViewer = ctx?.second,
            )
        },
    )

private suspend fun computeOverviewDailyMedia(
    deps: DailyMediaDeps,
    principal: MiruPrincipal,
    dateRaw: String?,
    metricRaw: String?,
    serverId: String?,
    tzRaw: String?,
    preloadedZone: ZoneId?,
): Either<MiruError, DailyMediaResult> =
    either {
        val localDate = parseIsoDate(dateRaw).bind()
        val metric = parseMetric(metricRaw).bind()
        val normalizedServerId = deps.scopeSupport.resolveServerId(serverId).bind()
        val effectiveZone = preloadedZone ?: deps.scopeSupport.resolveCallerTimeZone(principal, tzRaw).bind() ?: ZoneOffset.UTC
        val timeZoneId = normalizedTimeZoneId(effectiveZone)
        val scopedUserIds = if (principal.isAdmin()) null else principal.linkedMediaUserIds
        if (scopedUserIds != null && scopedUserIds.isEmpty()) {
            return@either DailyMediaResult(date = localDate.toString(), timeZone = timeZoneId, metric = metric.code)
        }
        val (dayStartMs, dayEndMs) = localDayBoundsMs(localDate, effectiveZone)
        if (dayEndMs < dayStartMs) {
            return@either DailyMediaResult(date = localDate.toString(), timeZone = timeZoneId, metric = metric.code)
        }

        deps.transactionRunner
            .withReadTransaction("stats_overview_daily_media") {
                val buckets =
                    deps.analyticsQueryRepository
                        .listDailyMediaBucketsForWindow(
                            serverId = normalizedServerId,
                            userIds = scopedUserIds,
                            fromMs = dayStartMs,
                            toMs = dayEndMs,
                        ).bind()
                if (buckets.isEmpty()) {
                    return@withReadTransaction DailyMediaResult(
                        date = localDate.toString(),
                        timeZone = timeZoneId,
                        metric = metric.code,
                    )
                }
                val allLinks =
                    if (normalizedServerId == null && deps.authAccountRepository != null) {
                        deps.authAccountRepository.findAllMediaUserLinks().bind()
                    } else {
                        emptyMap()
                    }
                val canonicalUserIdFor: (String) -> String = { uid -> allLinks[uid] ?: uid }
                val acc = DailyMediaAccumulator(canonicalUserIdFor, effectiveZone)
                val rawActiveUserIds = HashSet<String>()
                for (bucket in buckets) {
                    acc.recordBucket(bucket)
                    rawActiveUserIds += bucket.userId
                }
                val excludedAnonymousRawUserIds =
                    findExcludedAnonymousRawUserIds(
                        rawActiveUserIds = rawActiveUserIds,
                        allLinks = allLinks,
                        userRepository = deps.userRepository,
                        capabilitiesForServer = deps.capabilitiesForServer,
                    )
                val realRawActiveUserIds =
                    if (excludedAnonymousRawUserIds.isEmpty()) {
                        rawActiveUserIds
                    } else {
                        rawActiveUserIds - excludedAnonymousRawUserIds
                    }
                val usersById =
                    ViewerIdentityResolver
                        .resolveOverviewViewerMap(
                            userRepository = deps.userRepository,
                            authAccountRepository = deps.authAccountRepository,
                            rawUserIds = realRawActiveUserIds,
                            serverId = normalizedServerId,
                            preloadedLinks = allLinks,
                        ).bind()
                val media =
                    resolveSingleDayMediaList(
                        acc = acc,
                        epochDay = localDate.toEpochDay(),
                        usersById = usersById,
                        metric = metric,
                        scopeSupport = deps.scopeSupport,
                        normalizedServerId = normalizedServerId,
                        excludedUserIds = excludedAnonymousRawUserIds,
                    )
                DailyMediaResult(
                    date = localDate.toString(),
                    timeZone = timeZoneId,
                    metric = metric.code,
                    media = media,
                )
            }.bind()
    }

private suspend fun computeUserDailyMedia(
    deps: DailyMediaDeps,
    principal: MiruPrincipal,
    userId: String,
    dateRaw: String?,
    metricRaw: String?,
    serverId: String?,
    tzRaw: String?,
    preloadedZone: ZoneId?,
    preloadedViewer: ResolvedViewer?,
): Either<MiruError, DailyMediaResult> =
    either {
        val trimmedUserId = userId.trim()
        ensure(trimmedUserId.isNotEmpty()) {
            MiruError.ValidationError("Invalid user id", mapOf("userId" to "Must not be blank"))
        }
        val localDate = parseIsoDate(dateRaw).bind()
        val metric = parseMetric(metricRaw).bind()
        val normalizedServerId = deps.scopeSupport.resolveServerId(serverId).bind()
        val effectiveZone = preloadedZone ?: deps.scopeSupport.resolveCallerTimeZone(principal, tzRaw).bind() ?: ZoneOffset.UTC
        val timeZoneId = normalizedTimeZoneId(effectiveZone)
        val resolved =
            preloadedViewer ?: deps.scopeSupport.resolveViewer(principal, trimmedUserId, normalizedServerId).bind()
        val (dayStartMs, dayEndMs) = localDayBoundsMs(localDate, effectiveZone)
        if (dayEndMs < dayStartMs) {
            return@either DailyMediaResult(date = localDate.toString(), timeZone = timeZoneId, metric = metric.code)
        }

        deps.transactionRunner
            .withReadTransaction("stats_user_daily_media") {
                val buckets =
                    deps.analyticsQueryRepository
                        .listDailyMediaBucketsForWindow(
                            serverId = normalizedServerId,
                            userIds = resolved.targetMediaUserIds,
                            fromMs = dayStartMs,
                            toMs = dayEndMs,
                        ).bind()
                if (buckets.isEmpty()) {
                    return@withReadTransaction DailyMediaResult(
                        date = localDate.toString(),
                        timeZone = timeZoneId,
                        metric = metric.code,
                    )
                }
                val acc = DailyMediaAccumulator({ resolved.canonicalId }, effectiveZone)
                buckets.forEach(acc::recordBucket)
                val canonicalViewerRecord =
                    resolved.primaryProfile
                        .copy(
                            id = resolved.canonicalId,
                            deactivatedAtMs = if (resolved.accountId != null) null else resolved.primaryProfile.deactivatedAtMs,
                        ).withShownName(resolved.primaryDisplayName)
                val media =
                    resolveSingleDayMediaList(
                        acc = acc,
                        epochDay = localDate.toEpochDay(),
                        usersById = mapOf(resolved.canonicalId to canonicalViewerRecord),
                        metric = metric,
                        scopeSupport = deps.scopeSupport,
                        normalizedServerId = normalizedServerId,
                        excludedUserIds = emptySet(),
                    )
                DailyMediaResult(
                    date = localDate.toString(),
                    timeZone = timeZoneId,
                    metric = metric.code,
                    media = media,
                )
            }.bind()
    }

private suspend fun resolveSingleDayMediaList(
    acc: DailyMediaAccumulator,
    epochDay: Long,
    usersById: Map<String, UserRecord>,
    metric: AnalyticsMetric,
    scopeSupport: AnalyticsScopeSupport,
    normalizedServerId: String?,
    excludedUserIds: Set<String>,
): List<DailyMediaPlay> {
    acc.resolveLiveTargets(scopeSupport = scopeSupport, metric = metric, fallbackServerId = normalizedServerId)
    val availabilityKeys = HashSet<Pair<String?, String>>()
    acc.collectAvailabilityKeys(metric = metric, fallbackServerId = normalizedServerId, target = availabilityKeys)
    val mediaAvailability = scopeSupport.resolveMediaAvailability(availabilityKeys)
    return acc.buildForDay(
        epochDay = epochDay,
        usersById = usersById,
        metric = metric,
        availability = mediaAvailability,
        fallbackServerId = normalizedServerId,
        excludedUserIds = excludedUserIds,
    )
}
