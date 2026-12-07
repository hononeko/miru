@file:Suppress("TooManyFunctions")

package app.hononeko.miru.analytics.rollup

import app.hononeko.miru.adapter.PlayerPlatformNormalizer
import app.hononeko.miru.persistence.model.EffectiveStreamDecision
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.classifyStreamDecision
import app.hononeko.miru.persistence.repository.playbackHistoryWithDimensions
import app.hononeko.miru.persistence.table.DailyPlaybackRollupsTable
import app.hononeko.miru.persistence.table.HistoryDeviceDimTable
import app.hononeko.miru.persistence.table.HistoryMediaDimTable
import app.hononeko.miru.persistence.table.HistoryStreamProfileDimTable
import app.hononeko.miru.persistence.table.MonthlyDecisionRollupsTable
import app.hononeko.miru.persistence.table.MonthlyDimensionRollupsTable
import app.hononeko.miru.persistence.table.MonthlyMediaRollupsTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import app.hononeko.miru.persistence.table.ServerMonthlyMediaRollupsTable
import app.hononeko.miru.persistence.table.StatsRollupStateTable
import app.hononeko.miru.persistence.table.YearlyMediaRollupsTable
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.castTo
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.core.sum
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.batchUpsert
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.roundToLong
import kotlin.math.sqrt

internal const val STATS_ROLLUP_VERSION = 6
internal const val STATS_ROLLUP_STATE_ID = 1
internal const val DEFAULT_WATCHED_THRESHOLD_PERCENT = 85
internal const val WATCH_RATIO_BP_MAX = 10_000L
internal const val EFFECTIVE_COMPLETIONS_OFFSET_BP = 1_000L
internal const val MAX_EFFECTIVE_COMPLETIONS_DIVISOR_BP = 8_500L
internal const val MOVIE_KEY_YEAR_SEPARATOR = '\u001F'
internal const val DIMENSION_PAIR_SEPARATOR = '\u001F'
internal const val MILLIS_PER_UTC_DAY = 86_400_000L
internal const val MONTHS_PER_YEAR = 12
internal const val ROLLUP_DIM_PLATFORM = "platform"
internal const val ROLLUP_DIM_CLIENT = "client"
internal const val ROLLUP_DIM_LIBRARY = "library"
internal const val ROLLUP_DIM_PLAYER_PLATFORM = "player_platform"
private const val COMPLETION_BP_SCALE = 100.0
private const val WATCH_RATIO_BP_SCALE = 10_000.0
private const val MILLIS_PER_SECOND_DOUBLE = 1_000.0
private const val MIN_WATCHED_THRESHOLD_PERCENT = 1
private const val MAX_WATCHED_THRESHOLD_PERCENT = 100
private const val BP_PER_PERCENT = 100L
private const val ROLLUP_UPSERT_BATCH_SIZE = 1_024
private const val REBUILD_STREAM_FETCH_SIZE = 5_000
internal const val REBUILD_FLUSH_THRESHOLD = 250_000

internal fun rollupUtcDay(stoppedAtMs: Long): Long = Math.floorDiv(stoppedAtMs, MILLIS_PER_UTC_DAY)

internal fun rollupUtcMonth(stoppedAtMs: Long): Int {
    val date = LocalDate.ofEpochDay(rollupUtcDay(stoppedAtMs))
    return date.year * MONTHS_PER_YEAR + (date.monthValue - 1)
}

internal fun rollupUtcYear(stoppedAtMs: Long): Int = LocalDate.ofEpochDay(rollupUtcDay(stoppedAtMs)).year

