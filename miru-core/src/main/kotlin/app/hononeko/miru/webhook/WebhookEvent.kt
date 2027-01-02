package app.hononeko.miru.webhook

import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.GuardrailRuleType
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.TerminationAuditSource
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.session.event.SessionEvent
import app.hononeko.miru.session.event.StopReason
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val KBPS_PER_MBPS = 1_000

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

data class StaleMediaWebhookItem(
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val grandparentTitle: String? = null,
    val year: Int? = null,
    val fileSizeBytes: Long? = null,
    val videoResolution: String? = null,
    val addedAtMs: Long,
    val lastPlayedAtMs: Long? = null,
    val daysSinceAdded: Long,
    val daysSinceLastPlayed: Long? = null,
    val playCount: Long = 0,
) {
    fun toJsonObject(): JsonObject =
        buildJsonObject {
            put("ratingKey", ratingKey)
            put("mediaType", mediaType)
            put("title", title)
            grandparentTitle?.takeIf { it.isNotBlank() }?.let { put("grandparentTitle", it) }
            year?.let { put("year", it) }
            fileSizeBytes?.let { put("fileSizeBytes", it) }
            videoResolution?.takeIf { it.isNotBlank() }?.let { put("videoResolution", it) }
            put("addedAtMs", addedAtMs)
            lastPlayedAtMs?.let { put("lastPlayedAtMs", it) }
            put("daysSinceAdded", daysSinceAdded)
            daysSinceLastPlayed?.let { put("daysSinceLastPlayed", it) }
            put("playCount", playCount)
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
     * Whether a `null` [serverId] should fall back to the default configured media server summary
     * (true for server-health/realtime events, false for Miru-wide account/auth/import events).
     */
    val resolvesDefaultServer: Boolean
        get() = false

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
            val filter = target.eventFilterFor<WebhookEventFilter.Transcode>(eventType) ?: return null
            if (!filter.matches(is4k = is4k, hwTranscode = session.hwTranscode)) return null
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

    data class StreamDecisionChanged(
        override val serverId: String,
        override val userId: String,
        val sessionKey: String,
        val ratingKey: String,
        override val session: WebhookSessionPayload,
        val previousStreamDecision: String,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.STREAM_DECISION_CHANGED
        override val cooldownScope: String = "$serverId:$sessionKey:$ratingKey"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("previousStreamDecision", previousStreamDecision)
                put("streamDecision", session.streamDecision)
                session.videoDecision?.let { put("videoDecision", it) }
                session.audioDecision?.let { put("audioDecision", it) }
                put("hwTranscode", session.hwTranscode)
                session.videoResolution?.let { put("videoResolution", it) }
                session.videoCodec?.let { put("videoCodec", it) }
                session.transcodeVideoCodec?.let { put("transcodeVideoCodec", it) }
                session.audioCodec?.let { put("audioCodec", it) }
                session.transcodeAudioCodec?.let { put("transcodeAudioCodec", it) }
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
            val filter = target.eventFilterFor<WebhookEventFilter.ConcurrentStream>(eventType) ?: return null
            if (!filter.exceeds(activeStreamCount)) return null
            return buildJsonObject {
                put("activeStreamCount", activeStreamCount)
                put("threshold", filter.threshold)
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
            val filter = target.eventFilterFor<WebhookEventFilter.BufferingSpike>(eventType) ?: return null
            val recentCount = filter.countWithinWindow(recentBufferingTimestampsMs, timestampMs)
            if (!filter.matchesCount(recentCount)) return null
            return buildJsonObject {
                put("bufferingCount", recentCount)
                put("threshold", filter.spikeThreshold)
                put("windowSeconds", filter.windowSeconds)
            }
        }
    }

    data class BandwidthThreshold(
        override val serverId: String,
        val wanBandwidthKbps: Int,
        val totalBandwidthKbps: Int,
        val wanStreamCount: Int,
        val activeStreamCount: Int,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.BANDWIDTH_THRESHOLD
        override val userId: String? = null
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = serverId

        override fun detailsFor(target: WebhookTargetRecord): JsonObject? {
            val filter = target.eventFilterFor<WebhookEventFilter.Bandwidth>(eventType) ?: return null
            if (!filter.exceeds(wanBandwidthKbps, totalBandwidthKbps)) return null
            val effectiveKbps = filter.effectiveKbps(wanBandwidthKbps, totalBandwidthKbps)
            val streamCount = if (filter.wanOnly) wanStreamCount else activeStreamCount
            return buildJsonObject {
                put("bandwidthKbps", effectiveKbps)
                put("bandwidthMbps", roundWebhookNumber(effectiveKbps.toDouble() / KBPS_PER_MBPS))
                put("thresholdMbps", filter.thresholdMbps)
                put("wanOnly", filter.wanOnly)
                put("streamCount", streamCount)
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

    data class StreamTerminateFailed(
        override val serverId: String,
        override val userId: String,
        val sessionKey: String,
        val ratingKey: String,
        override val session: WebhookSessionPayload,
        val reason: String,
        val source: TerminationAuditSource,
        val ruleType: GuardrailRuleType? = null,
        val actorName: String,
        val errorMessage: String,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.STREAM_TERMINATE_FAILED
        override val cooldownScope: String = "$serverId:$sessionKey:$ratingKey"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("reason", reason)
                put("source", source.name)
                put("actorName", actorName)
                ruleType?.let { put("ruleType", it.name) }
                put("errorMessage", WebhookUrlSafety.sanitizeErrorMessage(errorMessage))
            }
    }

    data class GuardrailWarned(
        override val serverId: String,
        override val userId: String,
        val sessionKey: String,
        val ratingKey: String,
        override val session: WebhookSessionPayload,
        val ruleType: GuardrailRuleType,
        val reason: String,
        val actorName: String,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.GUARDRAIL_WARNED
        override val cooldownScope: String = "$serverId:$sessionKey:$ratingKey:${ruleType.name}"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("ruleType", ruleType.name)
                put("reason", reason)
                put("actorName", actorName)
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
        override val resolvesDefaultServer: Boolean = true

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
        override val resolvesDefaultServer: Boolean = true

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("outageDurationSec", outageDurationSec)
            }
    }

    data class ServerRealtimeDegraded(
        override val serverId: String?,
        val state: String,
        val degradedAfterSec: Long,
        val reconnectAttempts: Int,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.SERVER_REALTIME_DEGRADED
        override val userId: String? = null
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = serverId ?: DEFAULT_SERVER_COOLDOWN_SCOPE
        override val resolvesDefaultServer: Boolean = true

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("state", state)
                put("degradedAfterSec", degradedAfterSec)
                put("reconnectAttempts", reconnectAttempts)
            }
    }

    data class ServerRealtimeRestored(
        override val serverId: String?,
        val degradedDurationSec: Long,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.SERVER_REALTIME_RESTORED
        override val userId: String? = null
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = serverId ?: DEFAULT_SERVER_COOLDOWN_SCOPE
        override val resolvesDefaultServer: Boolean = true

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("degradedDurationSec", degradedDurationSec)
            }
    }

    data class PlaybackStarted(
        override val serverId: String,
        override val userId: String,
        val sessionKey: String,
        override val session: WebhookSessionPayload,
        val media: MediaMetadataRecord,
        val viewOffsetMs: Long,
        val location: String? = null,
        val playerMachineId: String? = null,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.PLAYBACK_STARTED
        override val cooldownScope: String = "$serverId:$sessionKey:${media.ratingKey}"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                putOptionalMediaFields(media)
                put("viewOffsetMs", viewOffsetMs)
                location?.takeIf { it.isNotBlank() }?.let { put("location", it) }
                playerMachineId?.takeIf { it.isNotBlank() }?.let { put("playerMachineId", it) }
            }
    }

    data class PlaybackStopped(
        override val serverId: String,
        override val userId: String,
        val sessionKey: String,
        override val session: WebhookSessionPayload,
        val media: MediaMetadataRecord,
        val historyId: String? = null,
        val viewOffsetMs: Long,
        val watchedDurationSec: Int,
        val pausedDurationSec: Int,
        val completionPercent: Double,
        val watched: Boolean,
        val stopReason: StopReason,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.PLAYBACK_STOPPED
        override val cooldownScope: String = "$serverId:$sessionKey:${media.ratingKey}"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                historyId?.takeIf { it.isNotBlank() }?.let { put("historyId", it) }
                putOptionalMediaFields(media)
                put("viewOffsetMs", viewOffsetMs)
                put("watchedDurationSec", watchedDurationSec)
                put("pausedDurationSec", pausedDurationSec)
                put("completionPercent", completionPercent)
                put("watched", watched)
                put("stopReason", stopReason.name)
            }
    }

    data class PlaybackPaused(
        override val serverId: String,
        override val userId: String,
        val sessionKey: String,
        val ratingKey: String,
        override val session: WebhookSessionPayload,
        val previousState: String,
        val viewOffsetMs: Long,
        val durationMs: Long? = null,
        val pausedDurationSec: Int = 0,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.PLAYBACK_PAUSED
        override val cooldownScope: String = "$serverId:$sessionKey:$ratingKey"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("ratingKey", ratingKey)
                put("previousState", previousState)
                put("viewOffsetMs", viewOffsetMs)
                durationMs?.let { put("durationMs", it) }
                put("pausedDurationSec", pausedDurationSec)
            }
    }

    data class PlaybackResumed(
        override val serverId: String,
        override val userId: String,
        val sessionKey: String,
        val ratingKey: String,
        override val session: WebhookSessionPayload,
        val previousState: String,
        val viewOffsetMs: Long,
        val durationMs: Long? = null,
        val pausedDurationSec: Int = 0,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.PLAYBACK_RESUMED
        override val cooldownScope: String = "$serverId:$sessionKey:$ratingKey"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("ratingKey", ratingKey)
                put("previousState", previousState)
                put("viewOffsetMs", viewOffsetMs)
                durationMs?.let { put("durationMs", it) }
                put("pausedDurationSec", pausedDurationSec)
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
                putOptionalMediaFields(history.media)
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

    data class LibraryItemAdded(
        override val serverId: String,
        val sectionKey: String,
        val sectionTitle: String,
        val mediaType: String,
        val ratingKey: String,
        val title: String,
        val grandparentTitle: String? = null,
        val parentTitle: String? = null,
        val year: Int? = null,
        val videoResolution: String? = null,
        val addedCount: Int = 1,
        val itemTitles: List<String> = listOf(title),
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.LIBRARY_ITEM_ADDED
        override val userId: String? = null
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = "$serverId:$sectionKey:$mediaType:${grandparentTitle ?: ratingKey}"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("sectionKey", sectionKey)
                put("sectionTitle", sectionTitle)
                put("mediaType", mediaType)
                put("ratingKey", ratingKey)
                put("title", title)
                grandparentTitle?.takeIf { it.isNotBlank() }?.let { put("grandparentTitle", it) }
                parentTitle?.takeIf { it.isNotBlank() }?.let { put("parentTitle", it) }
                year?.let { put("year", it) }
                videoResolution?.takeIf { it.isNotBlank() }?.let { put("videoResolution", it) }
                put("addedCount", addedCount)
                put("itemTitles", JsonArray(itemTitles.map { JsonPrimitive(it) }))
            }
    }

    data class LibrarySyncCompleted(
        override val serverId: String,
        val mode: String,
        val syncedSections: Int,
        val totalItemsSynced: Int,
        val snapshotsCreated: Int,
        val prunedItems: Int,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.LIBRARY_SYNC_COMPLETED
        override val userId: String? = null
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = "$serverId:${mode.lowercase()}"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("mode", mode)
                put("syncedSections", syncedSections)
                put("totalItemsSynced", totalItemsSynced)
                put("snapshotsCreated", snapshotsCreated)
                put("prunedItems", prunedItems)
            }
    }

    data class LibrarySyncFailed(
        override val serverId: String,
        val mode: String,
        val syncedSections: Int,
        val failedSections: Int,
        val reason: String,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.LIBRARY_SYNC_FAILED
        override val userId: String? = null
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = "$serverId:${mode.lowercase()}"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("mode", mode)
                put("syncedSections", syncedSections)
                put("failedSections", failedSections)
                put("reason", WebhookUrlSafety.sanitizeErrorMessage(reason))
            }
    }

    data class LibraryStaleMediaDetected(
        override val serverId: String,
        val sectionKey: String,
        val sectionTitle: String,
        val sectionType: String,
        val unwatchedDays: Int,
        val totalStaleCount: Long,
        val totalReclaimableBytes: Long,
        val neverPlayedCount: Long,
        val truncated: Boolean,
        val items: List<StaleMediaWebhookItem>,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.LIBRARY_STALE_MEDIA_DETECTED
        override val userId: String? = null
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = "$serverId:$sectionKey"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject? {
            val filter = target.eventFilterFor<WebhookEventFilter.StaleMedia>(eventType) ?: return null
            if (!filter.matches(unwatchedDays)) return null
            return buildJsonObject {
                put("sectionKey", sectionKey)
                put("sectionTitle", sectionTitle)
                put("sectionType", sectionType)
                put("unwatchedDays", unwatchedDays)
                put("totalStaleCount", totalStaleCount)
                put("totalReclaimableBytes", totalReclaimableBytes)
                put("neverPlayedCount", neverPlayedCount)
                put("truncated", truncated)
                put("items", JsonArray(items.map { it.toJsonObject() }))
            }
        }
    }

    data class UserNewDevice(
        override val serverId: String,
        override val userId: String,
        override val session: WebhookSessionPayload,
        val playerMachineId: String,
        val playerName: String? = null,
        val playerPlatform: String? = null,
        val playerProduct: String? = null,
        val location: String? = null,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.USER_NEW_DEVICE
        override val cooldownScope: String = "$serverId:$userId:$playerMachineId"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("playerMachineId", playerMachineId)
                playerName?.takeIf { it.isNotBlank() }?.let { put("playerName", it) }
                playerPlatform?.takeIf { it.isNotBlank() }?.let { put("playerPlatform", it) }
                playerProduct?.takeIf { it.isNotBlank() }?.let { put("playerProduct", it) }
                location?.takeIf { it.isNotBlank() }?.let { put("location", it) }
            }
    }

    data class UserAdded(
        override val serverId: String,
        override val userId: String,
        val externalUserId: String,
        val username: String,
        val isAdmin: Boolean,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.USER_ADDED
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = "$serverId:$userId"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("externalUserId", externalUserId)
                put("username", username)
                put("isAdmin", isAdmin)
            }
    }

    data class UserAccessRevoked(
        override val serverId: String,
        override val userId: String,
        val externalUserId: String,
        val username: String,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.USER_ACCESS_REVOKED
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = "$serverId:$userId"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("externalUserId", externalUserId)
                put("username", username)
            }
    }

    data class AuthUnlinkedUserLogin(
        val accountId: String,
        val username: String,
        val authProvider: String = "OIDC",
        val email: String? = null,
        val emailVerified: Boolean? = null,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.AUTH_UNLINKED_USER_LOGIN
        override val serverId: String? = null
        override val userId: String? = null
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = "${authProvider.lowercase()}:$accountId"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("accountId", accountId)
                put("username", username)
                put("authProvider", authProvider)
                email?.takeIf { it.isNotBlank() }?.let { put("email", it) }
                emailVerified?.let { put("emailVerified", it) }
            }
    }

    data class AuthRateLimited(
        val endpoint: String,
        val limitType: String,
        val clientIp: String,
        val username: String? = null,
        val retryAfterSeconds: Int,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.AUTH_RATE_LIMITED
        override val serverId: String? = null
        override val userId: String? = null
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = "$endpoint:$limitType:${username ?: clientIp}"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("endpoint", endpoint)
                put("limitType", limitType)
                put("clientIp", clientIp)
                username?.takeIf { it.isNotBlank() }?.let { put("username", it) }
                put("retryAfterSeconds", retryAfterSeconds)
            }
    }

    data class ImportCompleted(
        override val serverId: String?,
        val jobId: String,
        val dryRun: Boolean,
        val usersUpserted: Int,
        val historyImported: Int,
        val historySkippedDuplicate: Int,
        val malformedRows: Int,
        val durationMs: Long,
        override val timestampMs: Long,
        val source: String,
    ) : WebhookEvent {
        init {
            require(source.isNotBlank()) { "ImportCompleted source must not be blank" }
        }

        override val eventType: WebhookEventType = WebhookEventType.IMPORT_COMPLETED
        override val userId: String? = null
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = jobId

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("source", source)
                put("jobId", jobId)
                put("dryRun", dryRun)
                put("usersUpserted", usersUpserted)
                put("historyImported", historyImported)
                put("historySkippedDuplicate", historySkippedDuplicate)
                put("malformedRows", malformedRows)
                put("durationMs", durationMs)
            }
    }

    data class ImportFailed(
        override val serverId: String?,
        val jobId: String,
        val dryRun: Boolean,
        val reason: String,
        val durationMs: Long,
        override val timestampMs: Long,
        val source: String,
    ) : WebhookEvent {
        init {
            require(source.isNotBlank()) { "ImportFailed source must not be blank" }
        }

        override val eventType: WebhookEventType = WebhookEventType.IMPORT_FAILED
        override val userId: String? = null
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = jobId

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("source", source)
                put("jobId", jobId)
                put("dryRun", dryRun)
                put("reason", WebhookUrlSafety.sanitizeErrorMessage(reason))
                put("durationMs", durationMs)
            }
    }

    data class BackupCompleted(
        val backupId: String,
        val filename: String,
        val trigger: String,
        val compressedSizeBytes: Long,
        val uncompressedSizeBytes: Long,
        val sha256: String,
        val schemaVersion: String? = null,
        val durationMs: Long,
        val verified: Boolean,
        val prunedCount: Int = 0,
        val storageLocations: List<String>? = null,
        val s3Key: String? = null,
        val encrypted: Boolean? = null,
        val s3PrunedCount: Int? = null,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.BACKUP_COMPLETED
        override val serverId: String? = null
        override val userId: String? = null
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = backupId

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("backupId", backupId)
                put("filename", filename)
                put("trigger", trigger)
                put("compressedSizeBytes", compressedSizeBytes)
                put("uncompressedSizeBytes", uncompressedSizeBytes)
                put("sha256", sha256)
                schemaVersion?.takeIf { it.isNotBlank() }?.let { put("schemaVersion", it) }
                put("durationMs", durationMs)
                put("verified", verified)
                put("prunedCount", prunedCount)
                storageLocations?.takeIf { it.isNotEmpty() }?.let { locs ->
                    put("storageLocations", JsonArray(locs.map { JsonPrimitive(it) }))
                }
                s3Key?.takeIf { it.isNotBlank() }?.let { put("s3Key", it) }
                encrypted?.let { put("encrypted", it) }
                s3PrunedCount?.let { put("s3PrunedCount", it) }
            }
    }

    data class BackupFailed(
        val trigger: String,
        val error: String,
        val durationMs: Long,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.BACKUP_FAILED
        override val serverId: String? = null
        override val userId: String? = null
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = "backup:${trigger.lowercase()}"

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("trigger", trigger)
                put("error", WebhookUrlSafety.sanitizeErrorMessage(error))
                put("durationMs", durationMs)
            }
    }

    data class MediaRequestCreated(
        val requestId: String,
        val externalRequestId: String,
        val sourceType: String,
        val sourceDisplayName: String,
        override val serverId: String? = null,
        val mediaType: String,
        val title: String,
        val year: Int? = null,
        val is4k: Boolean = false,
        val seasons: List<Int> = emptyList(),
        val requestStatus: String,
        val needsApproval: Boolean,
        val requesterName: String,
        override val userId: String? = null,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.MEDIA_REQUEST_CREATED
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = requestId

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                putMediaRequestFields(
                    requestId = requestId,
                    externalRequestId = externalRequestId,
                    sourceType = sourceType,
                    sourceDisplayName = sourceDisplayName,
                    mediaType = mediaType,
                    title = title,
                    year = year,
                    is4k = is4k,
                    seasons = seasons,
                    requestStatus = requestStatus,
                    requesterName = requesterName,
                )
                put("needsApproval", needsApproval)
            }
    }

    data class MediaRequestFailed(
        val requestId: String,
        val externalRequestId: String,
        val sourceType: String,
        val sourceDisplayName: String,
        override val serverId: String? = null,
        val mediaType: String,
        val title: String,
        val year: Int? = null,
        val is4k: Boolean = false,
        val seasons: List<Int> = emptyList(),
        val requestStatus: String,
        val requesterName: String,
        val outcomeReason: String? = null,
        override val userId: String? = null,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.MEDIA_REQUEST_FAILED
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = requestId

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                putMediaRequestFields(
                    requestId = requestId,
                    externalRequestId = externalRequestId,
                    sourceType = sourceType,
                    sourceDisplayName = sourceDisplayName,
                    mediaType = mediaType,
                    title = title,
                    year = year,
                    is4k = is4k,
                    seasons = seasons,
                    requestStatus = requestStatus,
                    requesterName = requesterName,
                )
                outcomeReason?.trim()?.takeIf(String::isNotEmpty)?.let { put("outcomeReason", it) }
            }
    }

    data class MediaRequestAvailable(
        val requestId: String,
        val externalRequestId: String,
        val sourceType: String,
        val sourceDisplayName: String,
        override val serverId: String? = null,
        val mediaType: String,
        val title: String,
        val year: Int? = null,
        val is4k: Boolean = false,
        val seasons: List<Int> = emptyList(),
        val requestStatus: String,
        val requesterName: String,
        override val userId: String? = null,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.MEDIA_REQUEST_AVAILABLE
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = requestId

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                putMediaRequestFields(
                    requestId = requestId,
                    externalRequestId = externalRequestId,
                    sourceType = sourceType,
                    sourceDisplayName = sourceDisplayName,
                    mediaType = mediaType,
                    title = title,
                    year = year,
                    is4k = is4k,
                    seasons = seasons,
                    requestStatus = requestStatus,
                    requesterName = requesterName,
                )
            }
    }

    data class MediaIssueReported(
        val issueId: String,
        val externalIssueId: String,
        val sourceType: String,
        val sourceDisplayName: String,
        override val serverId: String? = null,
        val mediaType: String,
        val title: String,
        val episodeTitle: String? = null,
        val year: Int? = null,
        val seasonNumber: Int? = null,
        val episodeNumber: Int? = null,
        val category: String,
        val status: String,
        val reportCount: Int = 1,
        val reporterName: String,
        val summaryText: String? = null,
        override val userId: String? = null,
        override val timestampMs: Long,
    ) : WebhookEvent {
        override val eventType: WebhookEventType = WebhookEventType.MEDIA_ISSUE_REPORTED
        override val session: WebhookSessionPayload? = null
        override val cooldownScope: String = issueId

        override fun detailsFor(target: WebhookTargetRecord): JsonObject =
            buildJsonObject {
                put("issueId", issueId)
                put("externalIssueId", externalIssueId)
                put("sourceType", sourceType)
                put("sourceDisplayName", sourceDisplayName)
                put("mediaType", mediaType)
                put("title", title)
                episodeTitle?.trim()?.takeIf(String::isNotEmpty)?.let { put("episodeTitle", it) }
                year?.let { put("year", it) }
                seasonNumber?.let { put("seasonNumber", it) }
                episodeNumber?.let { put("episodeNumber", it) }
                put("category", category)
                put("status", status)
                put("reportCount", reportCount)
                put("reporterName", reporterName)
                summaryText?.trim()?.takeIf(String::isNotEmpty)?.let { put("summaryText", it) }
            }
    }

    companion object {
        const val DEFAULT_SERVER_COOLDOWN_SCOPE = "media_server"
    }
}

@Suppress("LongParameterList")
private fun JsonObjectBuilder.putMediaRequestFields(
    requestId: String,
    externalRequestId: String,
    sourceType: String,
    sourceDisplayName: String,
    mediaType: String,
    title: String,
    year: Int?,
    is4k: Boolean,
    seasons: List<Int>,
    requestStatus: String,
    requesterName: String,
) {
    put("requestId", requestId)
    put("externalRequestId", externalRequestId)
    put("sourceType", sourceType)
    put("sourceDisplayName", sourceDisplayName)
    put("mediaType", mediaType)
    put("title", title)
    year?.let { put("year", it) }
    put("is4k", is4k)
    if (seasons.isNotEmpty()) {
        put("seasons", JsonArray(seasons.map { JsonPrimitive(it) }))
    }
    put("requestStatus", requestStatus)
    put("requesterName", requesterName)
}
