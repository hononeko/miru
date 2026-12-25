@file:Suppress("TooManyFunctions")

package app.hononeko.miru.persistence.rollup

import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.exposed.getNullableInt
import app.hononeko.miru.persistence.exposed.getNullableLong
import app.hononeko.miru.analytics.rollup.MILLIS_PER_UTC_DAY
import app.hononeko.miru.analytics.rollup.MILLIS_PER_UTC_HOUR
import app.hononeko.miru.analytics.rollup.MONTHS_PER_YEAR
import app.hononeko.miru.analytics.rollup.completionPercentToBp
import app.hononeko.miru.analytics.rollup.rollupUtcDay
import app.hononeko.miru.analytics.rollup.rollupUtcHour
import app.hononeko.miru.analytics.rollup.rollupUtcMonth
import app.hononeko.miru.analytics.rollup.utcMonthEndMs
import app.hononeko.miru.analytics.rollup.utcMonthStartMs
import app.hononeko.miru.analytics.rollup.watchRatioToBp
import app.hononeko.miru.domain.EffectiveStreamDecision
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.PlayerPlatformNormalizer
import app.hononeko.miru.domain.classifyStreamDecision
import app.hononeko.miru.domain.formatPlatformKey
import app.hononeko.miru.domain.formatPlayerPlatformKey
import app.hononeko.miru.domain.normalizeClientKey
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.table.DailyPlaybackRollupsTable
import app.hononeko.miru.persistence.table.HourlyPlaybackRollupsTable
import app.hononeko.miru.persistence.table.MonthlyDecisionRollupsTable
import app.hononeko.miru.persistence.table.MonthlyDimensionRollupsTable
import app.hononeko.miru.persistence.table.MonthlyMediaRollupsTable
import app.hononeko.miru.persistence.table.MonthlyStreamTechRollupsTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import app.hononeko.miru.persistence.table.ServerHourlyPlaybackRollupsTable
import app.hononeko.miru.persistence.table.ServerMonthlyMediaRollupsTable
import app.hononeko.miru.persistence.table.StatsRollupStateTable
import app.hononeko.miru.persistence.table.YearlyMediaRollupsTable
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.castTo
import org.jetbrains.exposed.v1.core.coalesce
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.core.statements.UpdateStatement
import org.jetbrains.exposed.v1.core.statements.UpsertBuilder
import org.jetbrains.exposed.v1.core.sum
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.batchUpsert
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.sql.Connection
import java.sql.ResultSet
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import java.time.LocalDate
import java.util.Locale

const val STATS_ROLLUP_VERSION = 10
internal const val STATS_ROLLUP_STATE_ID = 1

internal fun effectiveCompletionPercentBp(
    mediaType: String?,
    completionPercent: Double,
): Long = if (MediaPlaybackSemantics.supportsCompletionPercent(mediaType)) completionPercentToBp(completionPercent) else 0L
internal const val ROLLUP_DIM_PLATFORM = "platform"
internal const val ROLLUP_DIM_CLIENT = "client"
internal const val ROLLUP_DIM_LIBRARY = "library"
internal const val ROLLUP_DIM_PLAYER_PLATFORM = "player_platform"
internal const val ROLLUP_DIM_COMPLETION_EXCLUDED = "completion_excluded"
private const val ROLLUP_UPSERT_BATCH_SIZE = 1_024
private const val REBUILD_STREAM_FETCH_SIZE = 5_000
internal const val REBUILD_FLUSH_THRESHOLD = 250_000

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

internal data class HourlyRangeSplit(
    val isEmpty: Boolean,
    val partialStart: TimeRange?,
    val fullFromHour: Long?,
    val fullToHour: Long?,
    val hasFullHours: Boolean,
    val partialEnd: TimeRange?,
) {
    val isFullHoursOnly: Boolean
        get() = hasFullHours && partialStart == null && partialEnd == null
}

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