internal fun utcMonthStartMs(utcMonth: Int): Long {
    val year = Math.floorDiv(utcMonth, MONTHS_PER_YEAR)
    val month = Math.floorMod(utcMonth, MONTHS_PER_YEAR) + 1
    return LocalDate.of(year, month, 1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
}

internal fun utcMonthEndMs(utcMonth: Int): Long = utcMonthStartMs(utcMonth + 1) - 1L

internal fun completionPercentToBp(completionPercent: Double): Long = (completionPercent * COMPLETION_BP_SCALE).roundToLong()

internal fun averageCompletionPercentFromBp(
    sumBp: Long,
    totalPlays: Long,
): Double =
    if (totalPlays <= 0L) {
        0.0
    } else {
        (sumBp.toDouble() / totalPlays).roundToLong() / COMPLETION_BP_SCALE
    }

internal fun watchRatioToBp(
    watchedDurationSec: Int,
    durationMs: Long,
    isWatched: Boolean,
): Long =
    when {
        durationMs > 0L && watchedDurationSec > 0 ->
            ((watchedDurationSec.toDouble() * MILLIS_PER_SECOND_DOUBLE / durationMs.toDouble()) * WATCH_RATIO_BP_SCALE)
                .roundToLong()
                .coerceIn(0L, WATCH_RATIO_BP_MAX)
        isWatched -> WATCH_RATIO_BP_MAX
        else -> 0L
    }

internal fun effectiveCompletionsDivisor(watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT): Long {
    val clamped = watchedThresholdPercent.coerceIn(MIN_WATCHED_THRESHOLD_PERCENT, MAX_WATCHED_THRESHOLD_PERCENT)
    return minOf(MAX_EFFECTIVE_COMPLETIONS_DIVISOR_BP, clamped.toLong() * BP_PER_PERCENT)
}

internal fun effectiveCompletions(
    completedPlays: Long,
    watchRatioBp: Long,
    watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
): Long {
    if (completedPlays <= 0L || watchRatioBp <= 0L) return 0L
    val divisor = effectiveCompletionsDivisor(watchedThresholdPercent)
    val fromRatio = (watchRatioBp + EFFECTIVE_COMPLETIONS_OFFSET_BP) / divisor
    return minOf(completedPlays, fromRatio).coerceAtLeast(0L)
}

internal fun hybridSublinearWeight(value: Double): Double =
    when {
        value <= 0.0 -> 0.0
        value <= 1.0 -> value
        else -> sqrt(value)
    }

internal fun normalizeMovieKey(
    title: String,
    year: Int?,
): String {
    val normalizedTitle = title.trim().lowercase()
    return if (year != null && year > 0) {
        "$normalizedTitle$MOVIE_KEY_YEAR_SEPARATOR$year"
    } else {
        normalizedTitle
    }
}

internal fun parseMovieKey(mediaKey: String): Pair<String, Int?> {
    val sepIdx = mediaKey.lastIndexOf(MOVIE_KEY_YEAR_SEPARATOR)
    return if (sepIdx >= 0) {
        val title = mediaKey.substring(0, sepIdx)
        val year = mediaKey.substring(sepIdx + 1).toIntOrNull()?.takeIf { it > 0 }
        title to year
    } else {
        mediaKey to null
    }
}

internal fun normalizeShowTitle(
    grandparentTitle: String?,
    title: String,
): String = grandparentTitle?.trim()?.takeIf { it.isNotEmpty() } ?: title.trim()

internal fun normalizeShowKey(
    grandparentTitle: String?,
    title: String,
): String = normalizeShowTitle(grandparentTitle, title).lowercase()

internal fun normalizeTrackKey(
    artist: String?,
    title: String,
): String {
    val normalizedArtist = artist?.trim()?.lowercase().orEmpty()
    val normalizedTitle = title.trim().lowercase()
    return "$normalizedArtist$MOVIE_KEY_YEAR_SEPARATOR$normalizedTitle"
}

private fun formatPlatformKey(
    resolvedPlatform: String?,
    playerProduct: String?,
): String =
    resolvedPlatform
        ?: playerProduct?.trim()?.takeIf { it.isNotEmpty() && !it.equals("unknown", ignoreCase = true) }
        ?: "Unknown"

private fun formatPlayerPlatformKey(
    clientKey: String,
    resolvedPlatform: String?,
): String {
    val player = clientKey.replace(DIMENSION_PAIR_SEPARATOR, ' ')
    val platform = resolvedPlatform?.replace(DIMENSION_PAIR_SEPARATOR, ' ').orEmpty()
    return "$player$DIMENSION_PAIR_SEPARATOR$platform"
}

internal fun normalizePlatformKey(
    playerPlatform: String?,
    playerProduct: String?,
    playerName: String? = null,
): String =
    formatPlatformKey(
        resolvedPlatform =
            PlayerPlatformNormalizer.resolvePlatform(
                platform = playerPlatform,
                product = playerProduct,
                title = playerName,
            ),
        playerProduct = playerProduct,
    )

internal fun normalizeClientKey(
    playerProduct: String?,
    playerName: String?,
): String =
    playerProduct?.trim()?.takeIf { it.isNotEmpty() }
        ?: playerName?.trim()?.takeIf { it.isNotEmpty() }
        ?: "Unknown"

internal fun normalizePlayerPlatformKey(
    playerPlatform: String?,
    playerProduct: String?,
    playerName: String? = null,
): String =
    formatPlayerPlatformKey(
        clientKey = normalizeClientKey(playerProduct, playerName),
        resolvedPlatform =
            PlayerPlatformNormalizer.resolvePlatform(
                platform = playerPlatform,
                product = playerProduct,
                title = playerName,
            ),
    )

internal fun parsePlayerPlatformKey(dimensionKey: String): Pair<String, String?> {
    val sepIdx = dimensionKey.indexOf(DIMENSION_PAIR_SEPARATOR)
    return if (sepIdx >= 0) {
        val player = dimensionKey.substring(0, sepIdx).ifBlank { "Unknown" }
        val platform = dimensionKey.substring(sepIdx + 1).takeIf { it.isNotBlank() }
        player to platform
    } else {
        dimensionKey.ifBlank { "Unknown" } to null
    }
}

internal fun normalizeLibrarySectionKey(librarySectionKey: String?): String =
    librarySectionKey?.takeIf { it.isNotBlank() }.orEmpty()

/**
 * Produces the exact post-merge [PlaybackHistoryRecord] snapshot matching the columns updated by
 * `populateMergeUpdate` on `playback_history`, so write-through rollup deltas stay 100% identical to reconciliation.
 */
internal fun mergedRollupAfterRecord(
    previous: PlaybackHistoryRecord,
    merged: PlaybackHistoryRecord,
): PlaybackHistoryRecord =
    previous.copy(
        viewOffsetMs = merged.viewOffsetMs,
        watchedDurationSec = merged.watchedDurationSec,
        pausedDurationSec = merged.pausedDurationSec,
        completionPercent = merged.completionPercent,
        isWatched = merged.isWatched,
        streamTech = merged.streamTech,
        player = merged.player,
        stoppedAtMs = merged.stoppedAtMs,
    )

internal data class TimeRange(
    val fromMs: Long,
    val toMs: Long,
)

internal data class DailyRangeSplit(
    val isEmpty: Boolean,
    val partialStart: TimeRange?,
    val fullFromDay: Long?,
    val fullToDay: Long?,
    val hasFullDays: Boolean,
    val partialEnd: TimeRange?,
) {
    val isFullDaysOnly: Boolean
        get() = hasFullDays && partialStart == null && partialEnd == null
}

internal data class MonthlyRangeSplit(
    val isEmpty: Boolean,
    val partialStart: TimeRange?,
    val fullFromMonth: Int?,
    val fullToMonth: Int?,
    val hasFullMonths: Boolean,
    val partialEnd: TimeRange?,
) {
    val isFullMonthsOnly: Boolean
        get() = hasFullMonths && partialStart == null && partialEnd == null
}

internal fun splitRangeByUtcDay(
    fromMs: Long?,
    toMs: Long?,
): DailyRangeSplit {
    if (fromMs != null && toMs != null && fromMs > toMs) {
        return DailyRangeSplit(true, null, null, null, false, null)
    }
    if (fromMs == null && toMs == null) {
        return DailyRangeSplit(false, null, null, null, true, null)
    }
    if (fromMs != null && toMs == null) {
        val startDay = rollupUtcDay(fromMs)
        val isStartMidnight = Math.floorMod(fromMs, MILLIS_PER_UTC_DAY) == 0L
        return if (isStartMidnight) {
            DailyRangeSplit(false, null, startDay, null, true, null)
        } else {
            val startDayEndMs = (startDay + 1L) * MILLIS_PER_UTC_DAY - 1L
            DailyRangeSplit(false, TimeRange(fromMs, startDayEndMs), startDay + 1L, null, true, null)
        }
    }
    if (fromMs == null && toMs != null) {
        val endDay = rollupUtcDay(toMs)
        val isEndLastMs = Math.floorMod(toMs, MILLIS_PER_UTC_DAY) == MILLIS_PER_UTC_DAY - 1L
        return if (isEndLastMs) {
            DailyRangeSplit(false, null, null, endDay, true, null)
        } else {
            val endDayStartMs = endDay * MILLIS_PER_UTC_DAY
            DailyRangeSplit(false, null, null, endDay - 1L, true, TimeRange(endDayStartMs, toMs))
        }
    }
    val startMs = checkNotNull(fromMs)
    val endMs = checkNotNull(toMs)
    val startDay = rollupUtcDay(startMs)
    val endDay = rollupUtcDay(endMs)
    val isStartMidnight = Math.floorMod(startMs, MILLIS_PER_UTC_DAY) == 0L
    val isEndLastMs = Math.floorMod(endMs, MILLIS_PER_UTC_DAY) == MILLIS_PER_UTC_DAY - 1L
    if (startDay == endDay) {
        return if (isStartMidnight && isEndLastMs) {
            DailyRangeSplit(false, null, startDay, endDay, true, null)
        } else {
            DailyRangeSplit(false, TimeRange(startMs, endMs), null, null, false, null)
        }
    }
    val partialStart = if (isStartMidnight) null else TimeRange(startMs, (startDay + 1L) * MILLIS_PER_UTC_DAY - 1L)
    val partialEnd = if (isEndLastMs) null else TimeRange(endDay * MILLIS_PER_UTC_DAY, endMs)
    val fullFrom = if (isStartMidnight) startDay else startDay + 1L
    val fullTo = if (isEndLastMs) endDay else endDay - 1L
    return DailyRangeSplit(
        isEmpty = false,
        partialStart = partialStart,
        fullFromDay = if (fullFrom <= fullTo) fullFrom else null,
        fullToDay = if (fullFrom <= fullTo) fullTo else null,
        hasFullDays = fullFrom <= fullTo,
        partialEnd = partialEnd,
    )
}

internal fun splitRangeByUtcMonth(
    fromMs: Long?,
    toMs: Long?,
): MonthlyRangeSplit {
    if (fromMs != null && toMs != null && fromMs > toMs) {
        return MonthlyRangeSplit(true, null, null, null, false, null)
    }
    if (fromMs == null && toMs == null) {
        return MonthlyRangeSplit(false, null, null, null, true, null)
    }
    if (fromMs != null && toMs == null) {
        val startMonth = rollupUtcMonth(fromMs)
        val isMonthStart = fromMs == utcMonthStartMs(startMonth)
        return if (isMonthStart) {
            MonthlyRangeSplit(false, null, startMonth, null, true, null)
        } else {
            MonthlyRangeSplit(false, TimeRange(fromMs, utcMonthEndMs(startMonth)), startMonth + 1, null, true, null)
        }
    }
    if (fromMs == null && toMs != null) {
        val endMonth = rollupUtcMonth(toMs)
        val isMonthEnd = toMs == utcMonthEndMs(endMonth)
        return if (isMonthEnd) {
            MonthlyRangeSplit(false, null, null, endMonth, true, null)
        } else {
            MonthlyRangeSplit(false, null, null, endMonth - 1, true, TimeRange(utcMonthStartMs(endMonth), toMs))
        }
    }
    val startMs = checkNotNull(fromMs)
    val endMs = checkNotNull(toMs)
    val startMonth = rollupUtcMonth(startMs)
    val endMonth = rollupUtcMonth(endMs)
    val isMonthStart = startMs == utcMonthStartMs(startMonth)
    val isMonthEnd = endMs == utcMonthEndMs(endMonth)
    if (startMonth == endMonth) {
        return if (isMonthStart && isMonthEnd) {
            MonthlyRangeSplit(false, null, startMonth, endMonth, true, null)
        } else {
            MonthlyRangeSplit(false, TimeRange(startMs, endMs), null, null, false, null)
        }
    }
    val partialStart = if (isMonthStart) null else TimeRange(startMs, utcMonthEndMs(startMonth))
    val partialEnd = if (isMonthEnd) null else TimeRange(utcMonthStartMs(endMonth), endMs)
    val fullFrom = if (isMonthStart) startMonth else startMonth + 1
    val fullTo = if (isMonthEnd) endMonth else endMonth - 1
    return MonthlyRangeSplit(
        isEmpty = false,
        partialStart = partialStart,
        fullFromMonth = if (fullFrom <= fullTo) fullFrom else null,
        fullToMonth = if (fullFrom <= fullTo) fullTo else null,
        hasFullMonths = fullFrom <= fullTo,
        partialEnd = partialEnd,
    )
}

internal data class DailyPlaybackKey(
    val utcDay: Long,
    val serverId: String,
    val userId: String,
) : Comparable<DailyPlaybackKey> {
    override fun compareTo(other: DailyPlaybackKey): Int {
        var cmp = utcDay.compareTo(other.utcDay)
        if (cmp != 0) return cmp
        cmp = serverId.compareTo(other.serverId)
        if (cmp != 0) return cmp
        return userId.compareTo(other.userId)
    }
}

internal data class MonthlyDecisionKey(
    val utcMonth: Int,
    val serverId: String,
    val userId: String,
    val streamDecision: String,
    val hwTranscode: Boolean,
) : Comparable<MonthlyDecisionKey> {
    override fun compareTo(other: MonthlyDecisionKey): Int {
        var cmp = utcMonth.compareTo(other.utcMonth)
        if (cmp != 0) return cmp
        cmp = serverId.compareTo(other.serverId)
        if (cmp != 0) return cmp
        cmp = userId.compareTo(other.userId)
        if (cmp != 0) return cmp
        cmp = streamDecision.compareTo(other.streamDecision)
        if (cmp != 0) return cmp
        return hwTranscode.compareTo(other.hwTranscode)
    }
}

internal data class MonthlyDimensionKey(
    val utcMonth: Int,
    val serverId: String,
    val userId: String,
    val dimensionType: String,
    val dimensionKey: String,
) : Comparable<MonthlyDimensionKey> {
    override fun compareTo(other: MonthlyDimensionKey): Int {
        var cmp = utcMonth.compareTo(other.utcMonth)
        if (cmp != 0) return cmp
        cmp = serverId.compareTo(other.serverId)
        if (cmp != 0) return cmp
        cmp = userId.compareTo(other.userId)
        if (cmp != 0) return cmp
        cmp = dimensionType.compareTo(other.dimensionType)
        if (cmp != 0) return cmp
        return dimensionKey.compareTo(other.dimensionKey)
    }
}

internal data class MonthlyMediaKey(
    val utcMonth: Int,
    val serverId: String,
    val userId: String,
    val mediaType: String,
    val mediaKey: String,
) : Comparable<MonthlyMediaKey> {
    override fun compareTo(other: MonthlyMediaKey): Int {
        var cmp = utcMonth.compareTo(other.utcMonth)
        if (cmp != 0) return cmp
        cmp = serverId.compareTo(other.serverId)
        if (cmp != 0) return cmp
        cmp = userId.compareTo(other.userId)
        if (cmp != 0) return cmp
        cmp = mediaType.compareTo(other.mediaType)
        if (cmp != 0) return cmp
        return mediaKey.compareTo(other.mediaKey)
    }
}

internal data class ServerMonthlyMediaKey(
    val utcMonth: Int,
    val serverId: String,
    val mediaType: String,
    val mediaKey: String,
) : Comparable<ServerMonthlyMediaKey> {
    override fun compareTo(other: ServerMonthlyMediaKey): Int {
        var cmp = utcMonth.compareTo(other.utcMonth)
        if (cmp != 0) return cmp
        cmp = serverId.compareTo(other.serverId)
        if (cmp != 0) return cmp
        cmp = mediaType.compareTo(other.mediaType)
        if (cmp != 0) return cmp
        return mediaKey.compareTo(other.mediaKey)
    }
}

internal data class YearlyMediaKey(
    val utcYear: Int,
    val serverId: String,
    val mediaType: String,
    val mediaKey: String,
) : Comparable<YearlyMediaKey> {
    override fun compareTo(other: YearlyMediaKey): Int {
        var cmp = utcYear.compareTo(other.utcYear)
        if (cmp != 0) return cmp
        cmp = serverId.compareTo(other.serverId)
        if (cmp != 0) return cmp
        cmp = mediaType.compareTo(other.mediaType)
        if (cmp != 0) return cmp
        return mediaKey.compareTo(other.mediaKey)
    }
}

internal class DecisionDelta(
    var playCount: Long = 0L,
    var watchDurationSec: Long = 0L,
    var completedPlays: Long = 0L,
    var completionPercentBp: Long = 0L,
) {
    fun isZero(): Boolean =
        playCount == 0L && watchDurationSec == 0L && completedPlays == 0L && completionPercentBp == 0L
}

internal class CountDurationDelta(
    var playCount: Long = 0L,
    var watchDurationSec: Long = 0L,
) {
    fun isZero(): Boolean = playCount == 0L && watchDurationSec == 0L
}

internal class MediaRollupDelta(
    var playCount: Long = 0L,
    var watchDurationSec: Long = 0L,
    var completedPlays: Long = 0L,
    var watchRatioBp: Long = 0L,
) {
    fun isZero(): Boolean =
        playCount == 0L && watchDurationSec == 0L && completedPlays == 0L && watchRatioBp == 0L
}

internal class StatsRollupDeltaBatch {
    private val dailyPlayback = HashMap<DailyPlaybackKey, CountDurationDelta>()
    private val monthlyDecision = HashMap<MonthlyDecisionKey, DecisionDelta>()
    private val monthlyDimension = HashMap<MonthlyDimensionKey, CountDurationDelta>()
    private val monthlyMedia = HashMap<MonthlyMediaKey, MediaRollupDelta>()
    private val serverMonthlyMedia = HashMap<ServerMonthlyMediaKey, MediaRollupDelta>()
    private val yearlyMedia = HashMap<YearlyMediaKey, MediaRollupDelta>()

    val entryCount: Int
        get() =
            dailyPlayback.size +
                monthlyDecision.size +
                monthlyDimension.size +
                monthlyMedia.size +
                serverMonthlyMedia.size +
                yearlyMedia.size

    fun addRecord(
        record: PlaybackHistoryRecord,
        sign: Int = 1,
    ) {
        addRow(
            serverId = record.serverId,
            userId = record.userId,
            mediaType = record.media.mediaType,
            title = record.media.title,
            grandparentTitle = record.media.grandparentTitle,
            year = record.media.year,
            librarySectionKey = record.media.librarySectionKey,
            durationMs = record.media.durationMs,
            watchedDurationSec = record.watchedDurationSec,
            completionPercent = record.completionPercent,
            isWatched = record.isWatched,
            streamDecision = record.streamTech.streamDecision,
            videoDecision = record.streamTech.videoDecision,
            audioDecision = record.streamTech.audioDecision,
            hwTranscode = record.streamTech.hwTranscode,
            playerPlatform = record.player.playerPlatform,
            playerProduct = record.player.playerProduct,
            playerName = record.player.playerName,
            stoppedAtMs = record.stoppedAtMs,
            sign = sign,
        )
    }

    @Suppress("LongParameterList")
    fun addRow(
        serverId: String,
        userId: String,
        mediaType: String,
        title: String,
        grandparentTitle: String?,
        year: Int?,
        librarySectionKey: String?,
        durationMs: Long,
        watchedDurationSec: Int,
        completionPercent: Double,
        isWatched: Boolean,
        streamDecision: String,
        hwTranscode: Boolean,
        playerPlatform: String?,
        playerProduct: String?,
        playerName: String?,
        stoppedAtMs: Long,
        sign: Int = 1,
        videoDecision: String? = null,
        audioDecision: String? = null,
    ) {
        val factor = sign.toLong()
        val utcDay = rollupUtcDay(stoppedAtMs)
        val date = LocalDate.ofEpochDay(utcDay)
        val utcYear = date.year
        val utcMonth = utcYear * MONTHS_PER_YEAR + (date.monthValue - 1)
        val duration = watchedDurationSec.toLong() * factor
        val normalizedMediaType = mediaType.lowercase()
        val effectiveDecision =
            classifyStreamDecision(streamDecision, videoDecision, audioDecision, hwTranscode, normalizedMediaType)
        val completedDelta = if (isWatched) factor else 0L
        val completionBpDelta = completionPercentToBp(completionPercent) * factor

        val playbackDelta = dailyPlayback.getOrPut(DailyPlaybackKey(utcDay, serverId, userId)) { CountDurationDelta() }
        playbackDelta.playCount += factor
        playbackDelta.watchDurationSec += duration

        val decisionKey =
            MonthlyDecisionKey(
                utcMonth = utcMonth,
                serverId = serverId,
                userId = userId,
                streamDecision = effectiveDecision.rollupKey,
                hwTranscode = effectiveDecision == EffectiveStreamDecision.HW_TRANSCODE,
            )
        val decisionDelta = monthlyDecision.getOrPut(decisionKey) { DecisionDelta() }
        decisionDelta.playCount += factor
        decisionDelta.watchDurationSec += duration
        decisionDelta.completedPlays += completedDelta
        decisionDelta.completionPercentBp += completionBpDelta

        addDimensionsForRow(utcMonth, serverId, userId, playerPlatform, playerProduct, playerName, librarySectionKey, factor, duration)

        if (normalizedMediaType == "movie" || normalizedMediaType == "episode") {
            val mediaKey =
                if (normalizedMediaType == "movie") normalizeMovieKey(title, year) else normalizeShowKey(grandparentTitle, title)
            val watchRatioBpDelta = watchRatioToBp(watchedDurationSec, durationMs, isWatched) * factor
            addMediaRollupDeltas(
                utcMonth = utcMonth,
                utcYear = utcYear,
                serverId = serverId,
                userId = userId,
                mediaType = normalizedMediaType,
                mediaKey = mediaKey,
                factor = factor,
                duration = duration,
                completedDelta = completedDelta,
                watchRatioBpDelta = watchRatioBpDelta,
            )
        }
    }

    @Suppress("LongParameterList")
    private fun addDimensionsForRow(
        utcMonth: Int,
        serverId: String,
        userId: String,
        playerPlatform: String?,
        playerProduct: String?,
        playerName: String?,
        librarySectionKey: String?,
        factor: Long,
        duration: Long,
    ) {
        val resolvedPlatform =
            PlayerPlatformNormalizer.resolvePlatform(platform = playerPlatform, product = playerProduct, title = playerName)
        val clientKey = normalizeClientKey(playerProduct, playerName)
        val platformKey = formatPlatformKey(resolvedPlatform, playerProduct)
        val playerPlatformKey = formatPlayerPlatformKey(clientKey, resolvedPlatform)
        val libraryKey = normalizeLibrarySectionKey(librarySectionKey)
        addDimensionDelta(utcMonth, serverId, userId, ROLLUP_DIM_PLATFORM, platformKey, factor, duration)
        addDimensionDelta(utcMonth, serverId, userId, ROLLUP_DIM_CLIENT, clientKey, factor, duration)
        addDimensionDelta(utcMonth, serverId, userId, ROLLUP_DIM_PLAYER_PLATFORM, playerPlatformKey, factor, duration)
        addDimensionDelta(utcMonth, serverId, userId, ROLLUP_DIM_LIBRARY, libraryKey, factor, duration)
    }

    @Suppress("LongParameterList")
    private fun addMediaRollupDeltas(
        utcMonth: Int,
        utcYear: Int,
        serverId: String,
        userId: String,
        mediaType: String,
        mediaKey: String,
        factor: Long,
        duration: Long,
        completedDelta: Long,
        watchRatioBpDelta: Long,
    ) {
        val monthlyDelta = monthlyMedia.getOrPut(MonthlyMediaKey(utcMonth, serverId, userId, mediaType, mediaKey)) { MediaRollupDelta() }
        monthlyDelta.playCount += factor
        monthlyDelta.watchDurationSec += duration
        monthlyDelta.completedPlays += completedDelta
        monthlyDelta.watchRatioBp += watchRatioBpDelta

        val serverMonthlyDelta =
            serverMonthlyMedia.getOrPut(ServerMonthlyMediaKey(utcMonth, serverId, mediaType, mediaKey)) { MediaRollupDelta() }
        serverMonthlyDelta.playCount += factor
        serverMonthlyDelta.watchDurationSec += duration
        serverMonthlyDelta.completedPlays += completedDelta
        serverMonthlyDelta.watchRatioBp += watchRatioBpDelta

        val yearlyDelta = yearlyMedia.getOrPut(YearlyMediaKey(utcYear, serverId, mediaType, mediaKey)) { MediaRollupDelta() }
        yearlyDelta.playCount += factor
        yearlyDelta.watchDurationSec += duration
        yearlyDelta.completedPlays += completedDelta
        yearlyDelta.watchRatioBp += watchRatioBpDelta
    }

    @Suppress("LongParameterList")
    private fun addDimensionDelta(
        utcMonth: Int,
        serverId: String,
        userId: String,
        dimensionType: String,
        dimensionKey: String,
        factor: Long,
        duration: Long,
    ) {
        val key =
            MonthlyDimensionKey(
                utcMonth = utcMonth,
                serverId = serverId,
                userId = userId,
                dimensionType = dimensionType,
                dimensionKey = dimensionKey,
            )
        val delta = monthlyDimension.getOrPut(key) { CountDurationDelta() }
        delta.playCount += factor
        delta.watchDurationSec += duration
    }

    fun clear() {
        dailyPlayback.clear()
        monthlyDecision.clear()
        monthlyDimension.clear()
        monthlyMedia.clear()
        serverMonthlyMedia.clear()
        yearlyMedia.clear()
    }

    /**
     * Applies accumulated deltas in strict composite-PK order, deleting any row whose `play_count <= 0`.
     *
     * When [insertOnly] is `true` (e.g. the first flush of a full rebuild after clearing all rollup tables),
     * positive deltas are written via Exposed `batchInsert` without `ON CONFLICT` overhead.
     */
    fun applyToDatabase(insertOnly: Boolean = false) {
        applyDailyPlaybackDeltas(insertOnly)
        applyMonthlyDecisionDeltas(insertOnly)
        applyMonthlyDimensionDeltas(insertOnly)
        applyMonthlyMediaDeltas(insertOnly)
        applyServerMonthlyMediaDeltas(insertOnly)
        applyYearlyMediaDeltas(insertOnly)
    }

    private fun <K : Comparable<K>, V> partitionSorted(
        source: Map<K, V>,
        isZero: (V) -> Boolean,
        isPositive: (V) -> Boolean,
    ): Pair<ArrayList<Pair<K, V>>, ArrayList<Pair<K, V>>> {
        val positive = ArrayList<Pair<K, V>>(source.size)
        val nonPositive = ArrayList<Pair<K, V>>()
        for ((key, delta) in source) {
            if (isZero(delta)) continue
            if (isPositive(delta)) positive += key to delta else nonPositive += key to delta
        }
        if (positive.size > 1) positive.sortBy { it.first }
        if (nonPositive.size > 1) nonPositive.sortBy { it.first }
        return positive to nonPositive
    }

    private fun populateDailyPlayback(
        stmt: UpdateBuilder<*>,
        key: DailyPlaybackKey,
        delta: CountDurationDelta,
    ) {
        stmt[DailyPlaybackRollupsTable.utcDay] = key.utcDay
        stmt[DailyPlaybackRollupsTable.serverId] = key.serverId
        stmt[DailyPlaybackRollupsTable.userId] = key.userId
        stmt[DailyPlaybackRollupsTable.playCount] = delta.playCount
        stmt[DailyPlaybackRollupsTable.watchDurationSec] = delta.watchDurationSec
    }

    private fun applyDailyPlaybackDeltas(insertOnly: Boolean) {
        val (positive, nonPositive) = partitionSorted(dailyPlayback, CountDurationDelta::isZero) { it.playCount > 0L }
        for (chunk in positive.chunked(ROLLUP_UPSERT_BATCH_SIZE)) {
            if (insertOnly) {
                DailyPlaybackRollupsTable.batchInsert(data = chunk, shouldReturnGeneratedValues = false) { (key, delta) ->
                    populateDailyPlayback(this, key, delta)
                }
            } else {
                DailyPlaybackRollupsTable.batchUpsert(
                    data = chunk,
                    DailyPlaybackRollupsTable.utcDay,
                    DailyPlaybackRollupsTable.serverId,
                    DailyPlaybackRollupsTable.userId,
                    onUpdate = {
                        it[DailyPlaybackRollupsTable.playCount] =
                            DailyPlaybackRollupsTable.playCount + insertValue(DailyPlaybackRollupsTable.playCount)
                        it[DailyPlaybackRollupsTable.watchDurationSec] =
                            DailyPlaybackRollupsTable.watchDurationSec + insertValue(DailyPlaybackRollupsTable.watchDurationSec)
                    },
                    shouldReturnGeneratedValues = false,
                ) { (key, delta) ->
                    populateDailyPlayback(this, key, delta)
                }
            }
        }
        for ((key, delta) in nonPositive) {
            val pkCond =
                (DailyPlaybackRollupsTable.utcDay eq key.utcDay) and
                    (DailyPlaybackRollupsTable.serverId eq key.serverId) and
                    (DailyPlaybackRollupsTable.userId eq key.userId)
            DailyPlaybackRollupsTable.update({ pkCond }) {
                it[playCount] = playCount + delta.playCount
                it[watchDurationSec] = watchDurationSec + delta.watchDurationSec
            }
            if (delta.playCount < 0L) {
                DailyPlaybackRollupsTable.deleteWhere { pkCond and (DailyPlaybackRollupsTable.playCount lessEq 0L) }
            }
        }
    }

    private fun populateMonthlyDecision(
        stmt: UpdateBuilder<*>,
        key: MonthlyDecisionKey,
        delta: DecisionDelta,
    ) {
        stmt[MonthlyDecisionRollupsTable.utcMonth] = key.utcMonth
        stmt[MonthlyDecisionRollupsTable.serverId] = key.serverId
        stmt[MonthlyDecisionRollupsTable.userId] = key.userId
        stmt[MonthlyDecisionRollupsTable.streamDecision] = key.streamDecision
        stmt[MonthlyDecisionRollupsTable.hwTranscode] = key.hwTranscode
        stmt[MonthlyDecisionRollupsTable.playCount] = delta.playCount
        stmt[MonthlyDecisionRollupsTable.watchDurationSec] = delta.watchDurationSec
        stmt[MonthlyDecisionRollupsTable.completedPlays] = delta.completedPlays
        stmt[MonthlyDecisionRollupsTable.completionPercentBp] = delta.completionPercentBp
    }

    private fun applyMonthlyDecisionDeltas(insertOnly: Boolean) {
        val (positive, nonPositive) = partitionSorted(monthlyDecision, DecisionDelta::isZero) { it.playCount > 0L }
        for (chunk in positive.chunked(ROLLUP_UPSERT_BATCH_SIZE)) {
            if (insertOnly) {
                MonthlyDecisionRollupsTable.batchInsert(data = chunk, shouldReturnGeneratedValues = false) { (key, delta) ->
                    populateMonthlyDecision(this, key, delta)
                }
            } else {
                MonthlyDecisionRollupsTable.batchUpsert(
                    data = chunk,
                    MonthlyDecisionRollupsTable.utcMonth,
                    MonthlyDecisionRollupsTable.serverId,
                    MonthlyDecisionRollupsTable.userId,
                    MonthlyDecisionRollupsTable.streamDecision,
                    MonthlyDecisionRollupsTable.hwTranscode,
                    onUpdate = {
                        it[MonthlyDecisionRollupsTable.playCount] =
                            MonthlyDecisionRollupsTable.playCount + insertValue(MonthlyDecisionRollupsTable.playCount)
                        it[MonthlyDecisionRollupsTable.watchDurationSec] =
                            MonthlyDecisionRollupsTable.watchDurationSec + insertValue(MonthlyDecisionRollupsTable.watchDurationSec)
                        it[MonthlyDecisionRollupsTable.completedPlays] =
                            MonthlyDecisionRollupsTable.completedPlays + insertValue(MonthlyDecisionRollupsTable.completedPlays)
                        it[MonthlyDecisionRollupsTable.completionPercentBp] =
                            MonthlyDecisionRollupsTable.completionPercentBp + insertValue(MonthlyDecisionRollupsTable.completionPercentBp)
                    },
                    shouldReturnGeneratedValues = false,
                ) { (key, delta) ->
                    populateMonthlyDecision(this, key, delta)
                }
            }
        }
        for ((key, delta) in nonPositive) {
            val pkCond =
                (MonthlyDecisionRollupsTable.utcMonth eq key.utcMonth) and
                    (MonthlyDecisionRollupsTable.serverId eq key.serverId) and
                    (MonthlyDecisionRollupsTable.userId eq key.userId) and
                    (MonthlyDecisionRollupsTable.streamDecision eq key.streamDecision) and
                    (MonthlyDecisionRollupsTable.hwTranscode eq key.hwTranscode)
            MonthlyDecisionRollupsTable.update({ pkCond }) {
                it[playCount] = playCount + delta.playCount
                it[watchDurationSec] = watchDurationSec + delta.watchDurationSec
                it[completedPlays] = completedPlays + delta.completedPlays
                it[completionPercentBp] = completionPercentBp + delta.completionPercentBp
            }
            if (delta.playCount < 0L) {
                MonthlyDecisionRollupsTable.deleteWhere { pkCond and (MonthlyDecisionRollupsTable.playCount lessEq 0L) }
            }
        }
    }

    private fun populateMonthlyDimension(
        stmt: UpdateBuilder<*>,
        key: MonthlyDimensionKey,
        delta: CountDurationDelta,
    ) {
        stmt[MonthlyDimensionRollupsTable.utcMonth] = key.utcMonth
        stmt[MonthlyDimensionRollupsTable.serverId] = key.serverId
        stmt[MonthlyDimensionRollupsTable.userId] = key.userId
        stmt[MonthlyDimensionRollupsTable.dimensionType] = key.dimensionType
        stmt[MonthlyDimensionRollupsTable.dimensionKey] = key.dimensionKey
        stmt[MonthlyDimensionRollupsTable.playCount] = delta.playCount
        stmt[MonthlyDimensionRollupsTable.watchDurationSec] = delta.watchDurationSec
    }

    private fun applyMonthlyDimensionDeltas(insertOnly: Boolean) {
        val (positive, nonPositive) = partitionSorted(monthlyDimension, CountDurationDelta::isZero) { it.playCount > 0L }
        for (chunk in positive.chunked(ROLLUP_UPSERT_BATCH_SIZE)) {
            if (insertOnly) {
                MonthlyDimensionRollupsTable.batchInsert(data = chunk, shouldReturnGeneratedValues = false) { (key, delta) ->
                    populateMonthlyDimension(this, key, delta)
                }
            } else {
                MonthlyDimensionRollupsTable.batchUpsert(
                    data = chunk,
                    MonthlyDimensionRollupsTable.utcMonth,
                    MonthlyDimensionRollupsTable.serverId,
                    MonthlyDimensionRollupsTable.userId,
                    MonthlyDimensionRollupsTable.dimensionType,
                    MonthlyDimensionRollupsTable.dimensionKey,
                    onUpdate = {
                        it[MonthlyDimensionRollupsTable.playCount] =
                            MonthlyDimensionRollupsTable.playCount + insertValue(MonthlyDimensionRollupsTable.playCount)
                        it[MonthlyDimensionRollupsTable.watchDurationSec] =
                            MonthlyDimensionRollupsTable.watchDurationSec + insertValue(MonthlyDimensionRollupsTable.watchDurationSec)
                    },
                    shouldReturnGeneratedValues = false,
                ) { (key, delta) ->
                    populateMonthlyDimension(this, key, delta)
                }
            }
        }
        for ((key, delta) in nonPositive) {
            val pkCond =
                (MonthlyDimensionRollupsTable.utcMonth eq key.utcMonth) and
                    (MonthlyDimensionRollupsTable.serverId eq key.serverId) and
                    (MonthlyDimensionRollupsTable.userId eq key.userId) and
                    (MonthlyDimensionRollupsTable.dimensionType eq key.dimensionType) and
                    (MonthlyDimensionRollupsTable.dimensionKey eq key.dimensionKey)
            MonthlyDimensionRollupsTable.update({ pkCond }) {
                it[playCount] = playCount + delta.playCount
                it[watchDurationSec] = watchDurationSec + delta.watchDurationSec
            }
            if (delta.playCount < 0L) {
                MonthlyDimensionRollupsTable.deleteWhere { pkCond and (MonthlyDimensionRollupsTable.playCount lessEq 0L) }
            }
        }
    }

    private fun populateMonthlyMedia(
        stmt: UpdateBuilder<*>,
        key: MonthlyMediaKey,
        delta: MediaRollupDelta,
    ) {
        stmt[MonthlyMediaRollupsTable.utcMonth] = key.utcMonth
        stmt[MonthlyMediaRollupsTable.serverId] = key.serverId
        stmt[MonthlyMediaRollupsTable.userId] = key.userId
        stmt[MonthlyMediaRollupsTable.mediaType] = key.mediaType
        stmt[MonthlyMediaRollupsTable.mediaKey] = key.mediaKey
        stmt[MonthlyMediaRollupsTable.playCount] = delta.playCount
        stmt[MonthlyMediaRollupsTable.watchDurationSec] = delta.watchDurationSec
        stmt[MonthlyMediaRollupsTable.completedPlays] = delta.completedPlays
        stmt[MonthlyMediaRollupsTable.watchRatioBp] = delta.watchRatioBp
    }

    private fun applyMonthlyMediaDeltas(insertOnly: Boolean) {
        val (positive, nonPositive) = partitionSorted(monthlyMedia, MediaRollupDelta::isZero) { it.playCount > 0L }
        for (chunk in positive.chunked(ROLLUP_UPSERT_BATCH_SIZE)) {
            if (insertOnly) {
                MonthlyMediaRollupsTable.batchInsert(data = chunk, shouldReturnGeneratedValues = false) { (key, delta) ->
                    populateMonthlyMedia(this, key, delta)
                }
            } else {
                MonthlyMediaRollupsTable.batchUpsert(
                    data = chunk,
                    MonthlyMediaRollupsTable.utcMonth,
                    MonthlyMediaRollupsTable.serverId,
                    MonthlyMediaRollupsTable.userId,
                    MonthlyMediaRollupsTable.mediaType,
                    MonthlyMediaRollupsTable.mediaKey,
                    onUpdate = {
                        it[MonthlyMediaRollupsTable.playCount] =
                            MonthlyMediaRollupsTable.playCount + insertValue(MonthlyMediaRollupsTable.playCount)
                        it[MonthlyMediaRollupsTable.watchDurationSec] =
                            MonthlyMediaRollupsTable.watchDurationSec + insertValue(MonthlyMediaRollupsTable.watchDurationSec)
                        it[MonthlyMediaRollupsTable.completedPlays] =
                            MonthlyMediaRollupsTable.completedPlays + insertValue(MonthlyMediaRollupsTable.completedPlays)
                        it[MonthlyMediaRollupsTable.watchRatioBp] =
                            MonthlyMediaRollupsTable.watchRatioBp + insertValue(MonthlyMediaRollupsTable.watchRatioBp)
                    },
                    shouldReturnGeneratedValues = false,
                ) { (key, delta) ->
                    populateMonthlyMedia(this, key, delta)
                }
            }
        }
        for ((key, delta) in nonPositive) {
            val pkCond =
                (MonthlyMediaRollupsTable.utcMonth eq key.utcMonth) and
                    (MonthlyMediaRollupsTable.serverId eq key.serverId) and
                    (MonthlyMediaRollupsTable.userId eq key.userId) and
                    (MonthlyMediaRollupsTable.mediaType eq key.mediaType) and
                    (MonthlyMediaRollupsTable.mediaKey eq key.mediaKey)
            MonthlyMediaRollupsTable.update({ pkCond }) {
                it[playCount] = playCount + delta.playCount
                it[watchDurationSec] = watchDurationSec + delta.watchDurationSec
                it[completedPlays] = completedPlays + delta.completedPlays
                it[watchRatioBp] = watchRatioBp + delta.watchRatioBp
            }
            if (delta.playCount < 0L) {
                MonthlyMediaRollupsTable.deleteWhere { pkCond and (MonthlyMediaRollupsTable.playCount lessEq 0L) }
            }
        }
    }

    private fun populateServerMonthlyMedia(
        stmt: UpdateBuilder<*>,
        key: ServerMonthlyMediaKey,
        delta: MediaRollupDelta,
    ) {
        stmt[ServerMonthlyMediaRollupsTable.utcMonth] = key.utcMonth
        stmt[ServerMonthlyMediaRollupsTable.serverId] = key.serverId
        stmt[ServerMonthlyMediaRollupsTable.mediaType] = key.mediaType
        stmt[ServerMonthlyMediaRollupsTable.mediaKey] = key.mediaKey
        stmt[ServerMonthlyMediaRollupsTable.playCount] = delta.playCount
        stmt[ServerMonthlyMediaRollupsTable.watchDurationSec] = delta.watchDurationSec
        stmt[ServerMonthlyMediaRollupsTable.completedPlays] = delta.completedPlays
        stmt[ServerMonthlyMediaRollupsTable.watchRatioBp] = delta.watchRatioBp
    }

    private fun applyServerMonthlyMediaDeltas(insertOnly: Boolean) {
        val (positive, nonPositive) = partitionSorted(serverMonthlyMedia, MediaRollupDelta::isZero) { it.playCount > 0L }
        for (chunk in positive.chunked(ROLLUP_UPSERT_BATCH_SIZE)) {
            if (insertOnly) {
                ServerMonthlyMediaRollupsTable.batchInsert(data = chunk, shouldReturnGeneratedValues = false) { (key, delta) ->
                    populateServerMonthlyMedia(this, key, delta)
                }
            } else {
                ServerMonthlyMediaRollupsTable.batchUpsert(
                    data = chunk,
                    ServerMonthlyMediaRollupsTable.utcMonth,
                    ServerMonthlyMediaRollupsTable.serverId,
                    ServerMonthlyMediaRollupsTable.mediaType,
                    ServerMonthlyMediaRollupsTable.mediaKey,
                    onUpdate = {
                        it[ServerMonthlyMediaRollupsTable.playCount] =
                            ServerMonthlyMediaRollupsTable.playCount + insertValue(ServerMonthlyMediaRollupsTable.playCount)
                        it[ServerMonthlyMediaRollupsTable.watchDurationSec] =
                            ServerMonthlyMediaRollupsTable.watchDurationSec + insertValue(ServerMonthlyMediaRollupsTable.watchDurationSec)
                        it[ServerMonthlyMediaRollupsTable.completedPlays] =
                            ServerMonthlyMediaRollupsTable.completedPlays + insertValue(ServerMonthlyMediaRollupsTable.completedPlays)
                        it[ServerMonthlyMediaRollupsTable.watchRatioBp] =
                            ServerMonthlyMediaRollupsTable.watchRatioBp + insertValue(ServerMonthlyMediaRollupsTable.watchRatioBp)
                    },
                    shouldReturnGeneratedValues = false,
                ) { (key, delta) ->
                    populateServerMonthlyMedia(this, key, delta)
                }
            }
        }
        for ((key, delta) in nonPositive) {
            val pkCond =
                (ServerMonthlyMediaRollupsTable.utcMonth eq key.utcMonth) and
                    (ServerMonthlyMediaRollupsTable.serverId eq key.serverId) and
                    (ServerMonthlyMediaRollupsTable.mediaType eq key.mediaType) and
                    (ServerMonthlyMediaRollupsTable.mediaKey eq key.mediaKey)
            ServerMonthlyMediaRollupsTable.update({ pkCond }) {
                it[playCount] = playCount + delta.playCount
                it[watchDurationSec] = watchDurationSec + delta.watchDurationSec
                it[completedPlays] = completedPlays + delta.completedPlays
                it[watchRatioBp] = watchRatioBp + delta.watchRatioBp
            }
            if (delta.playCount < 0L) {
                ServerMonthlyMediaRollupsTable.deleteWhere { pkCond and (ServerMonthlyMediaRollupsTable.playCount lessEq 0L) }
            }
        }
    }

    private fun populateYearlyMedia(
        stmt: UpdateBuilder<*>,
        key: YearlyMediaKey,
        delta: MediaRollupDelta,
    ) {
        stmt[YearlyMediaRollupsTable.utcYear] = key.utcYear
        stmt[YearlyMediaRollupsTable.serverId] = key.serverId
        stmt[YearlyMediaRollupsTable.mediaType] = key.mediaType
        stmt[YearlyMediaRollupsTable.mediaKey] = key.mediaKey
        stmt[YearlyMediaRollupsTable.playCount] = delta.playCount
        stmt[YearlyMediaRollupsTable.watchDurationSec] = delta.watchDurationSec
        stmt[YearlyMediaRollupsTable.completedPlays] = delta.completedPlays
        stmt[YearlyMediaRollupsTable.watchRatioBp] = delta.watchRatioBp
    }

    private fun applyYearlyMediaDeltas(insertOnly: Boolean) {
        val (positive, nonPositive) = partitionSorted(yearlyMedia, MediaRollupDelta::isZero) { it.playCount > 0L }
        for (chunk in positive.chunked(ROLLUP_UPSERT_BATCH_SIZE)) {
            if (insertOnly) {
                YearlyMediaRollupsTable.batchInsert(data = chunk, shouldReturnGeneratedValues = false) { (key, delta) ->
                    populateYearlyMedia(this, key, delta)
                }
            } else {
                YearlyMediaRollupsTable.batchUpsert(
                    data = chunk,
                    YearlyMediaRollupsTable.utcYear,
                    YearlyMediaRollupsTable.serverId,
                    YearlyMediaRollupsTable.mediaType,
                    YearlyMediaRollupsTable.mediaKey,
                    onUpdate = {
                        it[YearlyMediaRollupsTable.playCount] =
                            YearlyMediaRollupsTable.playCount + insertValue(YearlyMediaRollupsTable.playCount)
                        it[YearlyMediaRollupsTable.watchDurationSec] =
                            YearlyMediaRollupsTable.watchDurationSec + insertValue(YearlyMediaRollupsTable.watchDurationSec)
                        it[YearlyMediaRollupsTable.completedPlays] =
                            YearlyMediaRollupsTable.completedPlays + insertValue(YearlyMediaRollupsTable.completedPlays)
                        it[YearlyMediaRollupsTable.watchRatioBp] =
                            YearlyMediaRollupsTable.watchRatioBp + insertValue(YearlyMediaRollupsTable.watchRatioBp)
                    },
                    shouldReturnGeneratedValues = false,
                ) { (key, delta) ->
                    populateYearlyMedia(this, key, delta)
                }
            }
        }
        for ((key, delta) in nonPositive) {
            val pkCond =
                (YearlyMediaRollupsTable.utcYear eq key.utcYear) and
                    (YearlyMediaRollupsTable.serverId eq key.serverId) and
                    (YearlyMediaRollupsTable.mediaType eq key.mediaType) and
                    (YearlyMediaRollupsTable.mediaKey eq key.mediaKey)
            YearlyMediaRollupsTable.update({ pkCond }) {
                it[playCount] = playCount + delta.playCount
                it[watchDurationSec] = watchDurationSec + delta.watchDurationSec
                it[completedPlays] = completedPlays + delta.completedPlays
                it[watchRatioBp] = watchRatioBp + delta.watchRatioBp
            }
            if (delta.playCount < 0L) {
                YearlyMediaRollupsTable.deleteWhere { pkCond and (YearlyMediaRollupsTable.playCount lessEq 0L) }
            }
        }
    }
}

internal fun applyRollupInsertForRecords(records: List<PlaybackHistoryRecord>) {
    if (records.isEmpty()) return
    val batch = StatsRollupDeltaBatch()
    var maxStoppedAtMs = Long.MIN_VALUE
    var sumWatchedSec = 0L
    var sumCompletionBp = 0L
    for (record in records) {
        batch.addRecord(record, sign = 1)
        if (record.stoppedAtMs > maxStoppedAtMs) maxStoppedAtMs = record.stoppedAtMs
        sumWatchedSec += record.watchedDurationSec.toLong()
        sumCompletionBp += completionPercentToBp(record.completionPercent)
    }
    batch.applyToDatabase()
    updateRollupStateOnInsert(
        insertedCount = records.size.toLong(),
        batchMaxStoppedAtMs = maxStoppedAtMs,
        deltaWatchedSec = sumWatchedSec,
        deltaCompletionBp = sumCompletionBp,
    )
}

internal fun applyRollupMerge(
    previous: PlaybackHistoryRecord,
    merged: PlaybackHistoryRecord,
) {
    val after = mergedRollupAfterRecord(previous, merged)
    val batch = StatsRollupDeltaBatch()
    batch.addRecord(previous, sign = -1)
    batch.addRecord(after, sign = 1)
    batch.applyToDatabase()
    updateRollupStateOnMerge(previous = previous, after = after)
}

internal data class ServerRollupTotals(
    val playCount: Long,
    val watchDurationSec: Long,
    val completionPercentBp: Long,
)

internal fun snapshotServerRollupTotalsBeforeDelete(serverId: String): ServerRollupTotals? {
    val stateExists =
        StatsRollupStateTable
            .select(StatsRollupStateTable.id)
            .where { StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }
            .limit(1)
            .any()
    if (!stateExists) return null
    val playSum = MonthlyDecisionRollupsTable.playCount.sum()
    val watchSum = MonthlyDecisionRollupsTable.watchDurationSec.sum()
    val bpSum = MonthlyDecisionRollupsTable.completionPercentBp.sum()
    val row =
        MonthlyDecisionRollupsTable
            .select(playSum, watchSum, bpSum)
            .where { MonthlyDecisionRollupsTable.serverId eq serverId }
            .singleOrNull()
    return ServerRollupTotals(
        playCount = row?.get(playSum) ?: 0L,
        watchDurationSec = row?.get(watchSum) ?: 0L,
        completionPercentBp = row?.get(bpSum) ?: 0L,
    )
}

internal fun applyRollupStateAfterServerDelete(deletedTotals: ServerRollupTotals?) {
    if (deletedTotals == null) return
    val current =
        StatsRollupStateTable
            .selectAll()
            .where { StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }
            .singleOrNull()
            ?: return
    val newCount = (current[StatsRollupStateTable.historyRowCount] - deletedTotals.playCount).coerceAtLeast(0L)
    val newWatched = (current[StatsRollupStateTable.historySumWatchedSec] - deletedTotals.watchDurationSec).coerceAtLeast(0L)
    val newCompletionBp = (current[StatsRollupStateTable.historySumCompletionBp] - deletedTotals.completionPercentBp).coerceAtLeast(0L)
    val newMaxStopped =
        if (newCount == 0L) {
            null
        } else {
            val maxExpr = PlaybackHistoryTable.stoppedAtMs.max()
            PlaybackHistoryTable.select(maxExpr).singleOrNull()?.get(maxExpr)
        }
    StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
        it[historyRowCount] = newCount
        it[historyMaxStoppedAtMs] = newMaxStopped
        it[historySumWatchedSec] = newWatched
        it[historySumCompletionBp] = newCompletionBp
    }
}

