package app.hononeko.miru.persistence.model

import app.hononeko.miru.domain.UrlRedactor
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class WebhookEventType(
    val eventKey: String,
) {
    @SerialName("transcode.started")
    TRANSCODE_STARTED("transcode.started"),

    @SerialName("stream.decision_changed")
    STREAM_DECISION_CHANGED("stream.decision_changed"),

    @SerialName("stream.concurrent_limit")
    STREAM_CONCURRENT_LIMIT("stream.concurrent_limit"),

    @SerialName("stream.buffering_spike")
    STREAM_BUFFERING_SPIKE("stream.buffering_spike"),

    @SerialName("bandwidth.threshold")
    BANDWIDTH_THRESHOLD("bandwidth.threshold"),

    @SerialName("stream.terminated")
    STREAM_TERMINATED("stream.terminated"),

    @SerialName("stream.terminate_failed")
    STREAM_TERMINATE_FAILED("stream.terminate_failed"),

    @SerialName("guardrail.warned")
    GUARDRAIL_WARNED("guardrail.warned"),

    @SerialName("server.unreachable")
    SERVER_UNREACHABLE("server.unreachable"),

    @SerialName("server.recovered")
    SERVER_RECOVERED("server.recovered"),

    @SerialName("server.realtime_degraded")
    SERVER_REALTIME_DEGRADED("server.realtime_degraded"),

    @SerialName("server.realtime_restored")
    SERVER_REALTIME_RESTORED("server.realtime_restored"),

    @SerialName("playback.started")
    PLAYBACK_STARTED("playback.started"),

    @SerialName("playback.stopped")
    PLAYBACK_STOPPED("playback.stopped"),

    @SerialName("playback.paused")
    PLAYBACK_PAUSED("playback.paused"),

    @SerialName("playback.resumed")
    PLAYBACK_RESUMED("playback.resumed"),

    @SerialName("playback.watched")
    PLAYBACK_WATCHED("playback.watched"),

    @SerialName("library.item_added")
    LIBRARY_ITEM_ADDED("library.item_added"),

    @SerialName("library.sync_completed")
    LIBRARY_SYNC_COMPLETED("library.sync_completed"),

    @SerialName("library.sync_failed")
    LIBRARY_SYNC_FAILED("library.sync_failed"),

    @SerialName("library.stale_media_detected")
    LIBRARY_STALE_MEDIA_DETECTED("library.stale_media_detected"),

    @SerialName("user.new_device")
    USER_NEW_DEVICE("user.new_device"),

    @SerialName("user.added")
    USER_ADDED("user.added"),

    @SerialName("user.access_revoked")
    USER_ACCESS_REVOKED("user.access_revoked"),

    @SerialName("auth.unlinked_user_login")
    AUTH_UNLINKED_USER_LOGIN("auth.unlinked_user_login"),

    @SerialName("auth.rate_limited")
    AUTH_RATE_LIMITED("auth.rate_limited"),

    @SerialName("import.completed")
    IMPORT_COMPLETED("import.completed"),

    @SerialName("import.failed")
    IMPORT_FAILED("import.failed"),

    @SerialName("backup.completed")
    BACKUP_COMPLETED("backup.completed"),

    @SerialName("backup.failed")
    BACKUP_FAILED("backup.failed"),

    @SerialName("media_request.created")
    MEDIA_REQUEST_CREATED("media_request.created"),

    @SerialName("media_request.failed")
    MEDIA_REQUEST_FAILED("media_request.failed"),

    @SerialName("media_request.available")
    MEDIA_REQUEST_AVAILABLE("media_request.available"),

    @SerialName("media.issue_reported")
    MEDIA_ISSUE_REPORTED("media.issue_reported"),
    ;

    companion object {
        const val TEST_EVENT_KEY = "webhook.test"

        private val byKey: Map<String, WebhookEventType> = entries.associateBy { it.eventKey }

        fun fromKey(raw: String): WebhookEventType? = byKey[raw.trim().lowercase()]

        val allKeys: List<String> = entries.map { it.eventKey }
    }
}

@Serializable
enum class WebhookDeliveryStatus {
    DELIVERED,
    RETRYING,
    FAILED,
}

@Serializable
enum class WebhookServerScope {
    ALL,
    SELECTED,
}

