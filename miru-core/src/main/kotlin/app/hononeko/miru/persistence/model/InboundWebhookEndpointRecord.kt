package app.hononeko.miru.persistence.model

import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic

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
    val authHeaderName: String? = null,
    val secretHash: String? = null,
    val encryptedSecret: String? = null,
    val secretPrefix: String,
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
            "authHeaderName=$authHeaderName, secretPrefix=$secretPrefix, " +
            "hasSecretHash=${secretHash != null}, hasEncryptedSecret=${encryptedSecret != null}, " +
            "enabled=$enabled, lastReceivedAtMs=$lastReceivedAtMs, lastEventLabel=$lastEventLabel, " +
            "createdAtMs=$createdAtMs, updatedAtMs=$updatedAtMs)"

    companion object {
        const val DEFAULT_CLASSIFIER_KEY: String = "generic"
    }
}