private fun updateRollupStateOnInsert(
    insertedCount: Long,
    batchMaxStoppedAtMs: Long,
    deltaWatchedSec: Long,
    deltaCompletionBp: Long,
) {
    val current =
        StatsRollupStateTable
            .selectAll()
            .where { StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }
            .singleOrNull()
            ?: return
    val currentMax = current[StatsRollupStateTable.historyMaxStoppedAtMs]
    val newMax = if (currentMax == null || batchMaxStoppedAtMs > currentMax) batchMaxStoppedAtMs else currentMax
    StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
        it[historyRowCount] = current[StatsRollupStateTable.historyRowCount] + insertedCount
        it[historyMaxStoppedAtMs] = newMax
        it[historySumWatchedSec] = current[StatsRollupStateTable.historySumWatchedSec] + deltaWatchedSec
        it[historySumCompletionBp] = current[StatsRollupStateTable.historySumCompletionBp] + deltaCompletionBp
    }
}

private fun updateRollupStateOnMerge(
    previous: PlaybackHistoryRecord,
    after: PlaybackHistoryRecord,
) {
    val current =
        StatsRollupStateTable
            .selectAll()
            .where { StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }
            .singleOrNull()
            ?: return
    val deltaWatched = after.watchedDurationSec.toLong() - previous.watchedDurationSec.toLong()
    val deltaCompletionBp = completionPercentToBp(after.completionPercent) - completionPercentToBp(previous.completionPercent)
    val currentMax = current[StatsRollupStateTable.historyMaxStoppedAtMs]
    val newMax =
        when {
            currentMax == null || after.stoppedAtMs >= currentMax -> after.stoppedAtMs
            previous.stoppedAtMs == currentMax && after.stoppedAtMs < previous.stoppedAtMs -> {
                val maxExpr = PlaybackHistoryTable.stoppedAtMs.max()
                PlaybackHistoryTable.select(maxExpr).singleOrNull()?.get(maxExpr)
            }
            else -> currentMax
        }
    StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
        it[historyMaxStoppedAtMs] = newMax
        it[historySumWatchedSec] = current[StatsRollupStateTable.historySumWatchedSec] + deltaWatched
        it[historySumCompletionBp] = current[StatsRollupStateTable.historySumCompletionBp] + deltaCompletionBp
    }
}

