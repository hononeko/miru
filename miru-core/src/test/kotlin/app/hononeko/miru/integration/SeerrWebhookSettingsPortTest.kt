package app.hononeko.miru.integration

import app.hononeko.miru.auth.TestCredentials
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

class SeerrWebhookSettingsPortTest :
    FunSpec({
        test("forTopics combines request and issue notification bitmask flags deterministically") {
            SeerrNotificationTypeFlags.forTopics(requestsEnabled = false, issuesEnabled = false) shouldBe 0
            SeerrNotificationTypeFlags.forTopics(requestsEnabled = true, issuesEnabled = false) shouldBe
                SeerrNotificationTypeFlags.ALL_REQUEST_EVENTS
            SeerrNotificationTypeFlags.forTopics(requestsEnabled = false, issuesEnabled = true) shouldBe
                SeerrNotificationTypeFlags.ALL_ISSUE_EVENTS
            SeerrNotificationTypeFlags.forTopics(requestsEnabled = true, issuesEnabled = true) shouldBe
                (SeerrNotificationTypeFlags.ALL_REQUEST_EVENTS or SeerrNotificationTypeFlags.ALL_ISSUE_EVENTS)
        }

        test("toString redacts authHeader and customHeader values") {
            val bearer = TestCredentials.token(seed = "seerr-webhook-port-bearer")
            val customVal = TestCredentials.token(seed = "seerr-webhook-port-custom")
            val header = SeerrWebhookCustomHeader(key = "X-Custom-Token", value = customVal)
            header.toString() shouldContain "X-Custom-Token"
            header.toString() shouldContain "***"
            header.toString() shouldNotContain customVal

            val settings =
                SeerrWebhookAgentSettings(
                    enabled = true,
                    embedPoster = false,
                    types = SeerrNotificationTypeFlags.ALL_REQUEST_EVENTS,
                    webhookUrl = "https://user:pass@discord.com:8443/api/webhooks/12345/super-secret-path?token=xyz",
                    authHeader = "Bearer $bearer",
                    jsonPayload = """{"notification_type":"{{notification_type}}"}""",
                    customHeaders = listOf(header),
                    supportVariables = false,
                )
            val rendered = settings.toString()
            rendered shouldContain "webhookUrl=https://discord.com:8443/***"
            rendered shouldContain "authHeader=***"
            rendered shouldContain "customHeaders=1"
            rendered shouldNotContain bearer
            rendered shouldNotContain customVal
            rendered shouldNotContain "super-secret-path"
            rendered shouldNotContain "token=xyz"
            rendered shouldNotContain "user:pass"

            val emptyAuth = settings.copy(authHeader = "", webhookUrl = "")
            emptyAuth.toString() shouldContain "authHeader=,"
            emptyAuth.toString() shouldContain "webhookUrl=,"

            val badUrl = settings.copy(webhookUrl = "ftp://internal/secret")
            badUrl.toString() shouldContain "webhookUrl=***"
            badUrl.toString() shouldNotContain "secret"
        }
    })
