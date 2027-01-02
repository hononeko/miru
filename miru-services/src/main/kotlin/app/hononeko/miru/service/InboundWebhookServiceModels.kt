package app.hononeko.miru.service

import app.hononeko.miru.persistence.model.InboundWebhookEndpointRecord
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookHeaders
import app.hononeko.miru.webhook.inbound.InboundWebhookHmacScheme
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic

/** Non-secret admin view of a persisted inbound webhook endpoint. */
data class InboundWebhookEndpointItem(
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
    val hasSecret: Boolean = true,
    val externalWebhookId: String? = null,
    val receiverBaseUrl: String? = null,
    val enabled: Boolean,
    val receiverPath: String,
    val lastReceivedAtMs: Long? = null,
    val lastEventLabel: String? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

data class InboundWebhookListResult(
    val endpoints: List<InboundWebhookEndpointItem>,
    val encryptionKeyConfigured: Boolean,
    val availableClassifiers: List<String>,
)

data class CreateInboundWebhookCommand(
    val name: String,
    val classifierKey: String = GenericInboundWebhookClassifier.CLASSIFIER_KEY,
    val sourceType: String? = null,
    val sourceInstanceId: String? = null,
    val allowedTopics: List<InboundWebhookTopic>,
    val authMode: InboundWebhookAuthMode,
    val hmacScheme: InboundWebhookHmacScheme = InboundWebhookHmacScheme.MIRU_V1,
    val authHeaderName: String? = null,
    val signingSecret: String? = null,
    val externalWebhookId: String? = null,
    val receiverBaseUrl: String? = null,
    val enabled: Boolean = true,
) {
    override fun toString(): String =
        "CreateInboundWebhookCommand(name=$name, classifierKey=$classifierKey, sourceType=$sourceType, " +
            "sourceInstanceId=$sourceInstanceId, allowedTopics=$allowedTopics, authMode=$authMode, " +
            "hmacScheme=$hmacScheme, authHeaderName=$authHeaderName, hasSigningSecret=${signingSecret != null}, " +
            "externalWebhookId=$externalWebhookId, receiverBaseUrl=$receiverBaseUrl, enabled=$enabled)"
}

data class UpdateInboundWebhookCommand(
    val name: String? = null,
    val classifierKey: String? = null,
    val allowedTopics: List<InboundWebhookTopic>? = null,
    val authHeaderName: String? = null,
    val enabled: Boolean? = null,
)

/** One-time secret reveal returned strictly on create; [toString] redacts [secret]. */
data class CreatedInboundWebhookResult(
    val endpoint: InboundWebhookEndpointItem,
    val secret: String,
) {
    override fun toString(): String = "CreatedInboundWebhookResult(endpoint=$endpoint, secret=***)"
}

/** One-time secret reveal returned strictly on secret rotation; [toString] redacts [secret]. */
data class RotatedInboundWebhookSecretResult(
    val endpoint: InboundWebhookEndpointItem,
    val secret: String,
) {
    override fun toString(): String = "RotatedInboundWebhookSecretResult(endpoint=$endpoint, secret=***)"
}

/** In-place managed endpoint update + fresh secret bundled with its pre-change rollback snapshot. */
data class ReconfiguredEndpointWithRollback(
    val rotated: RotatedInboundWebhookSecretResult,
    internal val previousRecord: InboundWebhookEndpointRecord,
) {
    override fun toString(): String = "ReconfiguredEndpointWithRollback(endpoint=${rotated.endpoint})"
}

/** Verified inbound webhook payload passed from the route verifier plugin to the leaf handler. */
class VerifiedInboundWebhook(
    val endpoint: InboundWebhookEndpointRecord,
    val sanitizedHeaders: InboundWebhookHeaders,
    val rawBody: ByteArray,
    val receivedAtMs: Long,
    val classifierTag: String,
) {
    override fun toString(): String =
        "VerifiedInboundWebhook(endpointId=${endpoint.id}, classifierTag=$classifierTag, " +
            "rawBodyBytes=${rawBody.size}, receivedAtMs=$receivedAtMs)"
}

enum class InboundWebhookReceiptOutcome(
    val wireValue: String,
) {
    TEST_PING("test_ping"),
    ACCEPTED("accepted"),
    IGNORED("ignored"),
}

data class InboundWebhookProcessResult(
    val outcome: InboundWebhookReceiptOutcome,
    val endpointId: String,
    val topics: List<InboundWebhookTopic>,
    val relayed: Boolean,
)