private fun isStatsRollupStateInSync(): Boolean {
    val state =
        StatsRollupStateTable
            .selectAll()
            .where { StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }
            .singleOrNull()
            ?: return false
    if (state[StatsRollupStateTable.rollupVersion] != STATS_ROLLUP_VERSION) return false

    val countExpr = PlaybackHistoryTable.id.count()
    val maxStoppedExpr = PlaybackHistoryTable.stoppedAtMs.max()
    val sumWatchedExpr = PlaybackHistoryTable.watchedDurationSec.castTo(LongColumnType()).sum()
    val historyRow = PlaybackHistoryTable.select(countExpr, maxStoppedExpr, sumWatchedExpr).single()
    val historyCount = historyRow[countExpr]
    val historyMaxStopped = historyRow[maxStoppedExpr]
    val historySumWatched = historyRow[sumWatchedExpr] ?: 0L

    val stateMatchesHistory =
        state[StatsRollupStateTable.historyRowCount] == historyCount &&
            state[StatsRollupStateTable.historyMaxStoppedAtMs] == historyMaxStopped &&
            state[StatsRollupStateTable.historySumWatchedSec] == historySumWatched
    if (!stateMatchesHistory) return false

    val decCountExpr = MonthlyDecisionRollupsTable.playCount.sum()
    val decWatchedExpr = MonthlyDecisionRollupsTable.watchDurationSec.sum()
    val decBpExpr = MonthlyDecisionRollupsTable.completionPercentBp.sum()
    val decRow = MonthlyDecisionRollupsTable.select(decCountExpr, decWatchedExpr, decBpExpr).single()
    val decMatches =
        (decRow[decCountExpr] ?: 0L) == historyCount &&
            (decRow[decWatchedExpr] ?: 0L) == historySumWatched &&
            (decRow[decBpExpr] ?: 0L) == state[StatsRollupStateTable.historySumCompletionBp]
    if (!decMatches) return false

    val dailyCountExpr = DailyPlaybackRollupsTable.playCount.sum()
    val dailyWatchedExpr = DailyPlaybackRollupsTable.watchDurationSec.sum()
    val dailyRow = DailyPlaybackRollupsTable.select(dailyCountExpr, dailyWatchedExpr).single()
    if ((dailyRow[dailyCountExpr] ?: 0L) != historyCount ||
        (dailyRow[dailyWatchedExpr] ?: 0L) != historySumWatched
    ) {
        return false
    }

    return areMediaRollupTablesInSync()
}

