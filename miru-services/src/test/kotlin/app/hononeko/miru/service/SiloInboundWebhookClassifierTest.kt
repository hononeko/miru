package app.hononeko.miru.service

import app.hononeko.miru.webhook.inbound.InboundWebhookClassification
import app.hononeko.miru.webhook.inbound.InboundWebhookHeaders
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class SiloInboundWebhookClassifierTest :
    FunSpec({
        val classifier = SiloInboundWebhookClassifier()

        test("classifies X-Miru-Test header and Silo test=true payloads as TestPing") {
            classifier.classify(
                headers = InboundWebhookHeaders.fromSanitized(mapOf("X-Miru-Test" to listOf("true"))),
                rawBody = ByteArray(0),
            ) shouldBe InboundWebhookClassification.TestPing(eventLabel = "silo.test")

            // Silo's POST /api/v2/admin/notifications/server-channels/{id}/test sends content.added + test=true
            classifier.classify(
                headers = InboundWebhookHeaders.fromSanitized(mapOf("X-Silo-Event" to listOf("content.added"))),
                rawBody = """{"event":"content.added","channel_id":"ch-1","version":1,"test":true,"items":[]}""".toByteArray(),
            ) shouldBe InboundWebhookClassification.TestPing(eventLabel = "content.added.test")

            classifier.classify(
                headers = InboundWebhookHeaders.EMPTY,
                rawBody = """{"event":"silo.test"}""".toByteArray(),
            ) shouldBe InboundWebhookClassification.TestPing(eventLabel = "silo.test")

            classifier.classify(
                headers = InboundWebhookHeaders.EMPTY,
                rawBody = """{"event":"ping"}""".toByteArray(),
            ) shouldBe InboundWebhookClassification.TestPing(eventLabel = "ping")
        }

        test("classifies Silo request lifecycle events to MEDIA_REQUESTS") {
            for (event in listOf("request.submitted", "request.approved", "request.declined", "request.fulfilled")) {
                classifier.classify(
                    headers = InboundWebhookHeaders.fromSanitized(mapOf("X-Silo-Event" to listOf(event))),
                    rawBody = """{"event":"$event","channel_id":"ch-1","test":false,"request":{"id":"req-1"}}""".toByteArray(),
                ) shouldBe InboundWebhookClassification.Trigger(
                    topics = setOf(InboundWebhookTopic.MEDIA_REQUESTS),
                    eventLabel = event,
                )
            }

            // Per-profile webhook envelope (event = notification.created, type = request.approved)
            classifier.classify(
                headers = InboundWebhookHeaders.fromSanitized(mapOf("X-Silo-Event" to listOf("notification.created"))),
                rawBody = """{"event":"notification.created","type":"request.approved","test":false}""".toByteArray(),
            ) shouldBe InboundWebhookClassification.Trigger(
                topics = setOf(InboundWebhookTopic.MEDIA_REQUESTS),
                eventLabel = "request.approved",
            )
        }

        test("classifies Silo issue events to REPORTED_ISSUES") {
            for (event in listOf("issue.created", "issue.resolved", "issue.dismissed", "issue.reply")) {
                classifier.classify(
                    headers = InboundWebhookHeaders.EMPTY,
                    rawBody = """{"event":"notification.created","type":"$event","test":false}""".toByteArray(),
                ) shouldBe InboundWebhookClassification.Trigger(
                    topics = setOf(InboundWebhookTopic.REPORTED_ISSUES),
                    eventLabel = event,
                )
            }

            classifier.classify(
                headers = InboundWebhookHeaders.fromSanitized(mapOf("X-Silo-Event" to listOf("issue.created"))),
                rawBody = """{"event":"issue.created","test":false}""".toByteArray(),
            ) shouldBe InboundWebhookClassification.Trigger(
                topics = setOf(InboundWebhookTopic.REPORTED_ISSUES),
                eventLabel = "issue.created",
            )
        }

        test("classifies Silo content, catalog, and scan events to LIBRARY_CATALOG") {
            for (event in listOf(
                "content.added",
                "catalog.library.changed",
                "catalog.item.changed",
                "scan.completed",
                "episode.available",
                "watchlist.available",
            )) {
                classifier.classify(
                    headers = InboundWebhookHeaders.fromSanitized(mapOf("X-Silo-Event" to listOf(event))),
                    rawBody = """{"event":"$event","test":false}""".toByteArray(),
                ) shouldBe InboundWebhookClassification.Trigger(
                    topics = setOf(InboundWebhookTopic.LIBRARY_CATALOG),
                    eventLabel = event,
                )
            }
        }

        test("classifies Silo session lifecycle events to LIVE_SESSIONS") {
            for (event in listOf("session.started", "session.paused", "session.resumed", "session.stopped")) {
                classifier.classify(
                    headers = InboundWebhookHeaders.fromSanitized(mapOf("X-Silo-Event" to listOf(event))),
                    rawBody = """{"event":"$event","test":false}""".toByteArray(),
                ) shouldBe InboundWebhookClassification.Trigger(
                    topics = setOf(InboundWebhookTopic.LIVE_SESSIONS),
                    eventLabel = event,
                )
            }
        }

        test("degrades cleanly to FallbackAll on empty, malformed, or unrecognized payloads") {
            classifier.classify(
                headers = InboundWebhookHeaders.EMPTY,
                rawBody = ByteArray(0),
            ) shouldBe InboundWebhookClassification.FallbackAll(eventLabel = "silo")

            classifier.classify(
                headers = InboundWebhookHeaders.EMPTY,
                rawBody = "not-json{{{".toByteArray(),
            ) shouldBe InboundWebhookClassification.FallbackAll(eventLabel = "silo")

            classifier.classify(
                headers = InboundWebhookHeaders.fromSanitized(mapOf("X-Silo-Event" to listOf("custom.event"))),
                rawBody = """{"event":"custom.event","test":false}""".toByteArray(),
            ) shouldBe InboundWebhookClassification.FallbackAll(eventLabel = "custom.event")

            // Non-primitive JSON fields must never throw or discard valid sibling fields
            classifier.classify(
                headers = InboundWebhookHeaders.EMPTY,
                rawBody = """{"test":{"nested":true},"type":[],"event":"request.submitted"}""".toByteArray(),
            ) shouldBe InboundWebhookClassification.Trigger(
                topics = setOf(InboundWebhookTopic.MEDIA_REQUESTS),
                eventLabel = "request.submitted",
            )

            classifier.classify(
                headers = InboundWebhookHeaders.EMPTY,
                rawBody = """{"event":{"nested":"bad"}}""".toByteArray(),
            ) shouldBe InboundWebhookClassification.FallbackAll(eventLabel = "silo")
        }
    })
