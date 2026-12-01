package app.hononeko.miru.persistence.repository

import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.table.DailyDimensionRollupsTable
import app.hononeko.miru.persistence.table.DailyPlaybackRollupsTable
import app.hononeko.miru.persistence.table.MonthlyMediaRollupsTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import app.hononeko.miru.persistence.table.StatsRollupStateTable
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.castTo
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.sum
import org.jetbrains.exposed.v1.jdbc.batchUpsert
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.TreeMap
import kotlin.math.roundToLong

internal const val STATS_ROLLUP_VERSION = 1
internal const val STATS_ROLLUP_STATE_ID = 1
internal const val MILLIS_PER_UTC_DAY = 86_400_000L
private const val COMPLETION_BP_SCALE = 100.0
private const val MONTHS_PER_YEAR = 12
private const val ROLLUP_UPSERT_BATCH_SIZE = 500
private const val REBUILD_STREAM_BATCH_SIZE = 1_000
private const val REBUILD_FLUSH_THRESHOLD = 25_000

internal fun rollupUtcDay(stoppedAtMs: Long): Long = Math.floorDiv(stoppedAtMs, MILLIS_PER_UTC_DAY)

internal fun rollupUtcMonth(stoppedAtMs: Long): Int {
    val date = LocalDate.ofEpochDay(rollupUtcDay(stoppedAtMs))
    return date.year * MONTHS_PER_YEAR + (date.monthValue - 1)
}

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

internal fun normalizeShowTitle(
    grandparentTitle: String?,
    title: String,
): String = grandparentTitle?.trim()?.takeIf { it.isNotEmpty() } ?: title.trim()

internal fun normalizeShowKey(
    grandparentTitle: String?,
    title: String,
): String = normalizeShowTitle(grandparentTitle, title).lowercase()

internal fun normalizePlatformKey(
    playerPlatform: String?,
    playerProduct: String?,
): String =
    playerPlatform?.trim()?.takeIf { it.isNotEmpty() }
        ?: playerProduct?.trim()?.takeIf { it.isNotEmpty() }
        ?: "Unknown"

internal fun normalizeClientKey(
    playerProduct: String?,
    playerName: String?,
): String =
    playerProduct?.trim()?.takeIf { it.isNotEmpty() }
        ?: playerName?.trim()?.takeIf { it.isNotEmpty() }
        ?: "Unknown"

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
    val mediaType: String,
    val streamDecision: String,
    val hwTranscode: Boolean,
) : Comparable<DailyPlaybackKey> {
    override fun compareTo(other: DailyPlaybackKey): Int {
        var cmp = utcDay.compareTo(other.utcDay)
        if (cmp != 0) return cmp
        cmp = serverId.compareTo(other.serverId)
        if (cmp != 0) return cmp
        cmp = userId.compareTo(other.userId)
        if (cmp != 0) return cmp
        cmp = mediaType.compareTo(other.mediaType)
        if (cmp != 0) return cmp
        cmp = streamDecision.compareTo(other.streamDecision)
        if (cmp != 0) return cmp
        return hwTranscode.compareTo(other.hwTranscode)
    }
}

