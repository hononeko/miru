package app.hononeko.miru.persistence.rollup

import app.hononeko.miru.analytics.rollup.MONTHS_PER_YEAR
import app.hononeko.miru.analytics.rollup.rollupUtcDay
import app.hononeko.miru.analytics.rollup.rollupUtcHour
import app.hononeko.miru.analytics.rollup.watchRatioToBp
import app.hononeko.miru.domain.EffectiveStreamDecision
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.PlayerPlatformNormalizer
import app.hononeko.miru.domain.classifyStreamDecision
import app.hononeko.miru.domain.formatPlatformKey
import app.hononeko.miru.domain.formatPlayerPlatformKey
import app.hononeko.miru.domain.normalizeClientKey
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.jdbcConnection
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.table.DailyPlaybackRollupsTable
import app.hononeko.miru.persistence.table.HourlyPlaybackRollupsTable
import app.hononeko.miru.persistence.table.MonthlyDecisionRollupsTable
import app.hononeko.miru.persistence.table.MonthlyDimensionRollupsTable
import app.hononeko.miru.persistence.table.MonthlyMediaRollupsTable
import app.hononeko.miru.persistence.table.MonthlyStreamTechRollupsTable
import app.hononeko.miru.persistence.table.ServerHourlyPlaybackRollupsTable
import app.hononeko.miru.persistence.table.ServerMonthlyMediaRollupsTable
import app.hononeko.miru.persistence.table.YearlyMediaRollupsTable
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.coalesce
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.core.statements.UpdateStatement
import org.jetbrains.exposed.v1.core.statements.UpsertBuilder
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.batchUpsert
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.sql.PreparedStatement
import java.sql.Types
import java.time.LocalDate
import java.util.Locale

private const val ROLLUP_UPSERT_BATCH_SIZE = 1_024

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
    private val dailyDecision = HashMap<DailyDecisionKey, DailyDecisionDelta>()
    private val dailyMedia = HashMap<DailyMediaKey, DailyMediaRollupDelta>()
    private val serverDailyMedia = HashMap<ServerDailyMediaKey, DailyMediaRollupDelta>()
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
                dailyDecision.size +
                dailyMedia.size +
                serverDailyMedia.size +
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

        val completionExcludedDelta = if (MediaPlaybackSemantics.supportsCompletionPercent(normalizedMediaType)) 0L else factor
        val dailyDecisionKey =
            DailyDecisionKey(
                utcDay = utcDay,
                serverId = serverId,
                userId = userId,
                streamDecision = effectiveDecision.rollupKey,
                hwTranscode = effectiveDecision == EffectiveStreamDecision.HW_TRANSCODE,
            )
        val dailyDecisionDelta = dailyDecision.getOrPut(dailyDecisionKey) { DailyDecisionDelta() }
        dailyDecisionDelta.playCount += factor
        dailyDecisionDelta.watchDurationSec += duration
        dailyDecisionDelta.completedPlays += completedDelta
        dailyDecisionDelta.completionPercentBp += completionBpDelta
        dailyDecisionDelta.completionExcludedPlays += completionExcludedDelta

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
                utcDay = utcDay,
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

    @Suppress("LongParameterList")
    private fun addMediaRollupDeltas(
        utcDay: Long,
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
        if (!MediaPlaybackSemantics.isTrack(mediaType)) {
            val dailyDelta = dailyMedia.getOrPut(DailyMediaKey(utcDay, serverId, userId, mediaType, mediaKey)) { DailyMediaRollupDelta() }
            dailyDelta.playCount += factor
            dailyDelta.watchDurationSec += duration
            dailyDelta.completedPlays += completedDelta
            dailyDelta.watchRatioBp += watchRatioBpDelta

            val serverDailyDelta =
                serverDailyMedia.getOrPut(ServerDailyMediaKey(utcDay, serverId, mediaType, mediaKey)) { DailyMediaRollupDelta() }
            serverDailyDelta.playCount += factor
            serverDailyDelta.watchDurationSec += duration
            serverDailyDelta.completedPlays += completedDelta
            serverDailyDelta.watchRatioBp += watchRatioBpDelta
        }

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
        dailyDecision.clear()
        dailyMedia.clear()
        serverDailyMedia.clear()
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
        applyRollupDeltas(DAILY_DECISION_DELTA_SPEC, dailyDecision, insertOnly)
        applyRollupDeltas(DAILY_MEDIA_DELTA_SPEC, dailyMedia, insertOnly)
        applyRollupDeltas(SERVER_DAILY_MEDIA_DELTA_SPEC, serverDailyMedia, insertOnly)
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
 * Declarative descriptor for applying batched positive upserts and JDBC-batched non-positive
 * decrements/cleanup against a single stats rollup table in strict composite-PK order across both
 * SQLite and PostgreSQL.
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
    val nonPositiveUpdateSql: String,
    val bindNonPositiveUpdate: (PreparedStatement, SqlDialectOps, K, V) -> Unit,
    val deleteZeroSql: String,
    val bindPkParams: (PreparedStatement, SqlDialectOps, Int, K) -> Unit,
)

