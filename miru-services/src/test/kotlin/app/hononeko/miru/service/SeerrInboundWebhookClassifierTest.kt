package app.hononeko.miru.service

import app.hononeko.miru.webhook.inbound.InboundWebhookClassification
import app.hononeko.miru.webhook.inbound.InboundWebhookHeaders
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class SeerrInboundWebhookClassifierTest :
    FunSpec({
        val classifier = SeerrInboundWebhookClassifier()

        test("exposes expected classifier key") {
            classifier.classifierKey shouldBe "seerr"
        }

        test("classifies X-Miru-Test header and Seerr test payloads as TestPing") {
            classifier.classify(
                headers = InboundWebhookHeaders.fromSanitized(mapOf("X-Miru-Test" to listOf("true"))),
                rawBody = ByteArray(0),
            ) shouldBe InboundWebhookClassification.TestPing(eventLabel = "seerr.test")

            classifier.classify(
                headers = InboundWebhookHeaders.EMPTY,
                rawBody =
                    """{"notification_type":"TEST_NOTIFICATION","event":"Test Notification","subject":"Test Notification"}"""
                        .toByteArray(),
            ) shouldBe InboundWebhookClassification.TestPing(eventLabel = "test_notification")

            // Case-insensitive and whitespace-tolerant notification_type
            classifier.classify(
                headers = InboundWebhookHeaders.EMPTY,
                rawBody = """{"notification_type":"  test_notification "}""".toByteArray(),
            ) shouldBe InboundWebhookClassification.TestPing(eventLabel = "test_notification")

            // Custom template omitting notification_type but keeping event or subject
            classifier.classify(
                headers = InboundWebhookHeaders.EMPTY,
                rawBody = """{"event":"Test Notification"}""".toByteArray(),
            ) shouldBe InboundWebhookClassification.TestPing(eventLabel = "test_notification")

            classifier.classify(
                headers = InboundWebhookHeaders.EMPTY,
                rawBody = """{"subject":"test notification"}""".toByteArray(),
            ) shouldBe InboundWebhookClassification.TestPing(eventLabel = "test_notification")
        }

        test("classifies all Seerr media request notification types to MEDIA_REQUESTS") {
            val requestTypes =
                listOf(
                    "MEDIA_PENDING",
                    "MEDIA_APPROVED",
                    "MEDIA_AUTO_APPROVED",
                    "MEDIA_AVAILABLE",
                    "MEDIA_DECLINED",
                    "MEDIA_FAILED",
                    "MEDIA_AUTO_REQUESTED",
                )
            for (type in requestTypes) {
                classifier.classify(
                    headers = InboundWebhookHeaders.EMPTY,
                    rawBody = """{"notification_type":"$type","event":"Media Request","subject":"Dune"}""".toByteArray(),
                ) shouldBe InboundWebhookClassification.Trigger(
                    topics = setOf(InboundWebhookTopic.MEDIA_REQUESTS),
                    eventLabel = type.lowercase(),
                )
            }
        }

        test("classifies all Seerr issue notification types to REPORTED_ISSUES") {
            val issueTypes =
                listOf(
                    "ISSUE_CREATED",
                    "ISSUE_COMMENT",
                    "ISSUE_RESOLVED",
                    "ISSUE_REOPENED",
                )
            for (type in issueTypes) {
                classifier.classify(
                    headers = InboundWebhookHeaders.EMPTY,
                    rawBody = """{"notification_type":"$type","event":"Issue Reported","subject":"Dune"}""".toByteArray(),
                ) shouldBe InboundWebhookClassification.Trigger(
                    topics = setOf(InboundWebhookTopic.REPORTED_ISSUES),
                    eventLabel = type.lowercase(),
                )
            }
        }

        test("degrades cleanly to FallbackAll on unrecognized, malformed, non-string, or empty payloads") {
            classifier.classify(
                headers = InboundWebhookHeaders.EMPTY,
                rawBody = ByteArray(0),
            ) shouldBe InboundWebhookClassification.FallbackAll(eventLabel = "seerr")

            classifier.classify(
                headers = InboundWebhookHeaders.EMPTY,
                rawBody = "not-json{{{".toByteArray(),
            ) shouldBe InboundWebhookClassification.FallbackAll(eventLabel = "seerr")

            classifier.classify(
                headers = InboundWebhookHeaders.EMPTY,
                rawBody = """["array-not-object"]""".toByteArray(),
            ) shouldBe InboundWebhookClassification.FallbackAll(eventLabel = "seerr")

            classifier.classify(
                headers = InboundWebhookHeaders.EMPTY,
                rawBody = """{"notification_type":"CUSTOM_SEERR_EVENT"}""".toByteArray(),
            ) shouldBe InboundWebhookClassification.FallbackAll(eventLabel = "custom_seerr_event")

            // Non-string JSON fields must never throw or coerce numbers/objects into labels
            classifier.classify(
                headers = InboundWebhookHeaders.EMPTY,
                rawBody = """{"notification_type":123,"event":{"nested":true},"subject":null}""".toByteArray(),
            ) shouldBe InboundWebhookClassification.FallbackAll(eventLabel = "seerr")

            // Custom template with arbitrary keys falls back safely
            classifier.classify(
                headers = InboundWebhookHeaders.EMPTY,
                rawBody = """{"message":"Something changed in Seerr"}""".toByteArray(),
            ) shouldBe InboundWebhookClassification.FallbackAll(eventLabel = "seerr")
        }
    })