internal data class DailyDimensionKey(
    val utcDay: Long,
    val serverId: String,
    val userId: String,
    val librarySectionKey: String,
    val playerPlatform: String,
    val clientName: String,
) : Comparable<DailyDimensionKey> {
    override fun compareTo(other: DailyDimensionKey): Int {
        var cmp = utcDay.compareTo(other.utcDay)
        if (cmp != 0) return cmp
        cmp = serverId.compareTo(other.serverId)
        if (cmp != 0) return cmp
        cmp = userId.compareTo(other.userId)
        if (cmp != 0) return cmp
        cmp = librarySectionKey.compareTo(other.librarySectionKey)
        if (cmp != 0) return cmp
        cmp = playerPlatform.compareTo(other.playerPlatform)
        if (cmp != 0) return cmp
        return clientName.compareTo(other.clientName)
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

internal class DailyPlaybackDelta(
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

internal class StatsRollupDeltaBatch {
    private val dailyPlayback = TreeMap<DailyPlaybackKey, DailyPlaybackDelta>()
    private val dailyDimension = TreeMap<DailyDimensionKey, CountDurationDelta>()
    private val monthlyMedia = TreeMap<MonthlyMediaKey, CountDurationDelta>()

    val entryCount: Int
        get() = dailyPlayback.size + dailyDimension.size + monthlyMedia.size

    fun addRecord(
        record: PlaybackHistoryRecord,
        sign: Int = 1,
    ) {
        addRow(
            serverId = record.serverId,
            userId = record.userId,
            mediaType = record.media.mediaType,
            ratingKey = record.media.ratingKey,
            title = record.media.title,
            grandparentTitle = record.media.grandparentTitle,
            librarySectionKey = record.media.librarySectionKey,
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
        )
    }

    @Suppress("LongParameterList")
    fun addRow(
        serverId: String,
        userId: String,
        mediaType: String,
        ratingKey: String,
        title: String,
        grandparentTitle: String?,
        librarySectionKey: String?,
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
    ) {
        val factor = sign.toLong()
        val utcDay = rollupUtcDay(stoppedAtMs)
        val duration = watchedDurationSec.toLong() * factor
        val normalizedMediaType = mediaType.lowercase()
        val normalizedDecision = streamDecision.lowercase()
        val completedDelta = if (isWatched) factor else 0L
        val completionBpDelta = completionPercentToBp(completionPercent) * factor

        val playbackKey =
            DailyPlaybackKey(
                utcDay = utcDay,
                serverId = serverId,
                userId = userId,
                mediaType = normalizedMediaType,
                streamDecision = normalizedDecision,
                hwTranscode = hwTranscode,
            )
        val playbackDelta = dailyPlayback.getOrPut(playbackKey) { DailyPlaybackDelta() }
        playbackDelta.playCount += factor
        playbackDelta.watchDurationSec += duration
        playbackDelta.completedPlays += completedDelta
        playbackDelta.completionPercentBp += completionBpDelta

        val dimKey =
            DailyDimensionKey(
                utcDay = utcDay,
                serverId = serverId,
                userId = userId,
                librarySectionKey = normalizeLibrarySectionKey(librarySectionKey),
                playerPlatform = normalizePlatformKey(playerPlatform, playerProduct),
                clientName = normalizeClientKey(playerProduct, playerName),
            )
        val dimDelta = dailyDimension.getOrPut(dimKey) { CountDurationDelta() }
        dimDelta.playCount += factor
        dimDelta.watchDurationSec += duration

        if (normalizedMediaType == "movie" || normalizedMediaType == "episode") {
            val mediaKey =
                if (normalizedMediaType == "movie") {
                    ratingKey
                } else {
                    normalizeShowKey(grandparentTitle, title)
                }
            val monthlyKey =
                MonthlyMediaKey(
                    utcMonth = rollupUtcMonth(stoppedAtMs),
                    serverId = serverId,
                    userId = userId,
                    mediaType = normalizedMediaType,
                    mediaKey = mediaKey,
                )
            val monthlyDelta = monthlyMedia.getOrPut(monthlyKey) { CountDurationDelta() }
            monthlyDelta.playCount += factor
            monthlyDelta.watchDurationSec += duration
        }
    }

    fun clear() {
        dailyPlayback.clear()
        dailyDimension.clear()
        monthlyMedia.clear()
    }

    /** Applies accumulated deltas in strict composite-PK order, deleting any row whose `play_count <= 0`. */
    fun applyToDatabase() {
        applyDailyPlaybackDeltas()
        applyDailyDimensionDeltas()
        applyMonthlyMediaDeltas()
    }

    private fun applyDailyPlaybackDeltas() {
        val positive = ArrayList<Pair<DailyPlaybackKey, DailyPlaybackDelta>>()
        val nonPositive = ArrayList<Pair<DailyPlaybackKey, DailyPlaybackDelta>>()
        for ((key, delta) in dailyPlayback) {
            if (delta.isZero()) continue
            if (delta.playCount > 0L) positive += key to delta else nonPositive += key to delta
        }
        for (chunk in positive.chunked(ROLLUP_UPSERT_BATCH_SIZE)) {
            DailyPlaybackRollupsTable.batchUpsert(
                data = chunk,
                DailyPlaybackRollupsTable.utcDay,
                DailyPlaybackRollupsTable.serverId,
                DailyPlaybackRollupsTable.userId,
                DailyPlaybackRollupsTable.mediaType,
                DailyPlaybackRollupsTable.streamDecision,
                DailyPlaybackRollupsTable.hwTranscode,
                onUpdate = {
                    it[DailyPlaybackRollupsTable.playCount] =
                        DailyPlaybackRollupsTable.playCount + insertValue(DailyPlaybackRollupsTable.playCount)
                    it[DailyPlaybackRollupsTable.watchDurationSec] =
                        DailyPlaybackRollupsTable.watchDurationSec + insertValue(DailyPlaybackRollupsTable.watchDurationSec)
                    it[DailyPlaybackRollupsTable.completedPlays] =
                        DailyPlaybackRollupsTable.completedPlays + insertValue(DailyPlaybackRollupsTable.completedPlays)
                    it[DailyPlaybackRollupsTable.completionPercentBp] =
                        DailyPlaybackRollupsTable.completionPercentBp + insertValue(DailyPlaybackRollupsTable.completionPercentBp)
                },
                shouldReturnGeneratedValues = false,
            ) { (key, delta) ->
                this[DailyPlaybackRollupsTable.utcDay] = key.utcDay
                this[DailyPlaybackRollupsTable.serverId] = key.serverId
                this[DailyPlaybackRollupsTable.userId] = key.userId
                this[DailyPlaybackRollupsTable.mediaType] = key.mediaType
                this[DailyPlaybackRollupsTable.streamDecision] = key.streamDecision
                this[DailyPlaybackRollupsTable.hwTranscode] = key.hwTranscode
                this[DailyPlaybackRollupsTable.playCount] = delta.playCount
                this[DailyPlaybackRollupsTable.watchDurationSec] = delta.watchDurationSec
                this[DailyPlaybackRollupsTable.completedPlays] = delta.completedPlays
                this[DailyPlaybackRollupsTable.completionPercentBp] = delta.completionPercentBp
            }
        }
        for ((key, delta) in nonPositive) {
            val pkCond =
                (DailyPlaybackRollupsTable.utcDay eq key.utcDay) and
                    (DailyPlaybackRollupsTable.serverId eq key.serverId) and
                    (DailyPlaybackRollupsTable.userId eq key.userId) and
                    (DailyPlaybackRollupsTable.mediaType eq key.mediaType) and
                    (DailyPlaybackRollupsTable.streamDecision eq key.streamDecision) and
                    (DailyPlaybackRollupsTable.hwTranscode eq key.hwTranscode)
            DailyPlaybackRollupsTable.update({ pkCond }) {
                it[playCount] = playCount + delta.playCount
                it[watchDurationSec] = watchDurationSec + delta.watchDurationSec
                it[completedPlays] = completedPlays + delta.completedPlays
                it[completionPercentBp] = completionPercentBp + delta.completionPercentBp
            }
            if (delta.playCount < 0L) {
                DailyPlaybackRollupsTable.deleteWhere { pkCond and (DailyPlaybackRollupsTable.playCount lessEq 0L) }
            }
        }
    }

    private fun applyDailyDimensionDeltas() {
        val positive = ArrayList<Pair<DailyDimensionKey, CountDurationDelta>>()
        val nonPositive = ArrayList<Pair<DailyDimensionKey, CountDurationDelta>>()
        for ((key, delta) in dailyDimension) {
            if (delta.isZero()) continue
            if (delta.playCount > 0L) positive += key to delta else nonPositive += key to delta
        }
        for (chunk in positive.chunked(ROLLUP_UPSERT_BATCH_SIZE)) {
            DailyDimensionRollupsTable.batchUpsert(
                data = chunk,
                DailyDimensionRollupsTable.utcDay,
                DailyDimensionRollupsTable.serverId,
                DailyDimensionRollupsTable.userId,
                DailyDimensionRollupsTable.librarySectionKey,
                DailyDimensionRollupsTable.playerPlatform,
                DailyDimensionRollupsTable.clientName,
                onUpdate = {
                    it[DailyDimensionRollupsTable.playCount] =
                        DailyDimensionRollupsTable.playCount + insertValue(DailyDimensionRollupsTable.playCount)
                    it[DailyDimensionRollupsTable.watchDurationSec] =
                        DailyDimensionRollupsTable.watchDurationSec + insertValue(DailyDimensionRollupsTable.watchDurationSec)
                },
                shouldReturnGeneratedValues = false,
            ) { (key, delta) ->
                this[DailyDimensionRollupsTable.utcDay] = key.utcDay
                this[DailyDimensionRollupsTable.serverId] = key.serverId
                this[DailyDimensionRollupsTable.userId] = key.userId
                this[DailyDimensionRollupsTable.librarySectionKey] = key.librarySectionKey
                this[DailyDimensionRollupsTable.playerPlatform] = key.playerPlatform
                this[DailyDimensionRollupsTable.clientName] = key.clientName
                this[DailyDimensionRollupsTable.playCount] = delta.playCount
                this[DailyDimensionRollupsTable.watchDurationSec] = delta.watchDurationSec
            }
        }
        for ((key, delta) in nonPositive) {
            val pkCond =
                (DailyDimensionRollupsTable.utcDay eq key.utcDay) and
                    (DailyDimensionRollupsTable.serverId eq key.serverId) and
                    (DailyDimensionRollupsTable.userId eq key.userId) and
                    (DailyDimensionRollupsTable.librarySectionKey eq key.librarySectionKey) and
                    (DailyDimensionRollupsTable.playerPlatform eq key.playerPlatform) and
                    (DailyDimensionRollupsTable.clientName eq key.clientName)
            DailyDimensionRollupsTable.update({ pkCond }) {
                it[playCount] = playCount + delta.playCount
                it[watchDurationSec] = watchDurationSec + delta.watchDurationSec
            }
            if (delta.playCount < 0L) {
                DailyDimensionRollupsTable.deleteWhere { pkCond and (DailyDimensionRollupsTable.playCount lessEq 0L) }
            }
        }
    }

    private fun applyMonthlyMediaDeltas() {
        val positive = ArrayList<Pair<MonthlyMediaKey, CountDurationDelta>>()
        val nonPositive = ArrayList<Pair<MonthlyMediaKey, CountDurationDelta>>()
        for ((key, delta) in monthlyMedia) {
            if (delta.isZero()) continue
            if (delta.playCount > 0L) positive += key to delta else nonPositive += key to delta
        }
        for (chunk in positive.chunked(ROLLUP_UPSERT_BATCH_SIZE)) {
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
                },
                shouldReturnGeneratedValues = false,
            ) { (key, delta) ->
                this[MonthlyMediaRollupsTable.utcMonth] = key.utcMonth
                this[MonthlyMediaRollupsTable.serverId] = key.serverId
                this[MonthlyMediaRollupsTable.userId] = key.userId
                this[MonthlyMediaRollupsTable.mediaType] = key.mediaType
                this[MonthlyMediaRollupsTable.mediaKey] = key.mediaKey
                this[MonthlyMediaRollupsTable.playCount] = delta.playCount
                this[MonthlyMediaRollupsTable.watchDurationSec] = delta.watchDurationSec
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
            }
            if (delta.playCount < 0L) {
                MonthlyMediaRollupsTable.deleteWhere { pkCond and (MonthlyMediaRollupsTable.playCount lessEq 0L) }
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
    val playSum = DailyPlaybackRollupsTable.playCount.sum()
    val watchSum = DailyPlaybackRollupsTable.watchDurationSec.sum()
    val bpSum = DailyPlaybackRollupsTable.completionPercentBp.sum()
    val row =
        DailyPlaybackRollupsTable
            .select(playSum, watchSum, bpSum)
            .where { DailyPlaybackRollupsTable.serverId eq serverId }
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

    val rollupCountExpr = DailyPlaybackRollupsTable.playCount.sum()
    val rollupWatchedExpr = DailyPlaybackRollupsTable.watchDurationSec.sum()
    val rollupBpExpr = DailyPlaybackRollupsTable.completionPercentBp.sum()
    val rollupRow = DailyPlaybackRollupsTable.select(rollupCountExpr, rollupWatchedExpr, rollupBpExpr).single()
    val rollupCount = rollupRow[rollupCountExpr] ?: 0L
    val rollupWatched = rollupRow[rollupWatchedExpr] ?: 0L
    val rollupBp = rollupRow[rollupBpExpr] ?: 0L
    return rollupCount == historyCount &&
        rollupWatched == historySumWatched &&
        rollupBp == state[StatsRollupStateTable.historySumCompletionBp]
}

internal fun reconcileStatsRollupsInTransaction(nowMs: Long): Boolean {
    if (isStatsRollupStateInSync()) {
        return false
    }

    DailyPlaybackRollupsTable.deleteAll()
    DailyDimensionRollupsTable.deleteAll()
    MonthlyMediaRollupsTable.deleteAll()

    val batch = StatsRollupDeltaBatch()
    var rebuiltCount = 0L
    var rebuiltMaxStopped: Long? = null
    var rebuiltSumWatched = 0L
    var rebuiltSumCompletionBp = 0L
    var lastId: String? = null

    while (true) {
        val query =
            PlaybackHistoryTable
                .select(
                    PlaybackHistoryTable.id,
                    PlaybackHistoryTable.serverId,
                    PlaybackHistoryTable.userId,
                    PlaybackHistoryTable.mediaType,
                    PlaybackHistoryTable.ratingKey,
                    PlaybackHistoryTable.title,
                    PlaybackHistoryTable.grandparentTitle,
                    PlaybackHistoryTable.librarySectionKey,
                    PlaybackHistoryTable.watchedDurationSec,
                    PlaybackHistoryTable.completionPercent,
                    PlaybackHistoryTable.isWatched,
                    PlaybackHistoryTable.streamDecision,
                    PlaybackHistoryTable.hwTranscode,
                    PlaybackHistoryTable.playerPlatform,
                    PlaybackHistoryTable.playerProduct,
                    PlaybackHistoryTable.playerName,
                    PlaybackHistoryTable.stoppedAtMs,
                ).let { base ->
                    val cursor = lastId
                    if (cursor != null) base.where { PlaybackHistoryTable.id greater cursor } else base
                }.orderBy(PlaybackHistoryTable.id to SortOrder.ASC)
                .limit(REBUILD_STREAM_BATCH_SIZE)

        var rowsInChunk = 0
        for (row in query) {
            val rowId = row[PlaybackHistoryTable.id]
            val stoppedAtMs = row[PlaybackHistoryTable.stoppedAtMs]
            val watchedSec = row[PlaybackHistoryTable.watchedDurationSec]
            val completionPercent = row[PlaybackHistoryTable.completionPercent]
            batch.addRow(
                serverId = row[PlaybackHistoryTable.serverId],
                userId = row[PlaybackHistoryTable.userId],
                mediaType = row[PlaybackHistoryTable.mediaType],
                ratingKey = row[PlaybackHistoryTable.ratingKey],
                title = row[PlaybackHistoryTable.title],
                grandparentTitle = row[PlaybackHistoryTable.grandparentTitle],
                librarySectionKey = row[PlaybackHistoryTable.librarySectionKey],
                watchedDurationSec = watchedSec,
                completionPercent = completionPercent,
                isWatched = row[PlaybackHistoryTable.isWatched],
                streamDecision = row[PlaybackHistoryTable.streamDecision],
                hwTranscode = row[PlaybackHistoryTable.hwTranscode],
                playerPlatform = row[PlaybackHistoryTable.playerPlatform],
                playerProduct = row[PlaybackHistoryTable.playerProduct],
                playerName = row[PlaybackHistoryTable.playerName],
                stoppedAtMs = stoppedAtMs,
                sign = 1,
            )
            rebuiltCount++
            if (rebuiltMaxStopped == null || stoppedAtMs > rebuiltMaxStopped) {
                rebuiltMaxStopped = stoppedAtMs
            }
            rebuiltSumWatched += watchedSec.toLong()
            rebuiltSumCompletionBp += completionPercentToBp(completionPercent)
            lastId = rowId
            rowsInChunk++
        }

        if (batch.entryCount >= REBUILD_FLUSH_THRESHOLD) {
            batch.applyToDatabase()
            batch.clear()
        }
        if (rowsInChunk < REBUILD_STREAM_BATCH_SIZE) break
    }

    if (batch.entryCount > 0) {
        batch.applyToDatabase()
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
