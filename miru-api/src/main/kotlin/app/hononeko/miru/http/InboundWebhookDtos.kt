package app.hononeko.miru.http

import app.hononeko.miru.persistence.model.InboundWebhookReceiptPage
import app.hononeko.miru.persistence.model.InboundWebhookReceiptRecord
import app.hononeko.miru.persistence.model.InboundWebhookReceiptStatus
import app.hononeko.miru.service.CreateInboundWebhookCommand
import app.hononeko.miru.service.CreatedInboundWebhookResult
import app.hononeko.miru.service.GenericInboundWebhookClassifier
import app.hononeko.miru.service.InboundWebhookEndpointItem
import app.hononeko.miru.service.InboundWebhookListResult
import app.hononeko.miru.service.InboundWebhookProcessResult
import app.hononeko.miru.service.RotatedInboundWebhookSecretResult
import app.hononeko.miru.service.UpdateInboundWebhookCommand
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookHmacScheme
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import kotlinx.serialization.Serializable

@Serializable
data class InboundWebhookEndpointDto(
    val id: String,
    val name: String,
    val classifierKey: String,
    val sourceType: String? = null,
    val sourceInstanceId: String? = null,
    val allowedTopics: List<InboundWebhookTopic>,
    val authMode: InboundWebhookAuthMode,
    val hmacScheme: InboundWebhookHmacScheme = InboundWebhookHmacScheme.MIRU_V1,
    val authHeaderName: String? = null,
    val secretPrefix: String,
    val hasSecret: Boolean,
    val externalWebhookId: String? = null,
    val receiverBaseUrl: String? = null,
    val enabled: Boolean,
    val receiverPath: String,
    val lastReceivedAtMs: Long? = null,
    val lastEventLabel: String? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

@Serializable
data class InboundWebhookListResponse(
    val endpoints: List<InboundWebhookEndpointDto>,
    val encryptionKeyConfigured: Boolean,
    val availableClassifiers: List<String>,
)

@Serializable
data class CreateInboundWebhookEndpointRequest(
    val name: String,
    val classifierKey: String = GenericInboundWebhookClassifier.CLASSIFIER_KEY,
    val sourceType: String? = null,
    val sourceInstanceId: String? = null,
    val allowedTopics: List<InboundWebhookTopic>,
    val authMode: InboundWebhookAuthMode,
    val hmacScheme: InboundWebhookHmacScheme = InboundWebhookHmacScheme.MIRU_V1,
    val authHeaderName: String? = null,
    val signingSecret: String? = null,
    val enabled: Boolean = true,
) {
    override fun toString(): String =
        "CreateInboundWebhookEndpointRequest(name=$name, classifierKey=$classifierKey, sourceType=$sourceType, " +
            "sourceInstanceId=$sourceInstanceId, allowedTopics=$allowedTopics, authMode=$authMode, " +
            "hmacScheme=$hmacScheme, authHeaderName=$authHeaderName, hasSigningSecret=${signingSecret != null}, enabled=$enabled)"
}

@Serializable
data class UpdateInboundWebhookEndpointRequest(
    val name: String? = null,
    val classifierKey: String? = null,
    val allowedTopics: List<InboundWebhookTopic>? = null,
    val authHeaderName: String? = null,
    val enabled: Boolean? = null,
)

@Serializable
data class CreateInboundWebhookEndpointResponse(
    val endpoint: InboundWebhookEndpointDto,
    val secret: String,
) {
    override fun toString(): String = "CreateInboundWebhookEndpointResponse(endpoint=$endpoint, secret=***)"
}

@Serializable
data class RotateInboundWebhookSecretResponse(
    val endpoint: InboundWebhookEndpointDto,
    val secret: String,
) {
    override fun toString(): String = "RotateInboundWebhookSecretResponse(endpoint=$endpoint, secret=***)"
}

@Serializable
data class InboundWebhookReceiptResponse(
    val status: String,
    val endpointId: String,
    val topics: List<InboundWebhookTopic>,
    val relayed: Boolean,
)

@Serializable
data class InboundWebhookReceiptDto(
    val id: String,
    val endpointId: String,
    val endpointName: String,
    val status: InboundWebhookReceiptStatus,
    val httpStatus: Int,
    val outcomeCode: String,
    val eventLabel: String? = null,
    val triggeredTopics: List<InboundWebhookTopic>,
    val errorMessage: String? = null,
    val receivedAtMs: Long,
)

@Serializable
data class InboundWebhookReceiptListResponse(
    val items: List<InboundWebhookReceiptDto>,
    val totalCount: Long,
    val limit: Int,
    val offset: Int,
)

fun InboundWebhookEndpointItem.toDto(): InboundWebhookEndpointDto =
    InboundWebhookEndpointDto(
        id = id,
        name = name,
        classifierKey = classifierKey,
        sourceType = sourceType,
        sourceInstanceId = sourceInstanceId,
        allowedTopics = allowedTopics,
        authMode = authMode,
        hmacScheme = hmacScheme,
        authHeaderName = authHeaderName,
        secretPrefix = secretPrefix,
        hasSecret = hasSecret,
        externalWebhookId = externalWebhookId,
        receiverBaseUrl = receiverBaseUrl,
        enabled = enabled,
        receiverPath = receiverPath,
        lastReceivedAtMs = lastReceivedAtMs,
        lastEventLabel = lastEventLabel,
        createdAtMs = createdAtMs,
        updatedAtMs = updatedAtMs,
    )

fun InboundWebhookListResult.toResponse(): InboundWebhookListResponse =
    InboundWebhookListResponse(
        endpoints = endpoints.map { it.toDto() },
        encryptionKeyConfigured = encryptionKeyConfigured,
        availableClassifiers = availableClassifiers,
    )

fun CreateInboundWebhookEndpointRequest.toCommand(): CreateInboundWebhookCommand =
    CreateInboundWebhookCommand(
        name = name,
        classifierKey = classifierKey,
        sourceType = sourceType,
        sourceInstanceId = sourceInstanceId,
        allowedTopics = allowedTopics,
        authMode = authMode,
        hmacScheme = hmacScheme,
        authHeaderName = authHeaderName,
        signingSecret = signingSecret,
        enabled = enabled,
    )

fun UpdateInboundWebhookEndpointRequest.toCommand(): UpdateInboundWebhookCommand =
    UpdateInboundWebhookCommand(
        name = name,
        classifierKey = classifierKey,
        allowedTopics = allowedTopics,
        authHeaderName = authHeaderName,
        enabled = enabled,
    )

fun CreatedInboundWebhookResult.toResponse(): CreateInboundWebhookEndpointResponse =
    CreateInboundWebhookEndpointResponse(
        endpoint = endpoint.toDto(),
        secret = secret,
    )

fun RotatedInboundWebhookSecretResult.toResponse(): RotateInboundWebhookSecretResponse =
    RotateInboundWebhookSecretResponse(
        endpoint = endpoint.toDto(),
        secret = secret,
    )

fun InboundWebhookProcessResult.toResponse(): InboundWebhookReceiptResponse =
    InboundWebhookReceiptResponse(
        status = outcome.wireValue,
        endpointId = endpointId,
        topics = topics,
        relayed = relayed,
    )

fun InboundWebhookReceiptRecord.toDto(): InboundWebhookReceiptDto =
    InboundWebhookReceiptDto(
        id = id,
        endpointId = endpointId,
        endpointName = endpointName,
        status = status,
        httpStatus = httpStatus,
        outcomeCode = outcomeCode,
        eventLabel = eventLabel,
        triggeredTopics = triggeredTopics,
        errorMessage = errorMessage,
        receivedAtMs = receivedAtMs,
    )

fun InboundWebhookReceiptPage.toResponse(): InboundWebhookReceiptListResponse =
    InboundWebhookReceiptListResponse(
        items = items.map { it.toDto() },
        totalCount = totalCount,
        limit = limit,
        offset = offset,
    )