internal fun <T : Table, K : Comparable<K>, V> applyRollupDeltas(
    spec: RollupTableDeltaSpec<T, K, V>,
    source: Map<K, V>,
    insertOnly: Boolean,
) {
    if (source.isEmpty()) return
    val sorted = collectSortedNonZeroDeltas(source, spec.isZero)
    if (sorted.isEmpty()) return
    // Partition into maximal contiguous same-sign runs strictly along ascending composite-PK order.
    // Pure-positive imports execute as a single batch; mixed-sign merges never lock positive keys
    // ahead of smaller non-positive keys, preventing PostgreSQL AB-BA row-lock deadlocks.
    var idx = 0
    while (idx < sorted.size) {
        val isPositive = spec.playCountDelta(sorted[idx].second) > 0L
        var end = idx + 1
        while (end < sorted.size && (spec.playCountDelta(sorted[end].second) > 0L) == isPositive) {
            end++
        }
        val run = sorted.subList(idx, end)
        if (isPositive) {
            applyPositiveBatches(spec, run, insertOnly)
        } else {
            applyNonPositiveBatches(spec, run)
        }
        idx = end
    }
}

private fun <T : Table, K : Comparable<K>, V> applyPositiveBatches(
    spec: RollupTableDeltaSpec<T, K, V>,
    positive: List<Pair<K, V>>,
    insertOnly: Boolean,
) {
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
}