@Suppress("LongParameterList")
data class WebhookTargetRecord(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean = true,
    val subscribedEvents: List<WebhookEventType>,
    val encryptedSigningSecret: String? = null,
    val authHeaderName: String? = null,
    val encryptedAuthHeaderValue: String? = null,
    val cooldownSeconds: Int = DEFAULT_COOLDOWN_SECONDS,
    val concurrentStreamThreshold: Int = DEFAULT_CONCURRENT_STREAM_THRESHOLD,
    val bufferingSpikeThreshold: Int = DEFAULT_BUFFERING_SPIKE_THRESHOLD,
    val bufferingWindowSeconds: Int = DEFAULT_BUFFERING_WINDOW_SECONDS,
    val transcode4kOnly: Boolean = false,
    val transcodeSwOnly: Boolean = false,
    val bandwidthThresholdMbps: Int = DEFAULT_BANDWIDTH_THRESHOLD_MBPS,
    val bandwidthWanOnly: Boolean = true,
    val staleMediaUnwatchedDays: Int = DEFAULT_STALE_MEDIA_UNWATCHED_DAYS,
    val serverScope: WebhookServerScope = WebhookServerScope.ALL,
    val serverIds: List<String> = emptyList(),
    val createdAtMs: Long,
    val updatedAtMs: Long,
) {
    fun matchesServer(eventServerId: String?): Boolean =
        when (serverScope) {
            WebhookServerScope.ALL -> true
            WebhookServerScope.SELECTED -> eventServerId != null && eventServerId in serverIds
        }

    override fun toString(): String =
        "WebhookTargetRecord(id=$id, name=$name, url=${UrlRedactor.redactUrl(url)}, enabled=$enabled, " +
            "subscribedEvents=${subscribedEvents.map { it.eventKey }}, " +
            "hasSigningSecret=${encryptedSigningSecret != null}, authHeaderName=$authHeaderName, " +
            "hasAuthHeader=${encryptedAuthHeaderValue != null}, cooldownSeconds=$cooldownSeconds, " +
            "concurrentStreamThreshold=$concurrentStreamThreshold, bufferingSpikeThreshold=$bufferingSpikeThreshold, " +
            "bufferingWindowSeconds=$bufferingWindowSeconds, transcode4kOnly=$transcode4kOnly, " +
            "transcodeSwOnly=$transcodeSwOnly, bandwidthThresholdMbps=$bandwidthThresholdMbps, " +
            "bandwidthWanOnly=$bandwidthWanOnly, staleMediaUnwatchedDays=$staleMediaUnwatchedDays, " +
            "serverScope=$serverScope, serverIds=$serverIds, " +
            "createdAtMs=$createdAtMs, updatedAtMs=$updatedAtMs)"

    companion object {
        const val DEFAULT_COOLDOWN_SECONDS = 60
        const val MIN_COOLDOWN_SECONDS = 0
        const val MAX_COOLDOWN_SECONDS = 86_400

        const val DEFAULT_CONCURRENT_STREAM_THRESHOLD = 3
        const val MIN_CONCURRENT_STREAM_THRESHOLD = 2
        const val MAX_CONCURRENT_STREAM_THRESHOLD = 50

        const val DEFAULT_BUFFERING_SPIKE_THRESHOLD = 3
        const val MIN_BUFFERING_SPIKE_THRESHOLD = 2
        const val MAX_BUFFERING_SPIKE_THRESHOLD = 20

        const val DEFAULT_BUFFERING_WINDOW_SECONDS = 120
        const val MIN_BUFFERING_WINDOW_SECONDS = 10
        const val MAX_BUFFERING_WINDOW_SECONDS = 3_600

        const val DEFAULT_BANDWIDTH_THRESHOLD_MBPS = 50
        const val MIN_BANDWIDTH_THRESHOLD_MBPS = 1
        const val MAX_BANDWIDTH_THRESHOLD_MBPS = 10_000

        const val DEFAULT_STALE_MEDIA_UNWATCHED_DAYS = 180
        const val MIN_STALE_MEDIA_UNWATCHED_DAYS = 1
        const val MAX_STALE_MEDIA_UNWATCHED_DAYS = 3_650
    }
}

data class WebhookDeliveryRecord(
    val id: String,
    val targetId: String,
    val targetName: String,
    val eventId: String,
    val eventType: String,
    val status: WebhookDeliveryStatus,
    val attemptCount: Int,
    val httpStatus: Int? = null,
    val durationMs: Int? = null,
    val errorMessage: String? = null,
    val createdAtMs: Long,
    val completedAtMs: Long? = null,
)

data class WebhookDeliveryFilter(
    val targetId: String? = null,
    val eventType: String? = null,
    val status: WebhookDeliveryStatus? = null,
    val limit: Int = DEFAULT_LIMIT,
    val offset: Int = 0,
) {
    companion object {
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 100
    }
}

data class WebhookDeliveryPage(
    val items: List<WebhookDeliveryRecord>,
    val totalCount: Long,
    val limit: Int,
    val offset: Int,
)