internal fun splitRangeByUtcHour(
    fromMs: Long?,
    toMs: Long?,
): HourlyRangeSplit {
    if (fromMs != null && toMs != null && fromMs > toMs) {
        return HourlyRangeSplit(true, null, null, null, false, null)
    }
    if (fromMs == null && toMs == null) {
        return HourlyRangeSplit(false, null, null, null, true, null)
    }
    if (fromMs != null && toMs == null) {
        val startHour = rollupUtcHour(fromMs)
        val isHourStart = Math.floorMod(fromMs, MILLIS_PER_UTC_HOUR) == 0L
        return if (isHourStart) {
            HourlyRangeSplit(false, null, startHour, null, true, null)
        } else {
            val startHourEndMs = (startHour + 1L) * MILLIS_PER_UTC_HOUR - 1L
            HourlyRangeSplit(false, TimeRange(fromMs, startHourEndMs), startHour + 1L, null, true, null)
        }
    }
    if (fromMs == null && toMs != null) {
        val endHour = rollupUtcHour(toMs)
        val isHourEnd = Math.floorMod(toMs, MILLIS_PER_UTC_HOUR) == MILLIS_PER_UTC_HOUR - 1L
        return if (isHourEnd) {
            HourlyRangeSplit(false, null, null, endHour, true, null)
        } else {
            val endHourStartMs = endHour * MILLIS_PER_UTC_HOUR
            HourlyRangeSplit(false, null, null, endHour - 1L, true, TimeRange(endHourStartMs, toMs))
        }
    }
    val startMs = checkNotNull(fromMs)
    val endMs = checkNotNull(toMs)
    val startHour = rollupUtcHour(startMs)
    val endHour = rollupUtcHour(endMs)
    val isHourStart = Math.floorMod(startMs, MILLIS_PER_UTC_HOUR) == 0L
    val isHourEnd = Math.floorMod(endMs, MILLIS_PER_UTC_HOUR) == MILLIS_PER_UTC_HOUR - 1L
    if (startHour == endHour) {
        return if (isHourStart && isHourEnd) {
            HourlyRangeSplit(false, null, startHour, endHour, true, null)
        } else {
            HourlyRangeSplit(false, TimeRange(startMs, endMs), null, null, false, null)
        }
    }
    val partialStart = if (isHourStart) null else TimeRange(startMs, (startHour + 1L) * MILLIS_PER_UTC_HOUR - 1L)
    val partialEnd = if (isHourEnd) null else TimeRange(endHour * MILLIS_PER_UTC_HOUR, endMs)
    val fullFrom = if (isHourStart) startHour else startHour + 1L
    val fullTo = if (isHourEnd) endHour else endHour - 1L
    return HourlyRangeSplit(
        isEmpty = false,
        partialStart = partialStart,
        fullFromHour = if (fullFrom <= fullTo) fullFrom else null,
        fullToHour = if (fullFrom <= fullTo) fullTo else null,
        hasFullHours = fullFrom <= fullTo,
        partialEnd = partialEnd,
    )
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

internal data class HourlyPlaybackKey(
    val utcHour: Long,
    val serverId: String,
    val userId: String,
) : Comparable<HourlyPlaybackKey> {
    override fun compareTo(other: HourlyPlaybackKey): Int {
        var cmp = utcHour.compareTo(other.utcHour)
        if (cmp != 0) return cmp
        cmp = serverId.compareTo(other.serverId)
        if (cmp != 0) return cmp
        return userId.compareTo(other.userId)
    }
}

internal data class ServerHourlyPlaybackKey(
    val utcHour: Long,
    val serverId: String,
) : Comparable<ServerHourlyPlaybackKey> {
    override fun compareTo(other: ServerHourlyPlaybackKey): Int {
        val cmp = utcHour.compareTo(other.utcHour)
        if (cmp != 0) return cmp
        return serverId.compareTo(other.serverId)
    }
}

internal data class MonthlyStreamTechKey(
    val utcMonth: Int,
    val serverId: String,
    val userId: String,
    val deviceDimId: Int,
    val streamProfileDimId: Int,
) : Comparable<MonthlyStreamTechKey> {
    override fun compareTo(other: MonthlyStreamTechKey): Int {
        var cmp = utcMonth.compareTo(other.utcMonth)
        if (cmp != 0) return cmp
        cmp = serverId.compareTo(other.serverId)
        if (cmp != 0) return cmp
        cmp = userId.compareTo(other.userId)
        if (cmp != 0) return cmp
        cmp = deviceDimId.compareTo(other.deviceDimId)
        if (cmp != 0) return cmp
        return streamProfileDimId.compareTo(other.streamProfileDimId)
    }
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
    var mediaEntityId: Long? = null,
) {
    fun isZero(): Boolean =
        playCount == 0L && watchDurationSec == 0L && completedPlays == 0L && watchRatioBp == 0L && mediaEntityId == null
}

internal class StatsRollupDeltaBatch {
    private val dailyPlayback = HashMap<DailyPlaybackKey, CountDurationDelta>()
    private val hourlyPlayback = HashMap<HourlyPlaybackKey, CountDurationDelta>()
    private val serverHourlyPlayback = HashMap<ServerHourlyPlaybackKey, CountDurationDelta>()
    private val monthlyStreamTech = HashMap<MonthlyStreamTechKey, CountDurationDelta>()
    private val monthlyDecision = HashMap<MonthlyDecisionKey, DecisionDelta>()
    private val monthlyDimension = HashMap<MonthlyDimensionKey, CountDurationDelta>()
    private val monthlyMedia = HashMap<MonthlyMediaKey, MediaRollupDelta>()
    private val serverMonthlyMedia = HashMap<ServerMonthlyMediaKey, MediaRollupDelta>()
    private val yearlyMedia = HashMap<YearlyMediaKey, MediaRollupDelta>()

    val entryCount: Int
        get() =
            dailyPlayback.size +
                hourlyPlayback.size +
                serverHourlyPlayback.size +
                monthlyStreamTech.size +
                monthlyDecision.size +
                monthlyDimension.size +
                monthlyMedia.size +
                serverMonthlyMedia.size +
                yearlyMedia.size

    fun addRecord(
        record: PlaybackHistoryRecord,
        sign: Int = 1,
        deviceDimId: Int? = null,
        streamProfileDimId: Int? = null,
        mediaEntityId: Long? = null,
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
            hwTranscode = record.streamTech.hwTranscode,
            playerPlatform = record.player.playerPlatform,
            playerProduct = record.player.playerProduct,
            playerName = record.player.playerName,
            stoppedAtMs = record.stoppedAtMs,
            sign = sign,
            videoDecision = record.streamTech.videoDecision,
            audioDecision = record.streamTech.audioDecision,
            deviceDimId = deviceDimId,
            streamProfileDimId = streamProfileDimId,
            mediaEntityId = mediaEntityId,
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
        deviceDimId: Int? = null,
        streamProfileDimId: Int? = null,
        mediaEntityId: Long? = null,
    ) {
        val factor = sign.toLong()
        val utcHour = rollupUtcHour(stoppedAtMs)
        val utcDay = rollupUtcDay(stoppedAtMs)
        val date = LocalDate.ofEpochDay(utcDay)
        val utcYear = date.year
        val utcMonth = utcYear * MONTHS_PER_YEAR + (date.monthValue - 1)
        val duration = watchedDurationSec.toLong() * factor
        val normalizedMediaType = mediaType.lowercase()
        val effectiveDecision =
            classifyStreamDecision(streamDecision, videoDecision, audioDecision, hwTranscode, normalizedMediaType)
        val completedDelta = if (isWatched) factor else 0L
        val completionBpDelta = effectiveCompletionPercentBp(normalizedMediaType, completionPercent) * factor

        val playbackDelta = dailyPlayback.getOrPut(DailyPlaybackKey(utcDay, serverId, userId)) { CountDurationDelta() }
        playbackDelta.playCount += factor
        playbackDelta.watchDurationSec += duration

        val hourlyDelta = hourlyPlayback.getOrPut(HourlyPlaybackKey(utcHour, serverId, userId)) { CountDurationDelta() }
        hourlyDelta.playCount += factor
        hourlyDelta.watchDurationSec += duration

        val serverHourlyDelta = serverHourlyPlayback.getOrPut(ServerHourlyPlaybackKey(utcHour, serverId)) { CountDurationDelta() }
        serverHourlyDelta.playCount += factor
        serverHourlyDelta.watchDurationSec += duration

        if (deviceDimId != null && streamProfileDimId != null) {
            val techKey = MonthlyStreamTechKey(utcMonth, serverId, userId, deviceDimId, streamProfileDimId)
            val techDelta = monthlyStreamTech.getOrPut(techKey) { CountDurationDelta() }
            techDelta.playCount += factor
            techDelta.watchDurationSec += duration
        }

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

        addDimensionsForRow(
            utcMonth = utcMonth,
            serverId = serverId,
            userId = userId,
            mediaType = normalizedMediaType,
            playerPlatform = playerPlatform,
            playerProduct = playerProduct,
            playerName = playerName,
            librarySectionKey = librarySectionKey,
            factor = factor,
            duration = duration,
        )

        val mediaKey = MediaPlaybackSemantics.rollupGroupKey(normalizedMediaType, title, grandparentTitle, year)
        if (mediaKey != null) {
            val isNonVod = !MediaPlaybackSemantics.isVodForPatternsAndRewatches(normalizedMediaType)
            val mediaDuration = if (isNonVod) watchedDurationSec.coerceAtLeast(0).toLong() * factor else duration
            val mediaCompletedDelta = if (isNonVod) 0L else completedDelta
            val watchRatioBpDelta = if (isNonVod) 0L else watchRatioToBp(watchedDurationSec, durationMs, isWatched) * factor
            addMediaRollupDeltas(
                utcMonth = utcMonth,
                utcYear = utcYear,
                serverId = serverId,
                userId = userId,
                mediaType = normalizedMediaType,
                mediaKey = mediaKey,
                factor = factor,
                duration = mediaDuration,
                completedDelta = mediaCompletedDelta,
                watchRatioBpDelta = watchRatioBpDelta,
                mediaEntityId = mediaEntityId,
            )
        }
    }

    private fun addDimensionsForRow(
        utcMonth: Int,
        serverId: String,
        userId: String,
        mediaType: String,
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
        if (!(MediaPlaybackSemantics.isLiveTv(mediaType) && libraryKey.isEmpty())) {
            addDimensionDelta(utcMonth, serverId, userId, ROLLUP_DIM_LIBRARY, libraryKey, factor, duration)
        }
        if (!MediaPlaybackSemantics.supportsCompletionPercent(mediaType)) {
            val normalizedType = mediaType.trim().lowercase(Locale.ROOT)
            addDimensionDelta(utcMonth, serverId, userId, ROLLUP_DIM_COMPLETION_EXCLUDED, normalizedType, factor, duration)
        }
    }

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
        mediaEntityId: Long?,
    ) {
        val monthlyDelta = monthlyMedia.getOrPut(MonthlyMediaKey(utcMonth, serverId, userId, mediaType, mediaKey)) { MediaRollupDelta() }
        monthlyDelta.playCount += factor
        monthlyDelta.watchDurationSec += duration
        monthlyDelta.completedPlays += completedDelta
        monthlyDelta.watchRatioBp += watchRatioBpDelta
        if (factor > 0L && mediaEntityId != null) monthlyDelta.mediaEntityId = mediaEntityId

        val serverMonthlyDelta =
            serverMonthlyMedia.getOrPut(ServerMonthlyMediaKey(utcMonth, serverId, mediaType, mediaKey)) { MediaRollupDelta() }
        serverMonthlyDelta.playCount += factor
        serverMonthlyDelta.watchDurationSec += duration
        serverMonthlyDelta.completedPlays += completedDelta
        serverMonthlyDelta.watchRatioBp += watchRatioBpDelta
        if (factor > 0L && mediaEntityId != null) serverMonthlyDelta.mediaEntityId = mediaEntityId

        val yearlyDelta = yearlyMedia.getOrPut(YearlyMediaKey(utcYear, serverId, mediaType, mediaKey)) { MediaRollupDelta() }
        yearlyDelta.playCount += factor
        yearlyDelta.watchDurationSec += duration
        yearlyDelta.completedPlays += completedDelta
        yearlyDelta.watchRatioBp += watchRatioBpDelta
        if (factor > 0L && mediaEntityId != null) yearlyDelta.mediaEntityId = mediaEntityId
    }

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
        hourlyPlayback.clear()
        serverHourlyPlayback.clear()
        monthlyStreamTech.clear()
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
        applyRollupDeltas(DAILY_PLAYBACK_DELTA_SPEC, dailyPlayback, insertOnly)
        applyRollupDeltas(HOURLY_PLAYBACK_DELTA_SPEC, hourlyPlayback, insertOnly)
        applyRollupDeltas(SERVER_HOURLY_PLAYBACK_DELTA_SPEC, serverHourlyPlayback, insertOnly)
        applyRollupDeltas(MONTHLY_STREAM_TECH_DELTA_SPEC, monthlyStreamTech, insertOnly)
        applyRollupDeltas(MONTHLY_DECISION_DELTA_SPEC, monthlyDecision, insertOnly)
        applyRollupDeltas(MONTHLY_DIMENSION_DELTA_SPEC, monthlyDimension, insertOnly)
        applyRollupDeltas(MONTHLY_MEDIA_DELTA_SPEC, monthlyMedia, insertOnly)
        applyRollupDeltas(SERVER_MONTHLY_MEDIA_DELTA_SPEC, serverMonthlyMedia, insertOnly)
        applyRollupDeltas(YEARLY_MEDIA_DELTA_SPEC, yearlyMedia, insertOnly)
    }
}

/**
 * Declarative descriptor for applying batched positive upserts and non-positive decrements/cleanup
 * against a single stats rollup table in strict composite-PK order across both SQLite and PostgreSQL.
 */
@Suppress("LongParameterList")
internal class RollupTableDeltaSpec<T : Table, K : Comparable<K>, V>(
    val table: T,
    val keys: Array<Column<*>>,
    val playCountColumn: Column<Long>,
    val isZero: (V) -> Boolean,
    val playCountDelta: (V) -> Long,
    val populate: UpdateBuilder<*>.(K, V) -> Unit,
    val onConflictUpdate: UpsertBuilder.(UpdateStatement) -> Unit,
    val pkCondition: (K) -> Op<Boolean>,
    val applyNonPositiveUpdate: UpdateStatement.(V) -> Unit,
)

