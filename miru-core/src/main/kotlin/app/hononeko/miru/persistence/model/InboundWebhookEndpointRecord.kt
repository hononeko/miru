package app.hononeko.miru.persistence.model

import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookHmacScheme
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import kotlinx.serialization.Serializable

/**
 * Persisted provider-agnostic inbound webhook receiver endpoint (`inbound_webhook_endpoints`).
 *
 * Credentials are strictly segregated by [authMode]:
 * - [InboundWebhookAuthMode.BEARER_TOKEN]: [secretHash] non-null, [encryptedSecret] & [authHeaderName] null.
 * - [InboundWebhookAuthMode.HEADER_TOKEN]: [secretHash] & [authHeaderName] non-null, [encryptedSecret] null.
 * - [InboundWebhookAuthMode.HMAC_SHA256]: [encryptedSecret] non-null, [secretHash] & [authHeaderName] null.
 */
@Suppress("LongParameterList")
data class InboundWebhookEndpointRecord(
    val id: String,
    val name: String,
    val classifierKey: String = DEFAULT_CLASSIFIER_KEY,
    val sourceType: String? = null,
    val sourceInstanceId: String? = null,
    val allowedTopics: Set<InboundWebhookTopic>,
    val authMode: InboundWebhookAuthMode,
    val hmacScheme: InboundWebhookHmacScheme = InboundWebhookHmacScheme.MIRU_V1,
    val authHeaderName: String? = null,
    val secretHash: String? = null,
    val encryptedSecret: String? = null,
    val secretPrefix: String,
    val externalWebhookId: String? = null,
    val receiverBaseUrl: String? = null,
    val enabled: Boolean = true,
    val lastReceivedAtMs: Long? = null,
    val lastEventLabel: String? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long,
) {
    override fun toString(): String =
        "InboundWebhookEndpointRecord(id=$id, name=$name, classifierKey=$classifierKey, " +
            "sourceType=$sourceType, sourceInstanceId=$sourceInstanceId, " +
            "allowedTopics=${allowedTopics.map { it.wireValue }.sorted()}, authMode=${authMode.wireValue}, " +
            "hmacScheme=${hmacScheme.wireValue}, authHeaderName=$authHeaderName, secretPrefix=$secretPrefix, " +
            "externalWebhookId=$externalWebhookId, receiverBaseUrl=$receiverBaseUrl, " +
            "hasSecretHash=${secretHash != null}, hasEncryptedSecret=${encryptedSecret != null}, " +
            "enabled=$enabled, lastReceivedAtMs=$lastReceivedAtMs, lastEventLabel=$lastEventLabel, " +
            "createdAtMs=$createdAtMs, updatedAtMs=$updatedAtMs)"

    companion object {
        const val DEFAULT_CLASSIFIER_KEY: String = "generic"
    }
}

@Serializable
enum class InboundWebhookReceiptStatus {
    ACCEPTED,
    TEST_PING,
    IGNORED,
    FAILED,
}

/**
 * Persisted inbound webhook delivery/rejection receipt (`inbound_webhook_receipts`).
 *
 * Stores only secret-free operator diagnostics ([httpStatus], [outcomeCode], [errorMessage],
 * [eventLabel], and [triggeredTopics]) — never raw headers, tokens, or request bodies.
 */
data class InboundWebhookReceiptRecord(
    val id: String,
    val endpointId: String,
    val endpointName: String,
    val status: InboundWebhookReceiptStatus,
    val httpStatus: Int,
    val outcomeCode: String,
    val eventLabel: String? = null,
    val triggeredTopics: List<InboundWebhookTopic> = emptyList(),
    val errorMessage: String? = null,
    val receivedAtMs: Long,
) {
    companion object {
        const val DEFAULT_MAX_RETAINED_ROWS: Int = 1_000
    }
}

data class InboundWebhookReceiptFilter(
    val endpointId: String? = null,
    val status: InboundWebhookReceiptStatus? = null,
    val limit: Int = DEFAULT_LIMIT,
    val offset: Int = 0,
) {
    companion object {
        const val DEFAULT_LIMIT: Int = 50
        const val MAX_LIMIT: Int = 100
    }
}

data class InboundWebhookReceiptPage(
    val items: List<InboundWebhookReceiptRecord>,
    val totalCount: Long,
    val limit: Int,
    val offset: Int,
)
