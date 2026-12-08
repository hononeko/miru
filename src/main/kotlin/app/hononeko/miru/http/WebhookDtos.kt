package app.hononeko.miru.http

import app.hononeko.miru.persistence.model.WebhookDeliveryStatus
import app.hononeko.miru.persistence.model.WebhookServerScope
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.service.CreateWebhookTargetCommand
import app.hononeko.miru.service.TestWebhookDraftCommand
import app.hononeko.miru.service.UpdateWebhookTargetCommand
import app.hononeko.miru.service.WebhookDeliveriesListResult
import app.hononeko.miru.service.WebhookDeliveryItem
import app.hononeko.miru.service.WebhookTargetItem
import app.hononeko.miru.service.WebhookTargetsListResult
import app.hononeko.miru.webhook.WebhookUrlSafety
import kotlinx.serialization.Serializable

@Suppress("LongParameterList")
@Serializable
data class WebhookTargetDto(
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

@Serializable
data class WebhookTargetsResponse(
    val targets: List<WebhookTargetDto>,
    val encryptionKeyConfigured: Boolean,
)

@Suppress("LongParameterList")
@Serializable
data class CreateWebhookTargetRequest(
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
        "CreateWebhookTargetRequest(name=$name, url=${WebhookUrlSafety.redactUrl(url)}, enabled=$enabled, " +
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
@Serializable
data class UpdateWebhookTargetRequest(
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
        "UpdateWebhookTargetRequest(name=$name, url=${url?.let { WebhookUrlSafety.redactUrl(it) }}, enabled=$enabled, " +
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
@Serializable
data class TestWebhookDraftRequest(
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
        "TestWebhookDraftRequest(targetId=$targetId, name=$name, url=${url?.let { WebhookUrlSafety.redactUrl(it) }}, " +
            "signingSecret=${if (signingSecret != null) "***" else "null"}, clearSigningSecret=$clearSigningSecret, " +
            "authHeaderName=$authHeaderName, authHeaderValue=${if (authHeaderValue != null) "***" else "null"}, " +
            "clearAuthHeader=$clearAuthHeader, serverScope=$serverScope, serverIds=$serverIds)"
}

@Serializable
data class WebhookDeliveryDto(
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

@Serializable
data class WebhookDeliveriesResponse(
    val items: List<WebhookDeliveryDto>,
    val totalCount: Long,
    val limit: Int,
    val offset: Int,
)

internal fun WebhookTargetItem.toDto(): WebhookTargetDto =
    WebhookTargetDto(
        id = id,
        name = name,
        url = url,
        enabled = enabled,
        subscribedEvents = subscribedEvents,
        hasSigningSecret = hasSigningSecret,
        authHeaderName = authHeaderName,
        hasAuthHeader = hasAuthHeader,
        cooldownSeconds = cooldownSeconds,
        concurrentStreamThreshold = concurrentStreamThreshold,
        bufferingSpikeThreshold = bufferingSpikeThreshold,
        bufferingWindowSeconds = bufferingWindowSeconds,
        transcode4kOnly = transcode4kOnly,
        transcodeSwOnly = transcodeSwOnly,
        bandwidthThresholdMbps = bandwidthThresholdMbps,
        bandwidthWanOnly = bandwidthWanOnly,
        staleMediaUnwatchedDays = staleMediaUnwatchedDays,
        serverScope = serverScope,
        serverIds = serverIds,
        createdAtMs = createdAtMs,
        updatedAtMs = updatedAtMs,
    )

internal fun WebhookTargetsListResult.toResponse(): WebhookTargetsResponse =
    WebhookTargetsResponse(
        targets = targets.map { it.toDto() },
        encryptionKeyConfigured = encryptionKeyConfigured,
    )

internal fun CreateWebhookTargetRequest.toCommand(): CreateWebhookTargetCommand =
    CreateWebhookTargetCommand(
        name = name,
        url = url,
        enabled = enabled,
        subscribedEvents = subscribedEvents,
        signingSecret = signingSecret,
        authHeaderName = authHeaderName,
        authHeaderValue = authHeaderValue,
        cooldownSeconds = cooldownSeconds,
        concurrentStreamThreshold = concurrentStreamThreshold,
        bufferingSpikeThreshold = bufferingSpikeThreshold,
        bufferingWindowSeconds = bufferingWindowSeconds,
        transcode4kOnly = transcode4kOnly,
        transcodeSwOnly = transcodeSwOnly,
        bandwidthThresholdMbps = bandwidthThresholdMbps,
        bandwidthWanOnly = bandwidthWanOnly,
        staleMediaUnwatchedDays = staleMediaUnwatchedDays,
        serverScope = serverScope,
        serverIds = serverIds,
    )

internal fun UpdateWebhookTargetRequest.toCommand(): UpdateWebhookTargetCommand =
    UpdateWebhookTargetCommand(
        name = name,
        url = url,
        enabled = enabled,
        subscribedEvents = subscribedEvents,
        signingSecret = signingSecret,
        clearSigningSecret = clearSigningSecret,
        authHeaderName = authHeaderName,
        authHeaderValue = authHeaderValue,
        clearAuthHeader = clearAuthHeader,
        cooldownSeconds = cooldownSeconds,
        concurrentStreamThreshold = concurrentStreamThreshold,
        bufferingSpikeThreshold = bufferingSpikeThreshold,
        bufferingWindowSeconds = bufferingWindowSeconds,
        transcode4kOnly = transcode4kOnly,
        transcodeSwOnly = transcodeSwOnly,
        bandwidthThresholdMbps = bandwidthThresholdMbps,
        bandwidthWanOnly = bandwidthWanOnly,
        staleMediaUnwatchedDays = staleMediaUnwatchedDays,
        serverScope = serverScope,
        serverIds = serverIds,
    )

internal fun TestWebhookDraftRequest.toCommand(): TestWebhookDraftCommand =
    TestWebhookDraftCommand(
        targetId = targetId,
        name = name,
        url = url,
        signingSecret = signingSecret,
        clearSigningSecret = clearSigningSecret,
        authHeaderName = authHeaderName,
        authHeaderValue = authHeaderValue,
        clearAuthHeader = clearAuthHeader,
        serverScope = serverScope,
        serverIds = serverIds,
    )

internal fun WebhookDeliveryItem.toDto(): WebhookDeliveryDto =
    WebhookDeliveryDto(
        id = id,
        targetId = targetId,
        targetName = targetName,
        eventId = eventId,
        eventType = eventType,
        status = status,
        attemptCount = attemptCount,
        httpStatus = httpStatus,
        durationMs = durationMs,
        errorMessage = errorMessage,
        createdAtMs = createdAtMs,
        completedAtMs = completedAtMs,
    )

internal fun WebhookDeliveriesListResult.toResponse(): WebhookDeliveriesResponse =
    WebhookDeliveriesResponse(
        items = items.map { it.toDto() },
        totalCount = totalCount,
        limit = limit,
        offset = offset,
    )