internal fun <T : Table, K : Comparable<K>, V> applyRollupDeltas(
    spec: RollupTableDeltaSpec<T, K, V>,
    source: Map<K, V>,
    insertOnly: Boolean,
) {
    if (source.isEmpty()) return
    val (positive, nonPositive) = partitionSortedDeltas(source, spec.isZero) { spec.playCountDelta(it) > 0L }
    for (chunk in positive.chunked(ROLLUP_UPSERT_BATCH_SIZE)) {
        if (insertOnly) {
            spec.table.batchInsert(data = chunk, shouldReturnGeneratedValues = false) { (key, delta) ->
                spec.populate(this, key, delta)
            }
        } else {
            spec.table.batchUpsert(
                data = chunk,
                keys = spec.keys,
                onUpdate = { stmt -> spec.onConflictUpdate(this, stmt) },
                shouldReturnGeneratedValues = false,
            ) { (key, delta) ->
                spec.populate(this, key, delta)
            }
        }
    }
    for ((key, delta) in nonPositive) {
        val pkCond = spec.pkCondition(key)
        spec.table.update({ pkCond }) { stmt ->
            spec.applyNonPositiveUpdate(stmt, delta)
        }
        if (spec.playCountDelta(delta) < 0L) {
            spec.table.deleteWhere { pkCond and (spec.playCountColumn lessEq 0L) }
        }
    }
}

