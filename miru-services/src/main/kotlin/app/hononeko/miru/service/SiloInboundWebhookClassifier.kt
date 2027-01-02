package app.hononeko.miru.service

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.webhook.inbound.InboundWebhookClassification
import app.hononeko.miru.webhook.inbound.InboundWebhookClassifier
import app.hononeko.miru.webhook.inbound.InboundWebhookHeaders
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import arrow.core.Either
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.util.Locale

/**
 * Stateless payload classifier for Silo outbound webhooks (Admin Server Notification Channels,
 * per-profile generic webhooks, and companion `silo-plugin-miru` event bridges).
 *
 * Classification rules (always total and bounded-memory; effective topics are still intersected
 * centrally with `endpoint.allowedTopics` in [InboundWebhookService]):
 * - `X-Miru-Test: true`, JSON `"test": true` (used by Silo's `POST /server-channels/{id}/test`),
 *   or event/type in `{ "test", "ping", "silo.test" }` -> [InboundWebhookClassification.TestPing].
 * - `request.*` (e.g. `request.submitted`, `request.approved`, `request.declined`,
 *   `request.fulfilled`) -> `Trigger(setOf(MEDIA_REQUESTS))`.
 * - `issue.*` (e.g. `issue.created`, `issue.resolved`, `issue.dismissed`, `issue.reply`)
 *   -> `Trigger(setOf(REPORTED_ISSUES))`.
 * - `content.added`, `catalog.*` (e.g. `catalog.library.changed`, `catalog.item.changed`),
 *   `scan.completed`, `episode.available`, `watchlist.available` -> `Trigger(setOf(LIBRARY_CATALOG))`.
 * - `session.*` (e.g. `session.started`, `session.paused`, `session.resumed`, `session.stopped`)
 *   -> `Trigger(setOf(LIVE_SESSIONS))`.
 * - Unrecognized, custom, or empty payloads -> [InboundWebhookClassification.FallbackAll].
 */
class SiloInboundWebhookClassifier : InboundWebhookClassifier {
    override val classifierKey: String = CLASSIFIER_KEY

    override fun classify(
        headers: InboundWebhookHeaders,
        rawBody: ByteArray,
    ): InboundWebhookClassification {
        if (headers.first(GenericInboundWebhookClassifier.TEST_HEADER_NAME)?.trim().equals("true", ignoreCase = true)) {
            return InboundWebhookClassification.TestPing(eventLabel = TEST_EVENT_LABEL)
        }

        val headerEvent = normalizeEventToken(headers.first(SILO_EVENT_HEADER))
        val parsed = parseJsonObject(rawBody)
        val isTestBody = (parsed?.get("test") as? JsonPrimitive)?.booleanOrNull == true
        val bodyEvent = normalizeEventToken((parsed?.get("event") as? JsonPrimitive)?.contentOrNull)
        val bodyType = normalizeEventToken((parsed?.get("type") as? JsonPrimitive)?.contentOrNull)

        val primaryEvent = headerEvent ?: bodyEvent
        if (isTestBody) {
            val label = primaryEvent?.let { "$it.test" } ?: TEST_EVENT_LABEL
            return InboundWebhookClassification.TestPing(eventLabel = label)
        }

        if (primaryEvent in TEST_EVENTS || bodyType in TEST_EVENTS) {
            return InboundWebhookClassification.TestPing(eventLabel = primaryEvent ?: bodyType ?: TEST_EVENT_LABEL)
        }

        val effectiveEvent =
            if (primaryEvent == NOTIFICATION_CREATED_EVENT && bodyType != null) {
                bodyType
            } else {
                primaryEvent ?: bodyType
            }

        if (effectiveEvent == null) {
            return InboundWebhookClassification.FallbackAll(eventLabel = DEFAULT_EVENT_LABEL)
        }

        return when {
            effectiveEvent.startsWith(REQUEST_EVENT_PREFIX) ->
                InboundWebhookClassification.Trigger(
                    topics = setOf(InboundWebhookTopic.MEDIA_REQUESTS),
                    eventLabel = effectiveEvent,
                )

            effectiveEvent.startsWith(ISSUE_EVENT_PREFIX) ->
                InboundWebhookClassification.Trigger(
                    topics = setOf(InboundWebhookTopic.REPORTED_ISSUES),
                    eventLabel = effectiveEvent,
                )

            isCatalogEvent(effectiveEvent) ->
                InboundWebhookClassification.Trigger(
                    topics = setOf(InboundWebhookTopic.LIBRARY_CATALOG),
                    eventLabel = effectiveEvent,
                )

            effectiveEvent.startsWith(SESSION_EVENT_PREFIX) ->
                InboundWebhookClassification.Trigger(
                    topics = setOf(InboundWebhookTopic.LIVE_SESSIONS),
                    eventLabel = effectiveEvent,
                )

            else -> InboundWebhookClassification.FallbackAll(eventLabel = effectiveEvent)
        }
    }

    private fun isCatalogEvent(event: String): Boolean =
        event in CATALOG_EVENTS || event.startsWith(CATALOG_EVENT_PREFIX)

    private fun normalizeEventToken(raw: String?): String? =
        raw?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)

    private fun parseJsonObject(rawBody: ByteArray): JsonObject? {
        if (rawBody.isEmpty()) return null
        val text = rawBody.toString(Charsets.UTF_8)
        return Either.catch { MiruJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
    }

    companion object {
        const val CLASSIFIER_KEY: String = "silo"
        private const val SILO_EVENT_HEADER: String = "x-silo-event"
        private const val TEST_EVENT_LABEL: String = "silo.test"
        private const val DEFAULT_EVENT_LABEL: String = "silo"
        private const val NOTIFICATION_CREATED_EVENT: String = "notification.created"
        private const val REQUEST_EVENT_PREFIX: String = "request."
        private const val ISSUE_EVENT_PREFIX: String = "issue."
        private const val CATALOG_EVENT_PREFIX: String = "catalog."
        private const val SESSION_EVENT_PREFIX: String = "session."

        private val TEST_EVENTS: Set<String> = setOf("test", "ping", "silo.test")
        private val CATALOG_EVENTS: Set<String> =
            setOf(
                "content.added",
                "scan.completed",
                "episode.available",
                "watchlist.available",
            )
    }
}
