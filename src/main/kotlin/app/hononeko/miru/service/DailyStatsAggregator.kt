package app.hononeko.miru.service

import app.hononeko.miru.http.DailyMediaPlayDto
import app.hononeko.miru.http.DailyPlayStatDto
import app.hononeko.miru.http.DailyUserPlayDto
import app.hononeko.miru.persistence.model.DailyMediaPlayRow
import app.hononeko.miru.persistence.model.DailyUserRollupBucket
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.normalizeShowTitle
import app.hononeko.miru.persistence.repository.rollupUtcDay
import java.time.LocalDate

private const val DAILY_MEDIA_LIMIT = 10

/**
 * Accumulates short-range (`7d`/`30d`/`90d`) per-day media tooltips from plays streamed in
 * `(stopped_at_ms ASC, id ASC)` order so the latest play (and latest play with a non-blank thumb)
 * deterministically supplies representative title and ratingKey.
 */
internal class DailyMediaAccumulator(
    private val canonicalUserIdFor: (String) -> String,
) {
    private val mediaByDay = HashMap<Long, HashMap<String, DailyMediaBucket>>()

    fun record(row: DailyMediaPlayRow) {
        val epochDay = rollupUtcDay(row.stoppedAtMs)
        val mediaMap = mediaByDay.getOrPut(epochDay) { HashMap() }
        val isEpisode = row.mediaType.equals("episode", ignoreCase = true)
        val displayTitle = if (isEpisode) normalizeShowTitle(row.grandparentTitle, row.title) else row.title
        val mediaKey =
            if (isEpisode) {
                "show:${displayTitle.lowercase()}"
            } else {
                "${row.mediaType.lowercase()}:${row.ratingKey}"
            }

        val mediaBucket =
            mediaMap.getOrPut(mediaKey) {
                DailyMediaBucket(
                    isEpisode = isEpisode,
                    mediaType = if (isEpisode) "show" else row.mediaType.lowercase(),
                    lastRatingKey = row.ratingKey,
                    lastTitle = displayTitle,
                )
            }
        val duration = row.watchedDurationSec.toLong()
        mediaBucket.playCount++
        mediaBucket.watchDurationSec += duration
        mediaBucket.lastRatingKey = row.ratingKey
        mediaBucket.lastTitle = displayTitle
        if (!row.thumbPath.isNullOrBlank()) {
            mediaBucket.latestThumbRatingKey = row.ratingKey
        }
        val viewerId = canonicalUserIdFor(row.userId)
        mediaBucket.userStats.getOrPut(viewerId) { CountDuration() }.add(duration)
    }

    fun buildForDay(
        epochDay: Long,
        usersById: Map<String, UserRecord>,
        metric: AnalyticsMetric,
    ): List<DailyMediaPlayDto> {
        val mediaBuckets = mediaByDay[epochDay] ?: return emptyList()
        return mediaBuckets.values
            .map { bucket ->
                val resolvedRatingKey =
                    if (bucket.isEpisode) {
                        bucket.latestThumbRatingKey ?: bucket.lastRatingKey
                    } else {
                        bucket.lastRatingKey
                    }
                val viewers =
                    bucket.userStats.entries
                        .map { (userId, stats) ->
                            Triple(resolveViewerLabel(usersById, userId), stats.playCount, stats.watchDurationSec)
                        }.sortedWith(viewerComparator(metric))
                        .map { it.first }
                        .distinct()
                DailyMediaPlayDto(
                    ratingKey = resolvedRatingKey,
                    mediaType = bucket.mediaType,
                    title = bucket.lastTitle,
                    playCount = bucket.playCount,
                    watchDurationSec = bucket.watchDurationSec,
                    users = viewers,
                )
            }.sortedWith(dailyMediaComparator(metric))
            .take(DAILY_MEDIA_LIMIT)
    }

    private class DailyMediaBucket(
        val isEpisode: Boolean,
        val mediaType: String,
        var lastRatingKey: String,
        var lastTitle: String,
    ) {
        var latestThumbRatingKey: String? = null
        var playCount: Long = 0L
        var watchDurationSec: Long = 0L
        val userStats: HashMap<String, CountDuration> = HashMap()
    }
}