private fun <K : Comparable<K>, V> partitionSortedDeltas(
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

private fun <T : Table, K : Comparable<K>> countDurationDeltaSpec(
    table: T,
    keys: Array<Column<*>>,
    playCountColumn: Column<Long>,
    watchDurationSecColumn: Column<Long>,
    populateKey: UpdateBuilder<*>.(K) -> Unit,
    pkCondition: (K) -> Op<Boolean>,
): RollupTableDeltaSpec<T, K, CountDurationDelta> =
    RollupTableDeltaSpec(
        table = table,
        keys = keys,
        playCountColumn = playCountColumn,
        isZero = CountDurationDelta::isZero,
        playCountDelta = { it.playCount },
        populate = { key, delta ->
            populateKey(key)
            this[playCountColumn] = delta.playCount
            this[watchDurationSecColumn] = delta.watchDurationSec
        },
        onConflictUpdate = { stmt ->
            stmt[playCountColumn] = playCountColumn + insertValue(playCountColumn)
            stmt[watchDurationSecColumn] = watchDurationSecColumn + insertValue(watchDurationSecColumn)
        },
        pkCondition = pkCondition,
        applyNonPositiveUpdate = { delta ->
            this[playCountColumn] = playCountColumn + delta.playCount
            this[watchDurationSecColumn] = watchDurationSecColumn + delta.watchDurationSec
        },
    )

@Suppress("LongParameterList")
private fun <T : Table, K : Comparable<K>> mediaRollupDeltaSpec(
    table: T,
    keys: Array<Column<*>>,
    playCountColumn: Column<Long>,
    watchDurationSecColumn: Column<Long>,
    completedPlaysColumn: Column<Long>,
    watchRatioBpColumn: Column<Long>,
    mediaEntityIdColumn: Column<Long?>,
    populateKey: UpdateBuilder<*>.(K) -> Unit,
    pkCondition: (K) -> Op<Boolean>,
): RollupTableDeltaSpec<T, K, MediaRollupDelta> =
    RollupTableDeltaSpec(
        table = table,
        keys = keys,
        playCountColumn = playCountColumn,
        isZero = MediaRollupDelta::isZero,
        playCountDelta = { it.playCount },
        populate = { key, delta ->
            populateKey(key)
            this[playCountColumn] = delta.playCount
            this[watchDurationSecColumn] = delta.watchDurationSec
            this[completedPlaysColumn] = delta.completedPlays
            this[watchRatioBpColumn] = delta.watchRatioBp
            this[mediaEntityIdColumn] = delta.mediaEntityId
        },
        onConflictUpdate = { stmt ->
            stmt[playCountColumn] = playCountColumn + insertValue(playCountColumn)
            stmt[watchDurationSecColumn] = watchDurationSecColumn + insertValue(watchDurationSecColumn)
            stmt[completedPlaysColumn] = completedPlaysColumn + insertValue(completedPlaysColumn)
            stmt[watchRatioBpColumn] = watchRatioBpColumn + insertValue(watchRatioBpColumn)
            stmt[mediaEntityIdColumn] = coalesce(insertValue(mediaEntityIdColumn), mediaEntityIdColumn)
        },
        pkCondition = pkCondition,
        applyNonPositiveUpdate = { delta ->
            this[playCountColumn] = playCountColumn + delta.playCount
            this[watchDurationSecColumn] = watchDurationSecColumn + delta.watchDurationSec
            this[completedPlaysColumn] = completedPlaysColumn + delta.completedPlays
            this[watchRatioBpColumn] = watchRatioBpColumn + delta.watchRatioBp
            if (delta.mediaEntityId != null) {
                this[mediaEntityIdColumn] = delta.mediaEntityId
            }
        },
    )

private val DAILY_PLAYBACK_DELTA_SPEC =
    countDurationDeltaSpec<DailyPlaybackRollupsTable, DailyPlaybackKey>(
        table = DailyPlaybackRollupsTable,
        keys = arrayOf(DailyPlaybackRollupsTable.utcDay, DailyPlaybackRollupsTable.serverId, DailyPlaybackRollupsTable.userId),
        playCountColumn = DailyPlaybackRollupsTable.playCount,
        watchDurationSecColumn = DailyPlaybackRollupsTable.watchDurationSec,
        populateKey = { key ->
            this[DailyPlaybackRollupsTable.utcDay] = key.utcDay
            this[DailyPlaybackRollupsTable.serverId] = key.serverId
            this[DailyPlaybackRollupsTable.userId] = key.userId
        },
        pkCondition = { key ->
            (DailyPlaybackRollupsTable.utcDay eq key.utcDay) and
                (DailyPlaybackRollupsTable.serverId eq key.serverId) and
                (DailyPlaybackRollupsTable.userId eq key.userId)
        },
    )

private val HOURLY_PLAYBACK_DELTA_SPEC =
    countDurationDeltaSpec<HourlyPlaybackRollupsTable, HourlyPlaybackKey>(
        table = HourlyPlaybackRollupsTable,
        keys = arrayOf(HourlyPlaybackRollupsTable.utcHour, HourlyPlaybackRollupsTable.serverId, HourlyPlaybackRollupsTable.userId),
        playCountColumn = HourlyPlaybackRollupsTable.playCount,
        watchDurationSecColumn = HourlyPlaybackRollupsTable.watchDurationSec,
        populateKey = { key ->
            this[HourlyPlaybackRollupsTable.utcHour] = key.utcHour
            this[HourlyPlaybackRollupsTable.serverId] = key.serverId
            this[HourlyPlaybackRollupsTable.userId] = key.userId
        },
        pkCondition = { key ->
            (HourlyPlaybackRollupsTable.utcHour eq key.utcHour) and
                (HourlyPlaybackRollupsTable.serverId eq key.serverId) and
                (HourlyPlaybackRollupsTable.userId eq key.userId)
        },
    )

private val SERVER_HOURLY_PLAYBACK_DELTA_SPEC =
    countDurationDeltaSpec<ServerHourlyPlaybackRollupsTable, ServerHourlyPlaybackKey>(
        table = ServerHourlyPlaybackRollupsTable,
        keys = arrayOf(ServerHourlyPlaybackRollupsTable.utcHour, ServerHourlyPlaybackRollupsTable.serverId),
        playCountColumn = ServerHourlyPlaybackRollupsTable.playCount,
        watchDurationSecColumn = ServerHourlyPlaybackRollupsTable.watchDurationSec,
        populateKey = { key ->
            this[ServerHourlyPlaybackRollupsTable.utcHour] = key.utcHour
            this[ServerHourlyPlaybackRollupsTable.serverId] = key.serverId
        },
        pkCondition = { key ->
            (ServerHourlyPlaybackRollupsTable.utcHour eq key.utcHour) and
                (ServerHourlyPlaybackRollupsTable.serverId eq key.serverId)
        },
    )

private val MONTHLY_STREAM_TECH_DELTA_SPEC =
    countDurationDeltaSpec<MonthlyStreamTechRollupsTable, MonthlyStreamTechKey>(
        table = MonthlyStreamTechRollupsTable,
        keys =
            arrayOf(
                MonthlyStreamTechRollupsTable.utcMonth,
                MonthlyStreamTechRollupsTable.serverId,
                MonthlyStreamTechRollupsTable.userId,
                MonthlyStreamTechRollupsTable.deviceDimId,
                MonthlyStreamTechRollupsTable.streamProfileDimId,
            ),
        playCountColumn = MonthlyStreamTechRollupsTable.playCount,
        watchDurationSecColumn = MonthlyStreamTechRollupsTable.watchDurationSec,
        populateKey = { key ->
            this[MonthlyStreamTechRollupsTable.utcMonth] = key.utcMonth
            this[MonthlyStreamTechRollupsTable.serverId] = key.serverId
            this[MonthlyStreamTechRollupsTable.userId] = key.userId
            this[MonthlyStreamTechRollupsTable.deviceDimId] = key.deviceDimId
            this[MonthlyStreamTechRollupsTable.streamProfileDimId] = key.streamProfileDimId
        },
        pkCondition = { key ->
            (MonthlyStreamTechRollupsTable.utcMonth eq key.utcMonth) and
                (MonthlyStreamTechRollupsTable.serverId eq key.serverId) and
                (MonthlyStreamTechRollupsTable.userId eq key.userId) and
                (MonthlyStreamTechRollupsTable.deviceDimId eq key.deviceDimId) and
                (MonthlyStreamTechRollupsTable.streamProfileDimId eq key.streamProfileDimId)
        },
    )

private val MONTHLY_DECISION_DELTA_SPEC =
    RollupTableDeltaSpec<MonthlyDecisionRollupsTable, MonthlyDecisionKey, DecisionDelta>(
        table = MonthlyDecisionRollupsTable,
        keys =
            arrayOf(
                MonthlyDecisionRollupsTable.utcMonth,
                MonthlyDecisionRollupsTable.serverId,
                MonthlyDecisionRollupsTable.userId,
                MonthlyDecisionRollupsTable.streamDecision,
                MonthlyDecisionRollupsTable.hwTranscode,
            ),
        playCountColumn = MonthlyDecisionRollupsTable.playCount,
        isZero = DecisionDelta::isZero,
        playCountDelta = { it.playCount },
        populate = { key, delta ->
            this[MonthlyDecisionRollupsTable.utcMonth] = key.utcMonth
            this[MonthlyDecisionRollupsTable.serverId] = key.serverId
            this[MonthlyDecisionRollupsTable.userId] = key.userId
            this[MonthlyDecisionRollupsTable.streamDecision] = key.streamDecision
            this[MonthlyDecisionRollupsTable.hwTranscode] = key.hwTranscode
            this[MonthlyDecisionRollupsTable.playCount] = delta.playCount
            this[MonthlyDecisionRollupsTable.watchDurationSec] = delta.watchDurationSec
            this[MonthlyDecisionRollupsTable.completedPlays] = delta.completedPlays
            this[MonthlyDecisionRollupsTable.completionPercentBp] = delta.completionPercentBp
        },
        onConflictUpdate = { stmt ->
            stmt[MonthlyDecisionRollupsTable.playCount] =
                MonthlyDecisionRollupsTable.playCount + insertValue(MonthlyDecisionRollupsTable.playCount)
            stmt[MonthlyDecisionRollupsTable.watchDurationSec] =
                MonthlyDecisionRollupsTable.watchDurationSec + insertValue(MonthlyDecisionRollupsTable.watchDurationSec)
            stmt[MonthlyDecisionRollupsTable.completedPlays] =
                MonthlyDecisionRollupsTable.completedPlays + insertValue(MonthlyDecisionRollupsTable.completedPlays)
            stmt[MonthlyDecisionRollupsTable.completionPercentBp] =
                MonthlyDecisionRollupsTable.completionPercentBp + insertValue(MonthlyDecisionRollupsTable.completionPercentBp)
        },
        pkCondition = { key ->
            (MonthlyDecisionRollupsTable.utcMonth eq key.utcMonth) and
                (MonthlyDecisionRollupsTable.serverId eq key.serverId) and
                (MonthlyDecisionRollupsTable.userId eq key.userId) and
                (MonthlyDecisionRollupsTable.streamDecision eq key.streamDecision) and
                (MonthlyDecisionRollupsTable.hwTranscode eq key.hwTranscode)
        },
        applyNonPositiveUpdate = { delta ->
            this[MonthlyDecisionRollupsTable.playCount] = MonthlyDecisionRollupsTable.playCount + delta.playCount
            this[MonthlyDecisionRollupsTable.watchDurationSec] =
                MonthlyDecisionRollupsTable.watchDurationSec + delta.watchDurationSec
            this[MonthlyDecisionRollupsTable.completedPlays] =
                MonthlyDecisionRollupsTable.completedPlays + delta.completedPlays
            this[MonthlyDecisionRollupsTable.completionPercentBp] =
                MonthlyDecisionRollupsTable.completionPercentBp + delta.completionPercentBp
        },
    )

private val MONTHLY_DIMENSION_DELTA_SPEC =
    countDurationDeltaSpec<MonthlyDimensionRollupsTable, MonthlyDimensionKey>(
        table = MonthlyDimensionRollupsTable,
        keys =
            arrayOf(
                MonthlyDimensionRollupsTable.utcMonth,
                MonthlyDimensionRollupsTable.serverId,
                MonthlyDimensionRollupsTable.userId,
                MonthlyDimensionRollupsTable.dimensionType,
                MonthlyDimensionRollupsTable.dimensionKey,
            ),
        playCountColumn = MonthlyDimensionRollupsTable.playCount,
        watchDurationSecColumn = MonthlyDimensionRollupsTable.watchDurationSec,
        populateKey = { key ->
            this[MonthlyDimensionRollupsTable.utcMonth] = key.utcMonth
            this[MonthlyDimensionRollupsTable.serverId] = key.serverId
            this[MonthlyDimensionRollupsTable.userId] = key.userId
            this[MonthlyDimensionRollupsTable.dimensionType] = key.dimensionType
            this[MonthlyDimensionRollupsTable.dimensionKey] = key.dimensionKey
        },
        pkCondition = { key ->
            (MonthlyDimensionRollupsTable.utcMonth eq key.utcMonth) and
                (MonthlyDimensionRollupsTable.serverId eq key.serverId) and
                (MonthlyDimensionRollupsTable.userId eq key.userId) and
                (MonthlyDimensionRollupsTable.dimensionType eq key.dimensionType) and
                (MonthlyDimensionRollupsTable.dimensionKey eq key.dimensionKey)
        },
    )

private val MONTHLY_MEDIA_DELTA_SPEC =
    mediaRollupDeltaSpec<MonthlyMediaRollupsTable, MonthlyMediaKey>(
        table = MonthlyMediaRollupsTable,
        keys =
            arrayOf(
                MonthlyMediaRollupsTable.utcMonth,
                MonthlyMediaRollupsTable.serverId,
                MonthlyMediaRollupsTable.userId,
                MonthlyMediaRollupsTable.mediaType,
                MonthlyMediaRollupsTable.mediaKey,
            ),
        playCountColumn = MonthlyMediaRollupsTable.playCount,
        watchDurationSecColumn = MonthlyMediaRollupsTable.watchDurationSec,
        completedPlaysColumn = MonthlyMediaRollupsTable.completedPlays,
        watchRatioBpColumn = MonthlyMediaRollupsTable.watchRatioBp,
        mediaEntityIdColumn = MonthlyMediaRollupsTable.mediaEntityId,
        populateKey = { key ->
            this[MonthlyMediaRollupsTable.utcMonth] = key.utcMonth
            this[MonthlyMediaRollupsTable.serverId] = key.serverId
            this[MonthlyMediaRollupsTable.userId] = key.userId
            this[MonthlyMediaRollupsTable.mediaType] = key.mediaType
            this[MonthlyMediaRollupsTable.mediaKey] = key.mediaKey
        },
        pkCondition = { key ->
            (MonthlyMediaRollupsTable.utcMonth eq key.utcMonth) and
                (MonthlyMediaRollupsTable.serverId eq key.serverId) and
                (MonthlyMediaRollupsTable.userId eq key.userId) and
                (MonthlyMediaRollupsTable.mediaType eq key.mediaType) and
                (MonthlyMediaRollupsTable.mediaKey eq key.mediaKey)
        },
    )

private val SERVER_MONTHLY_MEDIA_DELTA_SPEC =
    mediaRollupDeltaSpec<ServerMonthlyMediaRollupsTable, ServerMonthlyMediaKey>(
        table = ServerMonthlyMediaRollupsTable,
        keys =
            arrayOf(
                ServerMonthlyMediaRollupsTable.utcMonth,
                ServerMonthlyMediaRollupsTable.serverId,
                ServerMonthlyMediaRollupsTable.mediaType,
                ServerMonthlyMediaRollupsTable.mediaKey,
            ),
        playCountColumn = ServerMonthlyMediaRollupsTable.playCount,
        watchDurationSecColumn = ServerMonthlyMediaRollupsTable.watchDurationSec,
        completedPlaysColumn = ServerMonthlyMediaRollupsTable.completedPlays,
        watchRatioBpColumn = ServerMonthlyMediaRollupsTable.watchRatioBp,
        mediaEntityIdColumn = ServerMonthlyMediaRollupsTable.mediaEntityId,
        populateKey = { key ->
            this[ServerMonthlyMediaRollupsTable.utcMonth] = key.utcMonth
            this[ServerMonthlyMediaRollupsTable.serverId] = key.serverId
            this[ServerMonthlyMediaRollupsTable.mediaType] = key.mediaType
            this[ServerMonthlyMediaRollupsTable.mediaKey] = key.mediaKey
        },
        pkCondition = { key ->
            (ServerMonthlyMediaRollupsTable.utcMonth eq key.utcMonth) and
                (ServerMonthlyMediaRollupsTable.serverId eq key.serverId) and
                (ServerMonthlyMediaRollupsTable.mediaType eq key.mediaType) and
                (ServerMonthlyMediaRollupsTable.mediaKey eq key.mediaKey)
        },
    )

private val YEARLY_MEDIA_DELTA_SPEC =
    mediaRollupDeltaSpec<YearlyMediaRollupsTable, YearlyMediaKey>(
        table = YearlyMediaRollupsTable,
        keys =
            arrayOf(
                YearlyMediaRollupsTable.utcYear,
                YearlyMediaRollupsTable.serverId,
                YearlyMediaRollupsTable.mediaType,
                YearlyMediaRollupsTable.mediaKey,
            ),
        playCountColumn = YearlyMediaRollupsTable.playCount,
        watchDurationSecColumn = YearlyMediaRollupsTable.watchDurationSec,
        completedPlaysColumn = YearlyMediaRollupsTable.completedPlays,
        watchRatioBpColumn = YearlyMediaRollupsTable.watchRatioBp,
        mediaEntityIdColumn = YearlyMediaRollupsTable.mediaEntityId,
        populateKey = { key ->
            this[YearlyMediaRollupsTable.utcYear] = key.utcYear
            this[YearlyMediaRollupsTable.serverId] = key.serverId
            this[YearlyMediaRollupsTable.mediaType] = key.mediaType
            this[YearlyMediaRollupsTable.mediaKey] = key.mediaKey
        },
        pkCondition = { key ->
            (YearlyMediaRollupsTable.utcYear eq key.utcYear) and
                (YearlyMediaRollupsTable.serverId eq key.serverId) and
                (YearlyMediaRollupsTable.mediaType eq key.mediaType) and
                (YearlyMediaRollupsTable.mediaKey eq key.mediaKey)
        },
    )

internal data class RollupHistoryEntry(
    val record: PlaybackHistoryRecord,
    val deviceDimId: Int,
    val streamProfileDimId: Int,
    val mediaEntityId: Long? = null,
)

internal data class RollupMergeEntry(
    val previous: RollupHistoryEntry,
    val after: RollupHistoryEntry,
)

/**
 * Loads the singleton `stats_rollup_state` row for write transactions, taking a `FOR UPDATE` row lock
 * on PostgreSQL so concurrent play inserts, merges, server deletes, and chunked rebuild commits
 * cannot suffer lost updates or cursor races on `stats_rollup_state` (SQLite already serializes writers).
 */
internal fun loadStatsRollupStateForWrite(): ResultRow? {
    val base =
        StatsRollupStateTable
            .selectAll()
            .where { StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }
    val query =
        if (SqlDialectOps.forDatabase(TransactionManager.current().db).isPostgres) {
            base.forUpdate(ForUpdateOption.ForUpdate)
        } else {
            base
        }
    return query.singleOrNull()
}

internal fun applyRollupInsertForRecords(entries: List<RollupHistoryEntry>) {
    if (entries.isEmpty()) return
    val currentState = loadStatsRollupStateForWrite()
    val rebuildInProgress = currentState?.get(StatsRollupStateTable.rebuildTargetVersion) != null
    val effectiveEntries =
        if (rebuildInProgress) {
            val cursorStoppedAtMs = currentState[StatsRollupStateTable.rebuildCursorStoppedAtMs]
            val cursorId = currentState[StatsRollupStateTable.rebuildCursorId]
            if (cursorStoppedAtMs == null || cursorId == null) {
                return
            }
            entries.filter { isCoveredByRebuildCursor(it.record.stoppedAtMs, it.record.id, cursorStoppedAtMs, cursorId) }
        } else {
            entries
        }
    if (effectiveEntries.isEmpty()) return

    val batch = StatsRollupDeltaBatch()
    var maxStoppedAtMs = Long.MIN_VALUE
    var sumWatchedSec = 0L
    var sumCompletionBp = 0L
    for (entry in effectiveEntries) {
        val record = entry.record
        batch.addRecord(
            record = record,
            sign = 1,
            deviceDimId = entry.deviceDimId,
            streamProfileDimId = entry.streamProfileDimId,
            mediaEntityId = entry.mediaEntityId,
        )
        if (record.stoppedAtMs > maxStoppedAtMs) maxStoppedAtMs = record.stoppedAtMs
        sumWatchedSec += record.watchedDurationSec.toLong()
        sumCompletionBp += effectiveCompletionPercentBp(record.media.mediaType, record.completionPercent)
    }
    batch.applyToDatabase()
    if (rebuildInProgress) {
        updateRebuildStateOnInsert(
            current = currentState,
            insertedCount = effectiveEntries.size.toLong(),
            batchMaxStoppedAtMs = maxStoppedAtMs,
            deltaWatchedSec = sumWatchedSec,
            deltaCompletionBp = sumCompletionBp,
        )
    } else if (currentState != null) {
        updateRollupStateOnInsert(
            current = currentState,
            insertedCount = effectiveEntries.size.toLong(),
            batchMaxStoppedAtMs = maxStoppedAtMs,
            deltaWatchedSec = sumWatchedSec,
            deltaCompletionBp = sumCompletionBp,
        )
    }
}

internal fun applyRollupMerge(
    previous: PlaybackHistoryRecord,
    previousDeviceDimId: Int,
    previousStreamProfileDimId: Int,
    merged: PlaybackHistoryRecord,
    mergedDeviceDimId: Int,
    mergedStreamProfileDimId: Int,
    mediaEntityId: Long? = null,
) {
    val after = mergedRollupAfterRecord(previous, merged)
    val currentState = loadStatsRollupStateForWrite()
    if (currentState?.get(StatsRollupStateTable.rebuildTargetVersion) != null) {
        applyRollupMergeDuringRebuild(
            currentState = currentState,
            previous = previous,
            previousDeviceDimId = previousDeviceDimId,
            previousStreamProfileDimId = previousStreamProfileDimId,
            after = after,
            mergedDeviceDimId = mergedDeviceDimId,
            mergedStreamProfileDimId = mergedStreamProfileDimId,
            mediaEntityId = mediaEntityId,
        )
        return
    }
    val batch = StatsRollupDeltaBatch()
    batch.addRecord(
        record = previous,
        sign = -1,
        deviceDimId = previousDeviceDimId,
        streamProfileDimId = previousStreamProfileDimId,
        mediaEntityId = mediaEntityId,
    )
    batch.addRecord(
        record = after,
        sign = 1,
        deviceDimId = mergedDeviceDimId,
        streamProfileDimId = mergedStreamProfileDimId,
        mediaEntityId = mediaEntityId,
    )
    batch.applyToDatabase()
    if (currentState != null) {
        updateRollupStateOnMerge(current = currentState, previous = previous, after = after)
    }
}

private fun applyRollupMergeDuringRebuild(
    currentState: ResultRow,
    previous: PlaybackHistoryRecord,
    previousDeviceDimId: Int,
    previousStreamProfileDimId: Int,
    after: PlaybackHistoryRecord,
    mergedDeviceDimId: Int,
    mergedStreamProfileDimId: Int,
    mediaEntityId: Long? = null,
) {
    val cursorStoppedAtMs = currentState[StatsRollupStateTable.rebuildCursorStoppedAtMs] ?: return
    val cursorId = currentState[StatsRollupStateTable.rebuildCursorId] ?: return
    val prevCovered = isCoveredByRebuildCursor(previous.stoppedAtMs, previous.id, cursorStoppedAtMs, cursorId)
    val afterCovered = isCoveredByRebuildCursor(after.stoppedAtMs, after.id, cursorStoppedAtMs, cursorId)
    if (!prevCovered && !afterCovered) return

    val batch = StatsRollupDeltaBatch()
    var deltaRows = 0L
    var deltaWatched = 0L
    var deltaBp = 0L
    if (prevCovered) {
        batch.addRecord(
            record = previous,
            sign = -1,
            deviceDimId = previousDeviceDimId,
            streamProfileDimId = previousStreamProfileDimId,
            mediaEntityId = mediaEntityId,
        )
        deltaRows -= 1L
        deltaWatched -= previous.watchedDurationSec.toLong()
        deltaBp -= effectiveCompletionPercentBp(previous.media.mediaType, previous.completionPercent)
    }
    if (afterCovered) {
        batch.addRecord(
            record = after,
            sign = 1,
            deviceDimId = mergedDeviceDimId,
            streamProfileDimId = mergedStreamProfileDimId,
            mediaEntityId = mediaEntityId,
        )
        deltaRows += 1L
        deltaWatched += after.watchedDurationSec.toLong()
        deltaBp += effectiveCompletionPercentBp(after.media.mediaType, after.completionPercent)
    }
    batch.applyToDatabase()

    val newProcessed = (currentState[StatsRollupStateTable.rebuildProcessedRows] + deltaRows).coerceAtLeast(0L)
    val currentMax = currentState[StatsRollupStateTable.rebuildMaxStoppedAtMs]
    val newMax =
        when {
            newProcessed == 0L -> null
            afterCovered && (currentMax == null || after.stoppedAtMs >= currentMax) -> after.stoppedAtMs
            prevCovered && previous.stoppedAtMs == currentMax && (!afterCovered || after.stoppedAtMs < previous.stoppedAtMs) ->
                queryMaxStoppedAtMsCoveredByCursor(cursorStoppedAtMs, cursorId)
            else -> currentMax
        }
    StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
        it[rebuildProcessedRows] = newProcessed
        it[rebuildMaxStoppedAtMs] = newMax
        it[rebuildSumWatchedSec] = (currentState[StatsRollupStateTable.rebuildSumWatchedSec] + deltaWatched).coerceAtLeast(0L)
        it[rebuildSumCompletionBp] = (currentState[StatsRollupStateTable.rebuildSumCompletionBp] + deltaBp).coerceAtLeast(0L)
    }
}

