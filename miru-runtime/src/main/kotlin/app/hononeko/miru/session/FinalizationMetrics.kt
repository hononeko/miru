package app.hononeko.miru.session

import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.logging.kv
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.SessionFinalizationOutcome
import app.hononeko.miru.persistence.model.calculateCompletionPercent
import org.slf4j.Logger
import app.hononeko.miru.session.event.SessionEvent
import app.hononeko.miru.session.event.StopReason

internal data class FinalizationMetrics(
    val pausedSec: Int,
    val watchedSec: Int,
    val completionPercent: Double,
    val isWatched: Boolean,
)

internal fun computeFinalizationMetrics(
    record: ActiveSessionRecord,
    pausedDurationMs: Long,
    stoppedAtMs: Long,
    config: SessionConfig,
): FinalizationMetrics {
    val wallSec = ((stoppedAtMs - record.startedAtMs).coerceAtLeast(0L) / SESSION_MILLIS_PER_SECOND).toInt()
    val pausedSec = (pausedDurationMs / SESSION_MILLIS_PER_SECOND).toInt().coerceAtMost(wallSec)
    val rawWatchedSec = (wallSec - pausedSec).coerceAtLeast(0)
    val isTrack = MediaPlaybackSemantics.isTrack(record.media.mediaType)
    // On progress-less music servers (viewOffsetMs == 0), Subsonic retains nowPlaying through a
    // staleness grace window after track completion; cap wall-clock listen duration at track length.
    val watchedSec =
        if (isTrack && record.viewOffsetMs == 0L && record.media.durationMs > 0L) {
            val trackDurationSec = (record.media.durationMs / SESSION_MILLIS_PER_SECOND).toInt().coerceAtLeast(1)
            rawWatchedSec.coerceAtMost(trackDurationSec)
        } else {
            rawWatchedSec
        }
    val effectiveViewOffsetMs =
        if (isTrack && record.media.durationMs > 0L) {
            maxOf(record.viewOffsetMs, watchedSec.toLong() * SESSION_MILLIS_PER_SECOND).coerceAtMost(record.media.durationMs)
        } else {
            record.viewOffsetMs
        }
    val completionPercent =
        if (MediaPlaybackSemantics.supportsCompletionPercent(record.media.mediaType)) {
            calculateCompletionPercent(effectiveViewOffsetMs, record.media.durationMs)
        } else {
            0.0
        }
    val isWatched =
        if (MediaPlaybackSemantics.usesDurationThresholdForWatched(record.media.mediaType)) {
            watchedSec >= config.minPlayDurationSeconds
        } else {
            completionPercent >= config.watchedThresholdPercent.toDouble()
        }
    return FinalizationMetrics(
        pausedSec = pausedSec,
        watchedSec = watchedSec,
        completionPercent = completionPercent,
        isWatched = isWatched,
    )
}

@Suppress("LongParameterList")
internal fun SessionFinalizationOutcome.toSessionStoppedEvent(
    serverId: String,
    record: ActiveSessionRecord,
    metrics: FinalizationMetrics,
    config: SessionConfig,
    reason: StopReason,
    eventTimestampMs: Long,
    lastLiveTech: StreamTechnicalInfo?,
    logger: Logger,
): SessionEvent.SessionStopped? =
    when (this) {
        SessionFinalizationOutcome.AlreadyFinalized -> {
            logger.debug(
                "Active session already finalized elsewhere {} {} {}",
                kv("serverId", serverId),
                kv("sessionKey", record.sessionKey),
                kv("ratingKey", record.media.ratingKey),
            )
            null
        }

        SessionFinalizationOutcome.BelowMinDuration -> {
            logger.debug(
                "Not recording a play shorter than the minimum {} {} {} {}",
                kv("serverId", serverId),
                kv("watchedSec", metrics.watchedSec),
                kv("minPlayDurationSec", config.minPlayDurationSeconds),
                kv("completionPercent", metrics.completionPercent),
            )
            SessionEvent.SessionStopped(
                serverId = serverId,
                key = record.key,
                timestampMs = eventTimestampMs,
                session = record,
                historyRecord = null,
                mergedIntoHistory = false,
                reason = reason,
                newlyWatched = false,
                liveTechnical = lastLiveTech,
            )
        }

        is SessionFinalizationOutcome.Merged ->
            SessionEvent.SessionStopped(
                serverId = serverId,
                key = record.key,
                timestampMs = eventTimestampMs,
                session = record,
                historyRecord = this.record,
                mergedIntoHistory = true,
                reason = reason,
                newlyWatched = !wasPreviouslyWatched && this.record.isWatched,
                liveTechnical = lastLiveTech,
            )

        is SessionFinalizationOutcome.Inserted ->
            SessionEvent.SessionStopped(
                serverId = serverId,
                key = record.key,
                timestampMs = eventTimestampMs,
                session = record,
                historyRecord = this.record,
                mergedIntoHistory = false,
                reason = reason,
                newlyWatched = this.record.isWatched,
                liveTechnical = lastLiveTech,
            )
    }