private fun <T : Table, K : Comparable<K>, V> applyNonPositiveBatches(
    spec: RollupTableDeltaSpec<T, K, V>,
    nonPositive: List<Pair<K, V>>,
) {
    val tx = TransactionManager.current()
    val jdbc = tx.jdbcConnection()
    val dialect = SqlDialectOps.forDatabase(tx.db)

    // Only delete keys whose UPDATE actually matched a row (or returned unknown count), avoiding
    // out-of-order lock probes on keys that did not exist during the ascending-PK UPDATE pass.
    val toDelete = ArrayList<K>()
    jdbc.prepareStatement(spec.nonPositiveUpdateSql).use { stmt ->
        for (chunk in nonPositive.chunked(ROLLUP_UPSERT_BATCH_SIZE)) {
            for ((key, delta) in chunk) {
                spec.bindNonPositiveUpdate(stmt, dialect, key, delta)
                stmt.addBatch()
            }
            val counts = stmt.executeBatch()
            for ((i, entry) in chunk.withIndex()) {
                val (key, delta) = entry
                if (spec.playCountDelta(delta) < 0L && counts[i] != 0) {
                    toDelete += key
                }
            }
        }
    }

    if (toDelete.isEmpty()) return
    jdbc.prepareStatement(spec.deleteZeroSql).use { stmt ->
        for (chunk in toDelete.chunked(ROLLUP_UPSERT_BATCH_SIZE)) {
            for (key in chunk) {
                spec.bindPkParams(stmt, dialect, 1, key)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }
}

private fun <K : Comparable<K>, V> collectSortedNonZeroDeltas(
    source: Map<K, V>,
    isZero: (V) -> Boolean,
): ArrayList<Pair<K, V>> {
    val entries = ArrayList<Pair<K, V>>(source.size)
    for ((key, delta) in source) {
        if (!isZero(delta)) entries += key to delta
    }
    if (entries.size > 1) entries.sortBy { it.first }
    return entries
}

internal fun pkWhereClause(keys: Array<Column<*>>): String = keys.joinToString(" AND ") { "${it.name} = ?" }

private fun <T : Table, K : Comparable<K>> countDurationDeltaSpec(
    table: T,
    keys: Array<Column<*>>,
    playCountColumn: Column<Long>,
    watchDurationSecColumn: Column<Long>,
    populateKey: UpdateBuilder<*>.(K) -> Unit,
    bindPkParams: (PreparedStatement, SqlDialectOps, Int, K) -> Unit,
): RollupTableDeltaSpec<T, K, CountDurationDelta> {
    val wherePk = pkWhereClause(keys)
    return RollupTableDeltaSpec(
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
        nonPositiveUpdateSql =
            "UPDATE ${table.tableName} " +
                "SET ${playCountColumn.name} = ${playCountColumn.name} + ?, " +
                "${watchDurationSecColumn.name} = ${watchDurationSecColumn.name} + ? " +
                "WHERE $wherePk",
        bindNonPositiveUpdate = { stmt, dialect, key, delta ->
            stmt.setLong(1, delta.playCount)
            stmt.setLong(2, delta.watchDurationSec)
            bindPkParams(stmt, dialect, 3, key)
        },
        deleteZeroSql = "DELETE FROM ${table.tableName} WHERE $wherePk AND ${playCountColumn.name} <= 0",
        bindPkParams = bindPkParams,
    )
}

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
    bindPkParams: (PreparedStatement, SqlDialectOps, Int, K) -> Unit,
): RollupTableDeltaSpec<T, K, MediaRollupDelta> {
    val wherePk = pkWhereClause(keys)
    return RollupTableDeltaSpec(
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
        nonPositiveUpdateSql =
            "UPDATE ${table.tableName} " +
                "SET ${playCountColumn.name} = ${playCountColumn.name} + ?, " +
                "${watchDurationSecColumn.name} = ${watchDurationSecColumn.name} + ?, " +
                "${completedPlaysColumn.name} = ${completedPlaysColumn.name} + ?, " +
                "${watchRatioBpColumn.name} = ${watchRatioBpColumn.name} + ?, " +
                "${mediaEntityIdColumn.name} = COALESCE(?, ${mediaEntityIdColumn.name}) " +
                "WHERE $wherePk",
        bindNonPositiveUpdate = { stmt, dialect, key, delta ->
            stmt.setLong(1, delta.playCount)
            stmt.setLong(2, delta.watchDurationSec)
            stmt.setLong(3, delta.completedPlays)
            stmt.setLong(4, delta.watchRatioBp)
            val entityId = delta.mediaEntityId
            if (entityId != null) {
                stmt.setLong(5, entityId)
            } else {
                stmt.setNull(5, Types.BIGINT)
            }
            bindPkParams(stmt, dialect, 6, key)
        },
        deleteZeroSql = "DELETE FROM ${table.tableName} WHERE $wherePk AND ${playCountColumn.name} <= 0",
        bindPkParams = bindPkParams,
    )
}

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
        bindPkParams = { stmt, _, startIdx, key ->
            stmt.setLong(startIdx, key.utcDay)
            stmt.setString(startIdx + 1, key.serverId)
            stmt.setString(startIdx + 2, key.userId)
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
        bindPkParams = { stmt, _, startIdx, key ->
            stmt.setLong(startIdx, key.utcHour)
            stmt.setString(startIdx + 1, key.serverId)
            stmt.setString(startIdx + 2, key.userId)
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
        bindPkParams = { stmt, _, startIdx, key ->
            stmt.setLong(startIdx, key.utcHour)
            stmt.setString(startIdx + 1, key.serverId)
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
        bindPkParams = { stmt, _, startIdx, key ->
            stmt.setInt(startIdx, key.utcMonth)
            stmt.setString(startIdx + 1, key.serverId)
            stmt.setString(startIdx + 2, key.userId)
            stmt.setInt(startIdx + 3, key.deviceDimId)
            stmt.setInt(startIdx + 4, key.streamProfileDimId)
        },
    )

private val MONTHLY_DECISION_KEYS: Array<Column<*>> =
    arrayOf(
        MonthlyDecisionRollupsTable.utcMonth,
        MonthlyDecisionRollupsTable.serverId,
        MonthlyDecisionRollupsTable.userId,
        MonthlyDecisionRollupsTable.streamDecision,
        MonthlyDecisionRollupsTable.hwTranscode,
    )

private val MONTHLY_DECISION_PK_WHERE = pkWhereClause(MONTHLY_DECISION_KEYS)

private val MONTHLY_DECISION_DELTA_SPEC =
    RollupTableDeltaSpec<MonthlyDecisionRollupsTable, MonthlyDecisionKey, DecisionDelta>(
        table = MonthlyDecisionRollupsTable,
        keys = MONTHLY_DECISION_KEYS,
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
        nonPositiveUpdateSql =
            "UPDATE ${MonthlyDecisionRollupsTable.tableName} " +
                "SET play_count = play_count + ?, " +
                "watch_duration_sec = watch_duration_sec + ?, " +
                "completed_plays = completed_plays + ?, " +
                "completion_percent_bp = completion_percent_bp + ? " +
                "WHERE $MONTHLY_DECISION_PK_WHERE",
        bindNonPositiveUpdate = { stmt, dialect, key, delta ->
            stmt.setLong(1, delta.playCount)
            stmt.setLong(2, delta.watchDurationSec)
            stmt.setLong(3, delta.completedPlays)
            stmt.setLong(4, delta.completionPercentBp)
            stmt.setInt(5, key.utcMonth)
            stmt.setString(6, key.serverId)
            stmt.setString(7, key.userId)
            stmt.setString(8, key.streamDecision)
            dialect.bindBoolean(stmt, 9, key.hwTranscode)
        },
        deleteZeroSql =
            "DELETE FROM ${MonthlyDecisionRollupsTable.tableName} " +
                "WHERE $MONTHLY_DECISION_PK_WHERE AND play_count <= 0",
        bindPkParams = { stmt, dialect, startIdx, key ->
            stmt.setInt(startIdx, key.utcMonth)
            stmt.setString(startIdx + 1, key.serverId)
            stmt.setString(startIdx + 2, key.userId)
            stmt.setString(startIdx + 3, key.streamDecision)
            dialect.bindBoolean(stmt, startIdx + 4, key.hwTranscode)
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
        bindPkParams = { stmt, _, startIdx, key ->
            stmt.setInt(startIdx, key.utcMonth)
            stmt.setString(startIdx + 1, key.serverId)
            stmt.setString(startIdx + 2, key.userId)
            stmt.setString(startIdx + 3, key.dimensionType)
            stmt.setString(startIdx + 4, key.dimensionKey)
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
        bindPkParams = { stmt, _, startIdx, key ->
            stmt.setInt(startIdx, key.utcMonth)
            stmt.setString(startIdx + 1, key.serverId)
            stmt.setString(startIdx + 2, key.userId)
            stmt.setString(startIdx + 3, key.mediaType)
            stmt.setString(startIdx + 4, key.mediaKey)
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
        bindPkParams = { stmt, _, startIdx, key ->
            stmt.setInt(startIdx, key.utcMonth)
            stmt.setString(startIdx + 1, key.serverId)
            stmt.setString(startIdx + 2, key.mediaType)
            stmt.setString(startIdx + 3, key.mediaKey)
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
        bindPkParams = { stmt, _, startIdx, key ->
            stmt.setInt(startIdx, key.utcYear)
            stmt.setString(startIdx + 1, key.serverId)
            stmt.setString(startIdx + 2, key.mediaType)
            stmt.setString(startIdx + 3, key.mediaKey)
        },
    )