internal fun applyRollupBatchMerge(entries: List<RollupMergeEntry>) {
    if (entries.isEmpty()) return
    val currentState = loadStatsRollupStateForWrite()
    if (currentState?.get(StatsRollupStateTable.rebuildTargetVersion) != null) {
        applyRollupBatchMergeDuringRebuild(currentState = currentState, entries = entries)
        return
    }
    val batch = StatsRollupDeltaBatch()
    val currentMax = currentState?.get(StatsRollupStateTable.historyMaxStoppedAtMs)
    var deltaWatched = 0L
    var deltaBp = 0L
    var maxAfterStopped: Long? = null
    var needsMaxRecompute = false

    for (entry in entries) {
        val prev = entry.previous
        val after = entry.after
        batch.addRecord(
            record = prev.record,
            sign = -1,
            deviceDimId = prev.deviceDimId,
            streamProfileDimId = prev.streamProfileDimId,
            mediaEntityId = prev.mediaEntityId,
        )
        batch.addRecord(
            record = after.record,
            sign = 1,
            deviceDimId = after.deviceDimId,
            streamProfileDimId = after.streamProfileDimId,
            mediaEntityId = after.mediaEntityId,
        )
        deltaWatched += after.record.watchedDurationSec.toLong() - prev.record.watchedDurationSec.toLong()
        deltaBp +=
            effectiveCompletionPercentBp(after.record.media.mediaType, after.record.completionPercent) -
                effectiveCompletionPercentBp(prev.record.media.mediaType, prev.record.completionPercent)
        if (maxAfterStopped == null || after.record.stoppedAtMs > maxAfterStopped) {
            maxAfterStopped = after.record.stoppedAtMs
        }
        if (currentMax != null && prev.record.stoppedAtMs == currentMax && after.record.stoppedAtMs < currentMax) {
            needsMaxRecompute = true
        }
    }
    batch.applyToDatabase()

    if (currentState != null) {
        val newMax =
            when {
                maxAfterStopped != null && (currentMax == null || maxAfterStopped >= currentMax) -> maxAfterStopped
                needsMaxRecompute -> queryGlobalMaxStoppedAtMs()
                else -> currentMax
            }
        StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
            it[historyMaxStoppedAtMs] = newMax
            it[historySumWatchedSec] = (currentState[StatsRollupStateTable.historySumWatchedSec] + deltaWatched).coerceAtLeast(0L)
            it[historySumCompletionBp] = (currentState[StatsRollupStateTable.historySumCompletionBp] + deltaBp).coerceAtLeast(0L)
        }
    }
}

