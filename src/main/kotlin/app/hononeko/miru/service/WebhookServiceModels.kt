package app.hononeko.miru.service

import app.hononeko.miru.persistence.model.WebhookDeliveryStatus
import app.hononeko.miru.persistence.model.WebhookServerScope
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.webhook.WebhookUrlSafety

@Suppress("LongParameterList")
data class WebhookTargetItem(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean,
    val subscribedEvents: List<String>,
    val hasSigningSecret: Boolean,
    val authHeaderName: String? = null,
    val hasAuthHeader: Boolean,
    val cooldownSeconds: Int,
    val concurrentStreamThreshold: Int,
    val bufferingSpikeThreshold: Int,
    val bufferingWindowSeconds: Int,
    val transcode4kOnly: Boolean,
    val transcodeSwOnly: Boolean = false,
    val bandwidthThresholdMbps: Int = WebhookTargetRecord.DEFAULT_BANDWIDTH_THRESHOLD_MBPS,
    val bandwidthWanOnly: Boolean = true,
    val staleMediaUnwatchedDays: Int = WebhookTargetRecord.DEFAULT_STALE_MEDIA_UNWATCHED_DAYS,
    val serverScope: WebhookServerScope = WebhookServerScope.ALL,
    val serverIds: List<String> = emptyList(),
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

data class WebhookTargetsListResult(
    val targets: List<WebhookTargetItem>,
    val encryptionKeyConfigured: Boolean,
)

@Suppress("LongParameterList")
data class CreateWebhookTargetCommand(
    val name: String,
    val url: String,
    val enabled: Boolean = true,
    val subscribedEvents: List<String>,
    val signingSecret: String? = null,
    val authHeaderName: String? = null,
    val authHeaderValue: String? = null,
    val cooldownSeconds: Int = WebhookTargetRecord.DEFAULT_COOLDOWN_SECONDS,
    val concurrentStreamThreshold: Int = WebhookTargetRecord.DEFAULT_CONCURRENT_STREAM_THRESHOLD,
    val bufferingSpikeThreshold: Int = WebhookTargetRecord.DEFAULT_BUFFERING_SPIKE_THRESHOLD,
    val bufferingWindowSeconds: Int = WebhookTargetRecord.DEFAULT_BUFFERING_WINDOW_SECONDS,
    val transcode4kOnly: Boolean = false,
    val transcodeSwOnly: Boolean = false,
    val bandwidthThresholdMbps: Int = WebhookTargetRecord.DEFAULT_BANDWIDTH_THRESHOLD_MBPS,
    val bandwidthWanOnly: Boolean = true,
    val staleMediaUnwatchedDays: Int = WebhookTargetRecord.DEFAULT_STALE_MEDIA_UNWATCHED_DAYS,
    val serverScope: WebhookServerScope = WebhookServerScope.ALL,
    val serverIds: List<String> = emptyList(),
) {
    override fun toString(): String =
        "CreateWebhookTargetCommand(name=$name, url=${WebhookUrlSafety.redactUrl(url)}, enabled=$enabled, " +
            "subscribedEvents=$subscribedEvents, signingSecret=${if (signingSecret != null) "***" else "null"}, " +
            "authHeaderName=$authHeaderName, authHeaderValue=${if (authHeaderValue != null) "***" else "null"}, " +
            "cooldownSeconds=$cooldownSeconds, concurrentStreamThreshold=$concurrentStreamThreshold, " +
            "bufferingSpikeThreshold=$bufferingSpikeThreshold, bufferingWindowSeconds=$bufferingWindowSeconds, " +
            "transcode4kOnly=$transcode4kOnly, transcodeSwOnly=$transcodeSwOnly, " +
            "bandwidthThresholdMbps=$bandwidthThresholdMbps, bandwidthWanOnly=$bandwidthWanOnly, " +
            "staleMediaUnwatchedDays=$staleMediaUnwatchedDays, " +
            "serverScope=$serverScope, serverIds=$serverIds)"
}

@Suppress("LongParameterList")
data class UpdateWebhookTargetCommand(
    val name: String? = null,
    val url: String? = null,
    val enabled: Boolean? = null,
    val subscribedEvents: List<String>? = null,
    val signingSecret: String? = null,
    val clearSigningSecret: Boolean = false,
    val authHeaderName: String? = null,
    val authHeaderValue: String? = null,
    val clearAuthHeader: Boolean = false,
    val cooldownSeconds: Int? = null,
    val concurrentStreamThreshold: Int? = null,
    val bufferingSpikeThreshold: Int? = null,
    val bufferingWindowSeconds: Int? = null,
    val transcode4kOnly: Boolean? = null,
    val transcodeSwOnly: Boolean? = null,
    val bandwidthThresholdMbps: Int? = null,
    val bandwidthWanOnly: Boolean? = null,
    val staleMediaUnwatchedDays: Int? = null,
    val serverScope: WebhookServerScope? = null,
    val serverIds: List<String>? = null,
) {
    override fun toString(): String =
        "UpdateWebhookTargetCommand(name=$name, url=${url?.let { WebhookUrlSafety.redactUrl(it) }}, enabled=$enabled, " +
            "subscribedEvents=$subscribedEvents, signingSecret=${if (signingSecret != null) "***" else "null"}, " +
            "clearSigningSecret=$clearSigningSecret, authHeaderName=$authHeaderName, " +
            "authHeaderValue=${if (authHeaderValue != null) "***" else "null"}, clearAuthHeader=$clearAuthHeader, " +
            "cooldownSeconds=$cooldownSeconds, concurrentStreamThreshold=$concurrentStreamThreshold, " +
            "bufferingSpikeThreshold=$bufferingSpikeThreshold, bufferingWindowSeconds=$bufferingWindowSeconds, " +
            "transcode4kOnly=$transcode4kOnly, transcodeSwOnly=$transcodeSwOnly, " +
            "bandwidthThresholdMbps=$bandwidthThresholdMbps, bandwidthWanOnly=$bandwidthWanOnly, " +
            "staleMediaUnwatchedDays=$staleMediaUnwatchedDays, " +
            "serverScope=$serverScope, serverIds=$serverIds)"
}

@Suppress("LongParameterList")
data class TestWebhookDraftCommand(
    val targetId: String? = null,
    val name: String? = null,
    val url: String? = null,
    val signingSecret: String? = null,
    val clearSigningSecret: Boolean = false,
    val authHeaderName: String? = null,
    val authHeaderValue: String? = null,
    val clearAuthHeader: Boolean = false,
    val serverScope: WebhookServerScope = WebhookServerScope.ALL,
    val serverIds: List<String> = emptyList(),
) {
    override fun toString(): String =
        "TestWebhookDraftCommand(targetId=$targetId, name=$name, url=${url?.let { WebhookUrlSafety.redactUrl(it) }}, " +
            "signingSecret=${if (signingSecret != null) "***" else "null"}, clearSigningSecret=$clearSigningSecret, " +
            "authHeaderName=$authHeaderName, authHeaderValue=${if (authHeaderValue != null) "***" else "null"}, " +
            "clearAuthHeader=$clearAuthHeader, serverScope=$serverScope, serverIds=$serverIds)"
}

data class WebhookDeliveryItem(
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

data class WebhookDeliveriesListResult(
    val items: List<WebhookDeliveryItem>,
    val totalCount: Long,
    val limit: Int,
    val offset: Int,
)