private fun areMediaRollupTablesInSync(): Boolean {
    val mmPlays = MonthlyMediaRollupsTable.playCount.sum()
    val mmCompleted = MonthlyMediaRollupsTable.completedPlays.sum()
    val mmRatioBp = MonthlyMediaRollupsTable.watchRatioBp.sum()
    val mmRow = MonthlyMediaRollupsTable.select(mmPlays, mmCompleted, mmRatioBp).single()
    val mmPlayTotal = mmRow[mmPlays] ?: 0L
    val mmCompletedTotal = mmRow[mmCompleted] ?: 0L
    val mmRatioTotal = mmRow[mmRatioBp] ?: 0L

    val smPlays = ServerMonthlyMediaRollupsTable.playCount.sum()
    val smCompleted = ServerMonthlyMediaRollupsTable.completedPlays.sum()
    val smRatioBp = ServerMonthlyMediaRollupsTable.watchRatioBp.sum()
    val smRow = ServerMonthlyMediaRollupsTable.select(smPlays, smCompleted, smRatioBp).single()
    if ((smRow[smPlays] ?: 0L) != mmPlayTotal ||
        (smRow[smCompleted] ?: 0L) != mmCompletedTotal ||
        (smRow[smRatioBp] ?: 0L) != mmRatioTotal
    ) {
        return false
    }

    val ymPlays = YearlyMediaRollupsTable.playCount.sum()
    val ymCompleted = YearlyMediaRollupsTable.completedPlays.sum()
    val ymRatioBp = YearlyMediaRollupsTable.watchRatioBp.sum()
    val ymRow = YearlyMediaRollupsTable.select(ymPlays, ymCompleted, ymRatioBp).single()
    return (ymRow[ymPlays] ?: 0L) == mmPlayTotal &&
        (ymRow[ymCompleted] ?: 0L) == mmCompletedTotal &&
        (ymRow[ymRatioBp] ?: 0L) == mmRatioTotal
}