private fun applyRollupBatchMergeDuringRebuild(
    currentState: ResultRow,
    entries: List<RollupMergeEntry>,
) {
    val cursorStoppedAtMs = currentState[StatsRollupStateTable.rebuildCursorStoppedAtMs] ?: return
    val cursorId = currentState[StatsRollupStateTable.rebuildCursorId] ?: return
    val currentMax = currentState[StatsRollupStateTable.rebuildMaxStoppedAtMs]
    val batch = StatsRollupDeltaBatch()
    var deltaRows = 0L
    var deltaWatched = 0L
    var deltaBp = 0L
    var maxAfterCovered: Long? = null
    var needsMaxRecompute = false

    for (entry in entries) {
        val prev = entry.previous
        val after = entry.after
        val prevCovered = isCoveredByRebuildCursor(prev.record.stoppedAtMs, prev.record.id, cursorStoppedAtMs, cursorId)
        val afterCovered = isCoveredByRebuildCursor(after.record.stoppedAtMs, after.record.id, cursorStoppedAtMs, cursorId)
        if (!prevCovered && !afterCovered) continue

        if (prevCovered) {
            batch.addRecord(
                record = prev.record,
                sign = -1,
                deviceDimId = prev.deviceDimId,
                streamProfileDimId = prev.streamProfileDimId,
                mediaEntityId = prev.mediaEntityId,
            )
            deltaRows -= 1L
            deltaWatched -= prev.record.watchedDurationSec.toLong()
            deltaBp -= effectiveCompletionPercentBp(prev.record.media.mediaType, prev.record.completionPercent)
        }
        if (afterCovered) {
            batch.addRecord(
                record = after.record,
                sign = 1,
                deviceDimId = after.deviceDimId,
                streamProfileDimId = after.streamProfileDimId,
                mediaEntityId = after.mediaEntityId,
            )
            deltaRows += 1L
            deltaWatched += after.record.watchedDurationSec.toLong()
            deltaBp += effectiveCompletionPercentBp(after.record.media.mediaType, after.record.completionPercent)
            if (maxAfterCovered == null || after.record.stoppedAtMs > maxAfterCovered) {
                maxAfterCovered = after.record.stoppedAtMs
            }
        }
        val lostCurrentMax =
            prevCovered && currentMax != null && prev.record.stoppedAtMs == currentMax
        val droppedBelowCurrentMax =
            !afterCovered || (currentMax != null && after.record.stoppedAtMs < currentMax)
        if (lostCurrentMax && droppedBelowCurrentMax) {
            needsMaxRecompute = true
        }
    }
    val hasAnyDelta = deltaRows != 0L || deltaWatched != 0L || deltaBp != 0L
    if (batch.entryCount == 0 && !hasAnyDelta) return

    batch.applyToDatabase()
    val newProcessed = (currentState[StatsRollupStateTable.rebuildProcessedRows] + deltaRows).coerceAtLeast(0L)
    val newMax =
        when {
            newProcessed == 0L -> null
            maxAfterCovered != null && (currentMax == null || maxAfterCovered >= currentMax) -> maxAfterCovered
            needsMaxRecompute -> queryMaxStoppedAtMsCoveredByCursor(cursorStoppedAtMs, cursorId)
            else -> currentMax
        }
    StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
        it[rebuildProcessedRows] = newProcessed
        it[rebuildMaxStoppedAtMs] = newMax
        it[rebuildSumWatchedSec] = (currentState[StatsRollupStateTable.rebuildSumWatchedSec] + deltaWatched).coerceAtLeast(0L)
        it[rebuildSumCompletionBp] = (currentState[StatsRollupStateTable.rebuildSumCompletionBp] + deltaBp).coerceAtLeast(0L)
    }
}

internal fun applyRollupDeleteForRecords(entries: List<RollupHistoryEntry>) {
    if (entries.isEmpty()) return
    val currentState = loadStatsRollupStateForWrite()
    val rebuildInProgress = currentState?.get(StatsRollupStateTable.rebuildTargetVersion) != null
    val cursorStoppedAtMs = if (rebuildInProgress) currentState[StatsRollupStateTable.rebuildCursorStoppedAtMs] else null
    val cursorId = if (rebuildInProgress) currentState[StatsRollupStateTable.rebuildCursorId] else null
    val effectiveEntries =
        if (rebuildInProgress) {
            if (cursorStoppedAtMs == null || cursorId == null) return
            entries.filter { isCoveredByRebuildCursor(it.record.stoppedAtMs, it.record.id, cursorStoppedAtMs, cursorId) }
        } else {
            entries
        }
    if (effectiveEntries.isEmpty()) return

    val batch = StatsRollupDeltaBatch()
    var sumWatchedSec = 0L
    var sumCompletionBp = 0L
    val currentMax =
        if (rebuildInProgress) {
            currentState[StatsRollupStateTable.rebuildMaxStoppedAtMs]
        } else {
            currentState?.get(StatsRollupStateTable.historyMaxStoppedAtMs)
        }
    var deletedMatchedMax = false

    for (entry in effectiveEntries) {
        val record = entry.record
        batch.addRecord(
            record = record,
            sign = -1,
            deviceDimId = entry.deviceDimId,
            streamProfileDimId = entry.streamProfileDimId,
            mediaEntityId = entry.mediaEntityId,
        )
        sumWatchedSec += record.watchedDurationSec.toLong()
        sumCompletionBp += effectiveCompletionPercentBp(record.media.mediaType, record.completionPercent)
        if (currentMax != null && record.stoppedAtMs == currentMax) {
            deletedMatchedMax = true
        }
    }
    batch.applyToDatabase()

    if (rebuildInProgress && cursorStoppedAtMs != null && cursorId != null) {
        val newProcessed = (currentState[StatsRollupStateTable.rebuildProcessedRows] - effectiveEntries.size.toLong()).coerceAtLeast(0L)
        val newMax =
            when {
                newProcessed == 0L -> null
                deletedMatchedMax -> queryMaxStoppedAtMsCoveredByCursor(cursorStoppedAtMs, cursorId)
                else -> currentMax
            }
        StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
            it[rebuildProcessedRows] = newProcessed
            it[rebuildMaxStoppedAtMs] = newMax
            it[rebuildSumWatchedSec] = (currentState[StatsRollupStateTable.rebuildSumWatchedSec] - sumWatchedSec).coerceAtLeast(0L)
            it[rebuildSumCompletionBp] = (currentState[StatsRollupStateTable.rebuildSumCompletionBp] - sumCompletionBp).coerceAtLeast(0L)
        }
    } else if (currentState != null) {
        val newCount = (currentState[StatsRollupStateTable.historyRowCount] - effectiveEntries.size.toLong()).coerceAtLeast(0L)
        val newMax =
            when {
                newCount == 0L -> null
                deletedMatchedMax -> queryGlobalMaxStoppedAtMs()
                else -> currentMax
            }
        StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
            it[historyRowCount] = newCount
            it[historyMaxStoppedAtMs] = newMax
            it[historySumWatchedSec] = (currentState[StatsRollupStateTable.historySumWatchedSec] - sumWatchedSec).coerceAtLeast(0L)
            it[historySumCompletionBp] = (currentState[StatsRollupStateTable.historySumCompletionBp] - sumCompletionBp).coerceAtLeast(0L)
        }
    }
}

