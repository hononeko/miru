package app.hononeko.miru.webhook.inbound

import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.persistence.model.InboundWebhookEndpointRecord
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain

class InboundWebhookContractsTest :
    FunSpec({
        test("InboundWebhookHeaders strips default and custom secret headers case-insensitively") {
            val bearerToken = TestCredentials.webhookSecret(seed = "hdr-bearer")
            val sessionCookie = TestCredentials.token(prefix = "sess", seed = "hdr-cookie")
            val proxyToken = TestCredentials.token(prefix = "proxy", seed = "hdr-proxy")
            val apiKey = TestCredentials.apiKey(seed = "hdr-apikey")
            val sigToken = TestCredentials.token(prefix = "sig", seed = "hdr-sig")
            val customToken = TestCredentials.webhookSecret(seed = "hdr-custom")
            val raw =
                mapOf(
                    "Authorization" to listOf("Bearer $bearerToken"),
                    "Cookie" to listOf("miru_session=$sessionCookie"),
                    "Proxy-Authorization" to listOf("Basic $proxyToken"),
                    "X-Api-Key" to listOf(apiKey),
                    "X-Miru-Signature-256" to listOf("sha256=$sigToken"),
                    "X-Custom-Token" to listOf(customToken),
                    "X-Seerr-Event" to listOf("MEDIA_PENDING"),
                    "x-seerr-event" to listOf("EXTRA"),
                    "Content-Type" to listOf("application/json"),
                )
            val headers = InboundWebhookHeaders.fromSanitized(raw, extraBlockedHeaderNames = setOf("X-Custom-Token"))
            headers.first("authorization").shouldBeNull()
            headers.first("cookie").shouldBeNull()
            headers.first("proxy-authorization").shouldBeNull()
            headers.first("x-api-key").shouldBeNull()
            headers.first("x-miru-signature-256").shouldBeNull()
            headers.first("x-custom-token").shouldBeNull()
            headers.first("X-SEERR-EVENT") shouldBe "MEDIA_PENDING"
            headers.all("x-seerr-event").shouldContainExactly("MEDIA_PENDING", "EXTRA")
            headers.first("content-type") shouldBe "application/json"
            headers.toString() shouldNotContain bearerToken
            headers.toString() shouldNotContain customToken
        }

        test("TriggerRelayCodec round-trips compact trigger JSON and enforces max payload size") {
            val trigger =
                InboundWebhookTrigger(
                    endpointId = "11111111-1111-4111-8111-111111111111",
                    topic = InboundWebhookTopic.MEDIA_REQUESTS,
                    sourceType = "seerr",
                    sourceInstanceId = "default",
                    receivedAtMs = 1_798_550_000_000L,
                )
            val encoded = TriggerRelayCodec.encode(trigger).shouldBeRight()
            encoded.toByteArray(Charsets.UTF_8).size shouldBe encoded.length
            TriggerRelayCodec.decode(encoded) shouldBe trigger
            TriggerRelayCodec.decode("not-json").shouldBeNull()

            val oversized = trigger.copy(sourceInstanceId = "x".repeat(TriggerRelayCodec.MAX_PAYLOAD_BYTES))
            TriggerRelayCodec.encode(oversized).shouldBeLeft()
        }

        test("wire value lookups and CredentialPurpose.INBOUND_WEBHOOK_SIGNING_SECRET work cleanly") {
            InboundWebhookAuthMode.fromWireValue("BEARER_TOKEN") shouldBe InboundWebhookAuthMode.BEARER_TOKEN
            InboundWebhookAuthMode.fromWireValue("header_token") shouldBe InboundWebhookAuthMode.HEADER_TOKEN
            InboundWebhookAuthMode.fromWireValue("hmac_sha256") shouldBe InboundWebhookAuthMode.HMAC_SHA256
            InboundWebhookAuthMode.fromWireValue("unknown").shouldBeNull()

            InboundWebhookTopic.fromWireValue("MEDIA_REQUESTS") shouldBe InboundWebhookTopic.MEDIA_REQUESTS
            InboundWebhookTopic.fromWireValue("reported_issues") shouldBe InboundWebhookTopic.REPORTED_ISSUES
            InboundWebhookTopic.fromWireValue("invalid").shouldBeNull()

            val key = TestCredentials.encryptionKey(seed = "inbound-purpose")
            val secret = TestCredentials.webhookSecret(seed = "inbound-sec")
            val encrypted =
                CredentialCrypto
                    .encrypt(secret, key, CredentialPurpose.INBOUND_WEBHOOK_SIGNING_SECRET, recordId = "ep-1")
                    .shouldBeRight()
            CredentialCrypto
                .decrypt(encrypted, key, CredentialPurpose.INBOUND_WEBHOOK_SIGNING_SECRET, recordId = "ep-1")
                .shouldBeRight() shouldBe secret
            // Wrong purpose or recordId fails AEAD authentication
            CredentialCrypto
                .decrypt(encrypted, key, CredentialPurpose.WEBHOOK_SIGNING_SECRET, recordId = "ep-1")
                .shouldBeLeft()
            CredentialCrypto
                .decrypt(encrypted, key, CredentialPurpose.INBOUND_WEBHOOK_SIGNING_SECRET, recordId = "ep-2")
                .shouldBeLeft()

            val record =
                InboundWebhookEndpointRecord(
                    id = "ep-1",
                    name = "Test",
                    allowedTopics = setOf(InboundWebhookTopic.MEDIA_REQUESTS),
                    authMode = InboundWebhookAuthMode.HMAC_SHA256,
                    encryptedSecret = encrypted,
                    secretPrefix = secret.take(12),
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            record.toString() shouldNotContain encrypted
        }
    })
