package app.hononeko.miru.webhook

import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.GuardrailRuleType
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.TerminationAuditSource
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.session.SessionEvent
import app.hononeko.miru.session.StopReason
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val MILLIS_PER_SECOND = 1_000L

/**
 * Low-coupling seam for emitting outbound webhook events onto Miru's dedicated webhook rail.
 *
 * Producers depend only on this interface and never on target configuration, cooldown tracking,
 * user/server enrichment, or HTTP delivery. Implementations must be non-blocking.
 */
fun interface WebhookEmitter {
    fun emit(event: WebhookEvent): Boolean

    companion object {
        val Noop: WebhookEmitter = WebhookEmitter { false }
    }
}

/**
 * Typed domain events that flow across [WebhookRail]. Each variant declares its [eventType],
 * [cooldownScope], optional target-specific matching, and `details` JSON payload.
 */
sealed interface WebhookEvent {
    val eventType: WebhookEventType
    val timestampMs: Long
    val serverId: String?
    val userId: String?
    val session: WebhookSessionPayload?
    val cooldownScope: String

    /**
     * Evaluates whether [target] should receive this event and returns its event-specific `details`
     * object, or `null` if [target]'s per-target filters/thresholds exclude it.
     */
    fun detailsFor(target: WebhookTargetRecord): JsonObject?

    data class TranscodeStarted(
        override val serverId: String,
        override val userId: String,
        val sessionKey: String,
        val ratingKey: String,
        override val session: WebhookSessionPayload,
        val is4k: Boolean,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.TRANSCODE_STARTED
        override val cooldownScope: String = "$serverId:$sessionKey:$ratingKey"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject? {
            if (target.transcode4kOnly && !is4k) return null
            return buildJsonObject {
                put("hwTranscode", session.hwTranscode)
                put("is4k", is4k)
                session.videoResolution?.let { put("videoResolution", it) }
                session.videoCodec?.let { put("videoCodec", it) }
                session.transcodeVideoCodec?.let { put("transcodeVideoCodec", it) }
            }
        }

        companion object {
            fun fromSession(
                session: ActiveSessionRecord,
                is4k: Boolean,
                timestampMs: Long,
            ): TranscodeStarted =
                TranscodeStarted(
                    serverId = session.serverId,
                    userId = session.userId,
                    sessionKey = session.sessionKey,
                    ratingKey = session.media.ratingKey,
                    session = session.toWebhookSessionPayload(),
                    is4k = is4k,
                    timestampMs = timestampMs,
                )
        }
    }

    data class StreamConcurrentLimit(
        override val serverId: String,
        override val userId: String,
        override val session: WebhookSessionPayload,
        val activeStreamCount: Int,
        val trackedStreamCount: Int = activeStreamCount,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.STREAM_CONCURRENT_LIMIT
        override val cooldownScope: String = userId

        override fun detailsFor(target: WebhookTargetRecord): JsonObject? {
            if (activeStreamCount <= target.concurrentStreamThreshold) return null
            return buildJsonObject {
                put("activeStreamCount", activeStreamCount)
                put("threshold", target.concurrentStreamThreshold)
            }
        }
    }

    data class StreamBufferingSpike(
        override val serverId: String,
        override val userId: String,
        val sessionKey: String,
        val ratingKey: String,
        override val session: WebhookSessionPayload,
        val recentBufferingTimestampsMs: List<Long>,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.STREAM_BUFFERING_SPIKE
        override val cooldownScope: String = "$serverId:$sessionKey:$ratingKey"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject? {
            val windowCutoff = timestampMs - target.bufferingWindowSeconds.toLong() * MILLIS_PER_SECOND
            val recentCount = recentBufferingTimestampsMs.count { it >= windowCutoff }
            if (recentCount < target.bufferingSpikeThreshold) return null
            return buildJsonObject {
                put("bufferingCount", recentCount)
                put("threshold", target.bufferingSpikeThreshold)
                put("windowSeconds", target.bufferingWindowSeconds)
            }
        }
    }