private fun queryGlobalMaxStoppedAtMs(): Long? {
    val maxExpr = PlaybackHistoryTable.stoppedAtMs.max()
    return PlaybackHistoryTable.select(maxExpr).singleOrNull()?.get(maxExpr)
}

private fun queryMaxStoppedAtMsCoveredByCursor(
    cursorStoppedAtMs: Long,
    cursorId: String,
): Long? {
    val maxExpr = PlaybackHistoryTable.stoppedAtMs.max()
    return PlaybackHistoryTable
        .select(maxExpr)
        .where {
            (PlaybackHistoryTable.stoppedAtMs greater cursorStoppedAtMs) or
                ((PlaybackHistoryTable.stoppedAtMs eq cursorStoppedAtMs) and (PlaybackHistoryTable.id lessEq cursorId))
        }.singleOrNull()
        ?.get(maxExpr)
}

internal data class ServerRollupTotals(
    val playCount: Long,
    val watchDurationSec: Long,
    val completionPercentBp: Long,
)

internal fun snapshotServerRollupTotalsBeforeDelete(serverId: String): ServerRollupTotals? {
    val stateExists = loadStatsRollupStateForWrite() != null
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
    val current = loadStatsRollupStateForWrite() ?: return
    if (current[StatsRollupStateTable.rebuildTargetVersion] != null) {
        // Server cascade deleted rows while a chunked rebuild was in progress; invalidate checkpoint
        // so the reconciler restarts cleanly from a consistent snapshot.
        StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
            it[rebuildTargetVersion] = null
            it[rebuildCursorStoppedAtMs] = null
            it[rebuildCursorId] = null
            it[rebuildProcessedRows] = 0L
            it[rebuildMaxStoppedAtMs] = null
            it[rebuildSumWatchedSec] = 0L
            it[rebuildSumCompletionBp] = 0L
        }
        return
    }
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

private fun updateRebuildStateOnInsert(
    current: ResultRow,
    insertedCount: Long,
    batchMaxStoppedAtMs: Long,
    deltaWatchedSec: Long,
    deltaCompletionBp: Long,
) {
    val currentMax = current[StatsRollupStateTable.rebuildMaxStoppedAtMs]
    val newMax = if (currentMax == null || batchMaxStoppedAtMs > currentMax) batchMaxStoppedAtMs else currentMax
    StatsRollupStateTable.update({ StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }) {
        it[rebuildProcessedRows] = current[StatsRollupStateTable.rebuildProcessedRows] + insertedCount
        it[rebuildMaxStoppedAtMs] = newMax
        it[rebuildSumWatchedSec] = current[StatsRollupStateTable.rebuildSumWatchedSec] + deltaWatchedSec
        it[rebuildSumCompletionBp] = current[StatsRollupStateTable.rebuildSumCompletionBp] + deltaCompletionBp
    }
}