internal fun reconcileStatsRollupsInTransaction(
    nowMs: Long,
    flushThreshold: Int = REBUILD_FLUSH_THRESHOLD,
): Boolean {
    if (isStatsRollupStateInSync()) {
        return false
    }

    DailyPlaybackRollupsTable.deleteAll()
    MonthlyDecisionRollupsTable.deleteAll()
    MonthlyDimensionRollupsTable.deleteAll()
    MonthlyMediaRollupsTable.deleteAll()
    ServerMonthlyMediaRollupsTable.deleteAll()
    YearlyMediaRollupsTable.deleteAll()

    val batch = StatsRollupDeltaBatch()
    var rebuiltCount = 0L
    var rebuiltMaxStopped: Long? = null
    var rebuiltSumWatched = 0L
    var rebuiltSumCompletionBp = 0L
    var hasFlushed = false

    val query =
        playbackHistoryWithDimensions()
            .select(
                PlaybackHistoryTable.serverId,
                PlaybackHistoryTable.userId,
                PlaybackHistoryTable.mediaType,
                PlaybackHistoryTable.title,
                PlaybackHistoryTable.grandparentTitle,
                PlaybackHistoryTable.year,
                PlaybackHistoryTable.librarySectionKey,
                PlaybackHistoryTable.durationMs,
                PlaybackHistoryTable.watchedDurationSec,
                PlaybackHistoryTable.completionPercent,
                PlaybackHistoryTable.isWatched,
                PlaybackHistoryTable.streamDecision,
                PlaybackHistoryTable.videoDecision,
                PlaybackHistoryTable.audioDecision,
                PlaybackHistoryTable.hwTranscode,
                PlaybackHistoryTable.playerPlatform,
                PlaybackHistoryTable.playerProduct,
                PlaybackHistoryTable.playerName,
                PlaybackHistoryTable.stoppedAtMs,
                HistoryMediaDimTable.id,
                HistoryMediaDimTable.mediaType,
                HistoryMediaDimTable.title,
                HistoryMediaDimTable.grandparentTitle,
                HistoryMediaDimTable.year,
                HistoryMediaDimTable.librarySectionKey,
                HistoryMediaDimTable.durationMs,
                HistoryStreamProfileDimTable.id,
                HistoryStreamProfileDimTable.streamDecision,
                HistoryStreamProfileDimTable.videoDecision,
                HistoryStreamProfileDimTable.audioDecision,
                HistoryStreamProfileDimTable.hwTranscode,
                HistoryDeviceDimTable.id,
                HistoryDeviceDimTable.playerPlatform,
                HistoryDeviceDimTable.playerProduct,
                HistoryDeviceDimTable.playerName,
            ).fetchSize(REBUILD_STREAM_FETCH_SIZE)

    for (row in query) {
        val watchedSec = row[PlaybackHistoryTable.watchedDurationSec]
        val completionPercent = row[PlaybackHistoryTable.completionPercent]
        val stoppedAtMs = row[PlaybackHistoryTable.stoppedAtMs]
        val hasMedia = row.getOrNull(HistoryMediaDimTable.id) != null
        val hasProfile = row.getOrNull(HistoryStreamProfileDimTable.id) != null
        val hasDevice = row.getOrNull(HistoryDeviceDimTable.id) != null
        batch.addRow(
            serverId = row[PlaybackHistoryTable.serverId],
            userId = row[PlaybackHistoryTable.userId],
            mediaType = if (hasMedia) row[HistoryMediaDimTable.mediaType] else row[PlaybackHistoryTable.mediaType],
            title = if (hasMedia) row[HistoryMediaDimTable.title] else row[PlaybackHistoryTable.title],
            grandparentTitle = if (hasMedia) row[HistoryMediaDimTable.grandparentTitle] else row[PlaybackHistoryTable.grandparentTitle],
            year = if (hasMedia) row[HistoryMediaDimTable.year] else row[PlaybackHistoryTable.year],
            librarySectionKey = if (hasMedia) row[HistoryMediaDimTable.librarySectionKey] else row[PlaybackHistoryTable.librarySectionKey],
            durationMs = if (hasMedia) row[HistoryMediaDimTable.durationMs] else row[PlaybackHistoryTable.durationMs],
            watchedDurationSec = watchedSec,
            completionPercent = completionPercent,
            isWatched = row[PlaybackHistoryTable.isWatched],
            streamDecision =
                if (hasProfile) row[HistoryStreamProfileDimTable.streamDecision] else row[PlaybackHistoryTable.streamDecision],
            hwTranscode = if (hasProfile) row[HistoryStreamProfileDimTable.hwTranscode] else row[PlaybackHistoryTable.hwTranscode],
            playerPlatform = if (hasDevice) row[HistoryDeviceDimTable.playerPlatform] else row[PlaybackHistoryTable.playerPlatform],
            playerProduct = if (hasDevice) row[HistoryDeviceDimTable.playerProduct] else row[PlaybackHistoryTable.playerProduct],
            playerName = if (hasDevice) row[HistoryDeviceDimTable.playerName] else row[PlaybackHistoryTable.playerName],
            stoppedAtMs = stoppedAtMs,
            sign = 1,
            videoDecision = if (hasProfile) row[HistoryStreamProfileDimTable.videoDecision] else row[PlaybackHistoryTable.videoDecision],
            audioDecision = if (hasProfile) row[HistoryStreamProfileDimTable.audioDecision] else row[PlaybackHistoryTable.audioDecision],
        )
        rebuiltCount++
        val currentMax = rebuiltMaxStopped
        if (currentMax == null || stoppedAtMs > currentMax) {
            rebuiltMaxStopped = stoppedAtMs
        }
        rebuiltSumWatched += watchedSec.toLong()
        rebuiltSumCompletionBp += completionPercentToBp(completionPercent)

        if (batch.entryCount >= flushThreshold) {
            batch.applyToDatabase(insertOnly = !hasFlushed)
            hasFlushed = true
            batch.clear()
        }
    }

    if (batch.entryCount > 0) {
        batch.applyToDatabase(insertOnly = !hasFlushed)
        batch.clear()
    }

    StatsRollupStateTable.upsert(StatsRollupStateTable.id) {
        it[id] = STATS_ROLLUP_STATE_ID
        it[rollupVersion] = STATS_ROLLUP_VERSION
        it[historyRowCount] = rebuiltCount
        it[historyMaxStoppedAtMs] = rebuiltMaxStopped
        it[historySumWatchedSec] = rebuiltSumWatched
        it[historySumCompletionBp] = rebuiltSumCompletionBp
        it[reconciledAtMs] = nowMs
    }
    return true
}