    data class StreamTerminated(
        override val serverId: String,
        override val userId: String,
        val sessionKey: String,
        val ratingKey: String,
        override val session: WebhookSessionPayload,
        val reason: String,
        val source: TerminationAuditSource,
        val ruleType: GuardrailRuleType? = null,
        val actorName: String,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.STREAM_TERMINATED
        override val cooldownScope: String = "$serverId:$sessionKey:$ratingKey"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("reason", reason)
                put("source", source.name)
                put("actorName", actorName)
                ruleType?.let { put("ruleType", it.name) }
            }

        companion object {
            fun fromSession(
                session: ActiveSessionRecord,
                reason: String,
                source: TerminationAuditSource,
                actorName: String,
                timestampMs: Long,
                ruleType: GuardrailRuleType? = null,
            ): StreamTerminated =
                StreamTerminated(
                    serverId = session.serverId,
                    userId = session.userId,
                    sessionKey = session.sessionKey,
                    ratingKey = session.media.ratingKey,
                    session = session.toWebhookSessionPayload(),
                    reason = reason,
                    source = source,
                    ruleType = ruleType,
                    actorName = actorName,
                    timestampMs = timestampMs,
                )
        }
    }

    data class ServerUnreachable(
        override val serverId: String?,
        val consecutiveFailures: Int,
        val reason: String,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.SERVER_UNREACHABLE
        override val userId: String? = null
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = serverId ?: DEFAULT_SERVER_COOLDOWN_SCOPE

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("consecutiveFailures", consecutiveFailures)
                put("reason", WebhookUrlSafety.sanitizeErrorMessage(reason))
            }
    }

    data class ServerRecovered(
        override val serverId: String?,
        val outageDurationSec: Long,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.SERVER_RECOVERED
        override val userId: String? = null
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = serverId ?: DEFAULT_SERVER_COOLDOWN_SCOPE

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("outageDurationSec", outageDurationSec)
            }
    }

    data class PlaybackWatched(
        override val serverId: String,
        override val userId: String,
        override val session: WebhookSessionPayload,
        val history: PlaybackHistoryRecord,
        val watchedThresholdPercent: Int,
        val stopReason: StopReason,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.PLAYBACK_WATCHED
        override val cooldownScope: String = "$serverId:$userId:${history.media.ratingKey}"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("historyId", history.id)
                put("ratingKey", history.media.ratingKey)
                history.media.parentTitle?.takeIf { it.isNotBlank() }?.let { put("parentTitle", it) }
                history.media.parentIndex?.let { put("parentIndex", it) }
                history.media.mediaIndex?.let { put("mediaIndex", it) }
                history.media.year?.let { put("year", it) }
                history.media.librarySectionKey?.takeIf { it.isNotBlank() }?.let { put("librarySectionKey", it) }
                put("durationMs", history.media.durationMs)
                put("viewOffsetMs", history.viewOffsetMs)
                put("watchedDurationSec", history.watchedDurationSec)
                put("pausedDurationSec", history.pausedDurationSec)
                put("completionPercent", history.completionPercent)
                put("watchedThresholdPercent", watchedThresholdPercent)
                put("startedAtMs", history.startedAtMs)
                put("stoppedAtMs", history.stoppedAtMs)
                put("stopReason", stopReason.name)
            }

        companion object {
            fun fromStopped(
                event: SessionEvent.SessionStopped,
                history: PlaybackHistoryRecord,
                watchedThresholdPercent: Int,
            ): PlaybackWatched =
                PlaybackWatched(
                    serverId = event.serverId,
                    userId = event.session.userId,
                    session = toWatchedWebhookSessionPayload(event.session, history),
                    history = history,
                    watchedThresholdPercent = watchedThresholdPercent,
                    stopReason = event.reason,
                    timestampMs = event.timestampMs,
                )
        }
    }

    companion object {
        const val DEFAULT_SERVER_COOLDOWN_SCOPE = "plex"
    }
}