private fun updateRollupStateOnInsert(
    current: ResultRow,
    insertedCount: Long,
    batchMaxStoppedAtMs: Long,
    deltaWatchedSec: Long,
    deltaCompletionBp: Long,
) {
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
    current: ResultRow,
    previous: PlaybackHistoryRecord,
    after: PlaybackHistoryRecord,
) {
    val deltaWatched = after.watchedDurationSec.toLong() - previous.watchedDurationSec.toLong()
    val deltaCompletionBp =
        effectiveCompletionPercentBp(after.media.mediaType, after.completionPercent) -
            effectiveCompletionPercentBp(previous.media.mediaType, previous.completionPercent)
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

internal fun isStatsRollupStateInSync(): Boolean {
    val state =
        StatsRollupStateTable
            .selectAll()
            .where { StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }
            .singleOrNull()
            ?: return false
    if (state[StatsRollupStateTable.rollupVersion] != STATS_ROLLUP_VERSION) return false
    if (state[StatsRollupStateTable.rebuildTargetVersion] != null) return false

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

    if (!areHourlyAndStreamTechRollupsInSync(historyCount, historySumWatched)) {
        return false
    }

    if (!areDimensionRollupsInSync(historyCount, historySumWatched)) {
        return false
    }

    return areMediaRollupTablesInSync(historyCount)
}

private fun areHourlyAndStreamTechRollupsInSync(
    historyCount: Long,
    historySumWatched: Long,
): Boolean {
    val hrPlays = HourlyPlaybackRollupsTable.playCount.sum()
    val hrWatched = HourlyPlaybackRollupsTable.watchDurationSec.sum()
    val hrRow = HourlyPlaybackRollupsTable.select(hrPlays, hrWatched).single()
    if ((hrRow[hrPlays] ?: 0L) != historyCount || (hrRow[hrWatched] ?: 0L) != historySumWatched) {
        return false
    }

    val shrPlays = ServerHourlyPlaybackRollupsTable.playCount.sum()
    val shrWatched = ServerHourlyPlaybackRollupsTable.watchDurationSec.sum()
    val shrRow = ServerHourlyPlaybackRollupsTable.select(shrPlays, shrWatched).single()
    if ((shrRow[shrPlays] ?: 0L) != historyCount || (shrRow[shrWatched] ?: 0L) != historySumWatched) {
        return false
    }

    val techPlays = MonthlyStreamTechRollupsTable.playCount.sum()
    val techWatched = MonthlyStreamTechRollupsTable.watchDurationSec.sum()
    val techRow = MonthlyStreamTechRollupsTable.select(techPlays, techWatched).single()
    return (techRow[techPlays] ?: 0L) == historyCount &&
        (techRow[techWatched] ?: 0L) == historySumWatched
}

private fun areDimensionRollupsInSync(
    historyCount: Long,
    historySumWatched: Long,
): Boolean {
    val playsSum = MonthlyDimensionRollupsTable.playCount.sum()
    val watchedSum = MonthlyDimensionRollupsTable.watchDurationSec.sum()
    val totalsByType =
        MonthlyDimensionRollupsTable
            .select(MonthlyDimensionRollupsTable.dimensionType, playsSum, watchedSum)
            .groupBy(MonthlyDimensionRollupsTable.dimensionType)
            .associate { row ->
                row[MonthlyDimensionRollupsTable.dimensionType] to
                    ((row[playsSum] ?: 0L) to (row[watchedSum] ?: 0L))
            }
    if (historyCount == 0L) {
        return totalsByType.isEmpty()
    }
    val expected = historyCount to historySumWatched
    return totalsByType[ROLLUP_DIM_PLATFORM] == expected &&
        totalsByType[ROLLUP_DIM_CLIENT] == expected &&
        totalsByType[ROLLUP_DIM_PLAYER_PLATFORM] == expected
}

private data class ExpectedMediaRollupTotals(
    val playCount: Long,
    val watchDurationSec: Long,
    val completedPlays: Long,
)

private fun queryExpectedMediaRollupTotals(historyCount: Long): ExpectedMediaRollupTotals {
    if (historyCount == 0L) {
        return ExpectedMediaRollupTotals(playCount = 0L, watchDurationSec = 0L, completedPlays = 0L)
    }
    val tx = TransactionManager.current()
    val dialect = SqlDialectOps.forDatabase(tx.db)
    val bigintCast = dialect.bigintCastSuffix
    val watchedTrue = dialect.trueLiteral
    val sql =
        """
        SELECT COUNT(*)$bigintCast,
               COALESCE(
                   SUM(
                       CASE
                           WHEN LOWER(TRIM(m.media_type)) IN ('movie', 'episode') THEN ph.watched_duration_sec$bigintCast
                           WHEN ph.watched_duration_sec > 0 THEN ph.watched_duration_sec$bigintCast
                           ELSE 0$bigintCast
                       END
                   )$bigintCast,
                   0$bigintCast
               ),
               COALESCE(
                   SUM(
                       CASE
                           WHEN LOWER(TRIM(m.media_type)) IN ('movie', 'episode') AND ph.is_watched = $watchedTrue THEN 1$bigintCast
                           ELSE 0$bigintCast
                       END
                   )$bigintCast,
                   0$bigintCast
               )
        FROM playback_history ph
        JOIN history_media_dim m ON m.id = ph.media_dim_id
        WHERE LOWER(TRIM(m.media_type)) IN ('movie', 'episode', 'track')
           OR (
                LOWER(TRIM(m.media_type)) = 'live_tv'
                AND COALESCE(NULLIF(TRIM(m.grandparent_title), ''), TRIM(m.title)) <> ''
              )
        """.trimIndent()
    val jdbc = tx.connection.connection as Connection
    return jdbc.prepareStatement(sql).use { stmt ->
        stmt.executeQuery().use { rs ->
            if (!rs.next()) {
                ExpectedMediaRollupTotals(0L, 0L, 0L)
            } else {
                ExpectedMediaRollupTotals(
                    playCount = rs.getLong(1),
                    watchDurationSec = rs.getLong(2),
                    completedPlays = rs.getLong(3),
                )
            }
        }
    }
}

private fun areMediaRollupTablesInSync(historyCount: Long): Boolean {
    val expected = queryExpectedMediaRollupTotals(historyCount)

    val mmPlays = MonthlyMediaRollupsTable.playCount.sum()
    val mmWatched = MonthlyMediaRollupsTable.watchDurationSec.sum()
    val mmCompleted = MonthlyMediaRollupsTable.completedPlays.sum()
    val mmRatioBp = MonthlyMediaRollupsTable.watchRatioBp.sum()
    val mmRow = MonthlyMediaRollupsTable.select(mmPlays, mmWatched, mmCompleted, mmRatioBp).single()
    val mmPlayTotal = mmRow[mmPlays] ?: 0L
    val mmWatchedTotal = mmRow[mmWatched] ?: 0L
    val mmCompletedTotal = mmRow[mmCompleted] ?: 0L
    val mmRatioTotal = mmRow[mmRatioBp] ?: 0L

    val monthlyMatchesHistory =
        mmPlayTotal == expected.playCount &&
            mmWatchedTotal == expected.watchDurationSec &&
            mmCompletedTotal == expected.completedPlays
    if (!monthlyMatchesHistory) return false

    val smPlays = ServerMonthlyMediaRollupsTable.playCount.sum()
    val smWatched = ServerMonthlyMediaRollupsTable.watchDurationSec.sum()
    val smCompleted = ServerMonthlyMediaRollupsTable.completedPlays.sum()
    val smRatioBp = ServerMonthlyMediaRollupsTable.watchRatioBp.sum()
    val smRow = ServerMonthlyMediaRollupsTable.select(smPlays, smWatched, smCompleted, smRatioBp).single()
    val serverMonthlyMatches =
        (smRow[smPlays] ?: 0L) == mmPlayTotal &&
            (smRow[smWatched] ?: 0L) == mmWatchedTotal &&
            (smRow[smCompleted] ?: 0L) == mmCompletedTotal &&
            (smRow[smRatioBp] ?: 0L) == mmRatioTotal
    if (!serverMonthlyMatches) return false

    val ymPlays = YearlyMediaRollupsTable.playCount.sum()
    val ymWatched = YearlyMediaRollupsTable.watchDurationSec.sum()
    val ymCompleted = YearlyMediaRollupsTable.completedPlays.sum()
    val ymRatioBp = YearlyMediaRollupsTable.watchRatioBp.sum()
    val ymRow = YearlyMediaRollupsTable.select(ymPlays, ymWatched, ymCompleted, ymRatioBp).single()
    return (ymRow[ymPlays] ?: 0L) == mmPlayTotal &&
        (ymRow[ymWatched] ?: 0L) == mmWatchedTotal &&
        (ymRow[ymCompleted] ?: 0L) == mmCompletedTotal &&
        (ymRow[ymRatioBp] ?: 0L) == mmRatioTotal
}

internal fun clearAllRollupTables() {
    DailyPlaybackRollupsTable.deleteAll()
    HourlyPlaybackRollupsTable.deleteAll()
    ServerHourlyPlaybackRollupsTable.deleteAll()
    MonthlyStreamTechRollupsTable.deleteAll()
    MonthlyDecisionRollupsTable.deleteAll()
    MonthlyDimensionRollupsTable.deleteAll()
    MonthlyMediaRollupsTable.deleteAll()
    ServerMonthlyMediaRollupsTable.deleteAll()
    YearlyMediaRollupsTable.deleteAll()
}

fun reconcileStatsRollupsInTransaction(
    nowMs: Long,
    flushThreshold: Int = REBUILD_FLUSH_THRESHOLD,
): Boolean {
    if (isStatsRollupStateInSync()) {
        return false
    }

    clearAllRollupTables()

    val batch = StatsRollupDeltaBatch()
    var rebuiltCount = 0L
    var rebuiltMaxStopped: Long? = null
    var rebuiltSumWatched = 0L
    var rebuiltSumCompletionBp = 0L
    var hasFlushed = false

    val jdbc = TransactionManager.current().connection.connection as Connection
    val sql =
        """
        SELECT $ROLLUP_REBUILD_SELECT_COLUMNS
        FROM playback_history ph
        JOIN history_device_dim d ON d.id = ph.device_dim_id
        JOIN history_stream_profile_dim s ON s.id = ph.stream_profile_dim_id
        JOIN history_media_dim m ON m.id = ph.media_dim_id
        """.trimIndent()

    jdbc.prepareStatement(sql).use { stmt ->
        stmt.fetchSize = REBUILD_STREAM_FETCH_SIZE
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val watchedSec = rs.getInt(5)
                val completionPercent = rs.getDouble(6)
                val stoppedAtMs = rs.getLong(8)
                val mediaType = rs.getString(9)
                addRollupRebuildRow(batch = batch, rs = rs, colOffset = 0)
                rebuiltCount++
                val currentMax = rebuiltMaxStopped
                if (currentMax == null || stoppedAtMs > currentMax) {
                    rebuiltMaxStopped = stoppedAtMs
                }
                rebuiltSumWatched += watchedSec.toLong()
                rebuiltSumCompletionBp += effectiveCompletionPercentBp(mediaType, completionPercent)

                if (batch.entryCount >= flushThreshold) {
                    batch.applyToDatabase(insertOnly = !hasFlushed)
                    hasFlushed = true
                    batch.clear()
                }
            }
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
        it[rebuildTargetVersion] = null
        it[rebuildCursorStoppedAtMs] = null
        it[rebuildCursorId] = null
        it[rebuildProcessedRows] = 0L
        it[rebuildMaxStoppedAtMs] = null
        it[rebuildSumWatchedSec] = 0L
        it[rebuildSumCompletionBp] = 0L
        it[enrichmentVersion] = CURRENT_ENRICHMENT_VERSION
    }
    return true
}

internal const val ROLLUP_REBUILD_SELECT_COLUMNS: String =
    "ph.server_id, ph.user_id, ph.device_dim_id, ph.stream_profile_dim_id, " +
        "ph.watched_duration_sec, ph.completion_percent, ph.is_watched, ph.stopped_at_ms, " +
        "m.media_type, m.title, m.grandparent_title, m.year, m.library_section_key, " +
        "m.duration_ms, m.media_entity_id, " +
        "s.stream_decision, s.video_decision, s.audio_decision, s.hw_transcode, " +
        "d.player_platform, d.player_product, d.player_name"

internal fun addRollupRebuildRow(
    batch: StatsRollupDeltaBatch,
    rs: ResultSet,
    colOffset: Int,
) {
    batch.addRow(
        serverId = rs.getString(colOffset + 1),
        userId = rs.getString(colOffset + 2),
        deviceDimId = rs.getInt(colOffset + 3),
        streamProfileDimId = rs.getInt(colOffset + 4),
        watchedDurationSec = rs.getInt(colOffset + 5),
        completionPercent = rs.getDouble(colOffset + 6),
        isWatched = rs.getBoolean(colOffset + 7),
        stoppedAtMs = rs.getLong(colOffset + 8),
        mediaType = rs.getString(colOffset + 9),
        title = rs.getString(colOffset + 10),
        grandparentTitle = rs.getString(colOffset + 11),
        year = rs.getNullableInt(colOffset + 12),
        librarySectionKey = rs.getString(colOffset + 13),
        durationMs = rs.getLong(colOffset + 14),
        mediaEntityId = rs.getNullableLong(colOffset + 15),
        streamDecision = rs.getString(colOffset + 16),
        videoDecision = rs.getString(colOffset + 17),
        audioDecision = rs.getString(colOffset + 18),
        hwTranscode = rs.getBoolean(colOffset + 19),
        playerPlatform = rs.getString(colOffset + 20),
        playerProduct = rs.getString(colOffset + 21),
        playerName = rs.getString(colOffset + 22),
        sign = 1,
    )
}