internal fun buildDailyPlayStatsFromRollup(
    dailyBuckets: List<DailyUserRollupBucket>,
    usersById: Map<String, UserRecord>,
    metric: AnalyticsMetric,
    canonicalUserIdFor: (String) -> String = { it },
    fixedCanonicalUserId: String? = null,
    dailyMedia: DailyMediaAccumulator? = null,
): List<DailyPlayStatDto> {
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
            DailyPlayStatDto(
                date = date,
                playCount = totals.playCount,
                watchDurationSec = totals.watchDurationSec,
                media = dailyMedia?.buildForDay(epochDay, usersById, metric).orEmpty(),
                users =
                    listOf(
                        DailyUserPlayDto(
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

    val estimatedDays = (dailyBuckets.size / 4).coerceAtLeast(16)
    val dayTotals = HashMap<Long, CountDuration>(estimatedDays)
    val dayUsers = HashMap<Long, HashMap<String, CountDuration>>(estimatedDays)
    for (bucket in dailyBuckets) {
        dayTotals.getOrPut(bucket.utcDay) { CountDuration() }.add(bucket.playCount, bucket.watchDurationSec)
        val viewerId = bucket.userId?.let(canonicalUserIdFor)
        if (viewerId != null) {
            dayUsers
                .getOrPut(bucket.utcDay) { HashMap() }
                .getOrPut(viewerId) { CountDuration() }
                .add(bucket.playCount, bucket.watchDurationSec)
        }
    }

    val sortKeyByUserId =
        HashMap<String, String>(usersById.size * 2).apply {
            for ((uid, user) in usersById) {
                put(uid, (user.shownName ?: user.username).lowercase())
            }
        }
    val userComparator = dailyUserComparator(metric, sortKeyByUserId)

    return dayTotals.keys.sorted().map { epochDay ->
        val totals = dayTotals.getValue(epochDay)
        val date = LocalDate.ofEpochDay(epochDay).toString()
        DailyPlayStatDto(
            date = date,
            playCount = totals.playCount,
            watchDurationSec = totals.watchDurationSec,
            media = dailyMedia?.buildForDay(epochDay, usersById, metric).orEmpty(),
            users = buildDailyUsers(dayUsers[epochDay].orEmpty(), usersById, userComparator),
        )
    }
}

private fun buildDailyUsers(
    userBuckets: Map<String, CountDuration>,
    usersById: Map<String, UserRecord>,
    comparator: Comparator<DailyUserPlayDto>,
): List<DailyUserPlayDto> =
    userBuckets.entries
        .map { (userId, stats) ->
            val user = usersById[userId]
            DailyUserPlayDto(
                userId = userId,
                username = user?.username ?: userId,
                displayName = user?.shownName,
                deactivated = user?.isDeactivated == true,
                playCount = stats.playCount,
                watchDurationSec = stats.watchDurationSec,
            )
        }.sortedWith(comparator)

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

private fun dailyMediaComparator(metric: AnalyticsMetric): Comparator<DailyMediaPlayDto> =
    when (metric) {
        AnalyticsMetric.PLAYS ->
            compareByDescending<DailyMediaPlayDto> { it.playCount }
                .thenByDescending { it.watchDurationSec }
                .thenBy { it.title.lowercase() }
        AnalyticsMetric.DURATION ->
            compareByDescending<DailyMediaPlayDto> { it.watchDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { it.title.lowercase() }
    }

private fun dailyUserComparator(
    metric: AnalyticsMetric,
    sortKeyByUserId: Map<String, String>,
): Comparator<DailyUserPlayDto> =
    when (metric) {
        AnalyticsMetric.PLAYS ->
            compareByDescending<DailyUserPlayDto> { it.playCount }
                .thenByDescending { it.watchDurationSec }
                .thenBy { sortKeyByUserId[it.userId] ?: (it.displayName ?: it.username).lowercase() }
        AnalyticsMetric.DURATION ->
            compareByDescending<DailyUserPlayDto> { it.watchDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { sortKeyByUserId[it.userId] ?: (it.displayName ?: it.username).lowercase() }
    }

private fun resolveViewerLabel(
    usersById: Map<String, UserRecord>,
    userId: String,
): String {
    val user = usersById[userId]
    return user?.shownName ?: user?.username ?: userId
}
