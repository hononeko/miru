package app.hononeko.miru.service

import app.hononeko.miru.webhook.inbound.InboundWebhookClassification
import app.hononeko.miru.webhook.inbound.InboundWebhookClassifier
import app.hononeko.miru.webhook.inbound.InboundWebhookHeaders

/**
 * Built-in provider-agnostic classifier that nudges every topic allowed on the endpoint.
 *
 * Recognizes an explicit `X-Miru-Test: true` header as a [InboundWebhookClassification.TestPing]
 * (`200 OK`, immediate receipt update, zero triggers) and treats all other authenticated deliveries
 * (including empty or non-JSON bodies) as [InboundWebhookClassification.FallbackAll].
 */
class GenericInboundWebhookClassifier : InboundWebhookClassifier {
    override val classifierKey: String = CLASSIFIER_KEY

    override fun classify(
        headers: InboundWebhookHeaders,
        rawBody: ByteArray,
    ): InboundWebhookClassification {
        val isTestPing = headers.first(TEST_HEADER_NAME)?.trim().equals("true", ignoreCase = true)
        return if (isTestPing) {
            InboundWebhookClassification.TestPing(eventLabel = TEST_EVENT_LABEL)
        } else {
            InboundWebhookClassification.FallbackAll(eventLabel = DEFAULT_EVENT_LABEL)
        }
    }

    companion object {
        const val CLASSIFIER_KEY: String = "generic"
        const val TEST_HEADER_NAME: String = "x-miru-test"
        const val TEST_EVENT_LABEL: String = "test"
        const val DEFAULT_EVENT_LABEL: String = "webhook"
    }
}
