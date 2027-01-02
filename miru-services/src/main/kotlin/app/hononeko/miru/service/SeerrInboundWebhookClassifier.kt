package app.hononeko.miru.service

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.webhook.inbound.InboundWebhookClassification
import app.hononeko.miru.webhook.inbound.InboundWebhookClassifier
import app.hononeko.miru.webhook.inbound.InboundWebhookHeaders
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import arrow.core.Either
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.Locale

/**
 * Stateless payload classifier for Seerr / Overseerr / Jellyseerr outbound webhooks.
 *
 * Classification rules (always total and bounded-memory; effective topics are still intersected
 * centrally with `endpoint.allowedTopics` in [InboundWebhookService]):
 * - `X-Miru-Test: true`, `notification_type == "TEST_NOTIFICATION"`, or `event`/`subject` equal
 *   to `"Test Notification"` -> [InboundWebhookClassification.TestPing] (`200 OK`, zero syncs).
 * - Request events (`MEDIA_PENDING`, `MEDIA_APPROVED`, `MEDIA_AUTO_APPROVED`, `MEDIA_AVAILABLE`,
 *   `MEDIA_DECLINED`, `MEDIA_FAILED`, `MEDIA_AUTO_REQUESTED`) -> `Trigger(setOf(MEDIA_REQUESTS))`.
 * - Issue events (`ISSUE_CREATED`, `ISSUE_COMMENT`, `ISSUE_RESOLVED`, `ISSUE_REOPENED`)
 *   -> `Trigger(setOf(REPORTED_ISSUES))`.
 * - Customized, unrecognized, malformed, or empty payloads ->
 *   [InboundWebhookClassification.FallbackAll] (clamped by `endpoint.allowedTopics`).
 */
class SeerrInboundWebhookClassifier : InboundWebhookClassifier {
    override val classifierKey: String = CLASSIFIER_KEY

    override fun classify(
        headers: InboundWebhookHeaders,
        rawBody: ByteArray,
    ): InboundWebhookClassification {
        if (headers.first(GenericInboundWebhookClassifier.TEST_HEADER_NAME)?.trim().equals("true", ignoreCase = true)) {
            return InboundWebhookClassification.TestPing(eventLabel = TEST_HEADER_LABEL)
        }

        val parsed = parseJsonObject(rawBody)
            ?: return InboundWebhookClassification.FallbackAll(eventLabel = DEFAULT_EVENT_LABEL)

        val notificationType = normalizeUpperToken(parsed.stringField("notification_type"))
        val eventText = parsed.stringField("event")?.trim()?.takeIf(String::isNotEmpty)
        val subjectText = parsed.stringField("subject")?.trim()?.takeIf(String::isNotEmpty)

        return when {
            notificationType == TEST_NOTIFICATION_TYPE ->
                InboundWebhookClassification.TestPing(eventLabel = TEST_NOTIFICATION_LABEL)

            notificationType != null && notificationType in REQUEST_NOTIFICATION_TYPES ->
                InboundWebhookClassification.Trigger(
                    topics = setOf(InboundWebhookTopic.MEDIA_REQUESTS),
                    eventLabel = notificationType.lowercase(Locale.ROOT),
                )

            notificationType != null && notificationType in ISSUE_NOTIFICATION_TYPES ->
                InboundWebhookClassification.Trigger(
                    topics = setOf(InboundWebhookTopic.REPORTED_ISSUES),
                    eventLabel = notificationType.lowercase(Locale.ROOT),
                )

            notificationType == null && isTestLabel(eventText, subjectText) ->
                InboundWebhookClassification.TestPing(eventLabel = TEST_NOTIFICATION_LABEL)

            notificationType != null ->
                InboundWebhookClassification.FallbackAll(eventLabel = notificationType.lowercase(Locale.ROOT))

            else ->
                InboundWebhookClassification.FallbackAll(eventLabel = DEFAULT_EVENT_LABEL)
        }
    }

    private fun isTestLabel(
        eventText: String?,
        subjectText: String?,
    ): Boolean =
        eventText.equals(TEST_DISPLAY_LABEL, ignoreCase = true) ||
            subjectText.equals(TEST_DISPLAY_LABEL, ignoreCase = true)

    private fun normalizeUpperToken(raw: String?): String? =
        raw?.trim()?.uppercase(Locale.ROOT)?.takeIf(String::isNotEmpty)

    private fun JsonObject.stringField(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.contentOrNull

    private fun parseJsonObject(rawBody: ByteArray): JsonObject? {
        if (rawBody.isEmpty()) return null
        val text = rawBody.toString(Charsets.UTF_8)
        return Either.catch { MiruJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
    }

    companion object {
        const val CLASSIFIER_KEY: String = "seerr"
        private const val TEST_HEADER_LABEL: String = "seerr.test"
        private const val TEST_NOTIFICATION_TYPE: String = "TEST_NOTIFICATION"
        private const val TEST_NOTIFICATION_LABEL: String = "test_notification"
        private const val TEST_DISPLAY_LABEL: String = "Test Notification"
        private const val DEFAULT_EVENT_LABEL: String = "seerr"

        private val REQUEST_NOTIFICATION_TYPES: Set<String> =
            setOf(
                "MEDIA_PENDING",
                "MEDIA_APPROVED",
                "MEDIA_AUTO_APPROVED",
                "MEDIA_AVAILABLE",
                "MEDIA_DECLINED",
                "MEDIA_FAILED",
                "MEDIA_AUTO_REQUESTED",
            )

        private val ISSUE_NOTIFICATION_TYPES: Set<String> =
            setOf(
                "ISSUE_CREATED",
                "ISSUE_COMMENT",
                "ISSUE_RESOLVED",
                "ISSUE_REOPENED",
            )
    }
}
