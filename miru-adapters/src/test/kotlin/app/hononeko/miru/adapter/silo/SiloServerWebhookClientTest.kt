package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.RemoteWebhookChannelCreateRequest
import app.hononeko.miru.adapter.http.MediaServerHttpClient
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookHmacScheme
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.header
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class SiloServerWebhookClientTest :
    FunSpec({
        val baseUrl = "https://silo.example.test"

        fun createClient(engine: MockEngine): SiloServerWebhookClient {
            val httpClient = createSiloHttpClient(engine = engine, allowedOrigins = siloAllowedRestOrigins(baseUrl))
            val sharedHttp =
                MediaServerHttpClient(
                    provider = SiloMediaServerAdapter.PROVIDER_NAME,
                    displayName = "Silo",
                    httpClient = httpClient,
                    allowedOrigins = siloAllowedRestOrigins(baseUrl),
                    applyDefaultHeaders = { header(HttpHeaders.Authorization, "Bearer test-silo-admin-key") },
                )
            return SiloServerWebhookClient(baseUrl = baseUrl, sharedHttp = sharedHttp)
        }

        test("listRemoteWebhookChannels paginates server channels cleanly") {
            val engine =
                MockEngine { request ->
                    request.method shouldBe HttpMethod.Get
                    request.url.encodedPath shouldBe "/api/v2/admin/notifications/server-channels"
                    val cursor = request.url.parameters["cursor"]
                    if (cursor == null) {
                        respond(
                            content =
                                """
                                {
                                  "items": [
                                    {
                                      "id": "ch-1",
                                      "name": "Miru",
                                      "type": "generic",
                                      "url_host": "miru.example.com",
                                      "enabled": true,
                                      "consecutive_failures": 0,
                                      "last_success_at": "2026-12-30T12:00:00Z"
                                    }
                                  ],
                                  "page": { "has_more": true, "next_cursor": "cur-2" }
                                }
                                """.trimIndent(),
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    } else {
                        cursor shouldBe "cur-2"
                        respond(
                            content =
                                """
                                {
                                  "items": [
                                    {
                                      "id": "ch-2",
                                      "name": "Discord",
                                      "type": "discord",
                                      "url_host": "discord.com",
                                      "enabled": false,
                                      "consecutive_failures": 3,
                                      "disabled_reason": "HTTP 404"
                                    }
                                  ],
                                  "page": { "has_more": false }
                                }
                                """.trimIndent(),
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }
                }

            val client = createClient(engine)
            client.classifierKey shouldBe "silo"
            client.authMode shouldBe InboundWebhookAuthMode.HMAC_SHA256
            client.hmacScheme shouldBe InboundWebhookHmacScheme.SILO_V1
            client.requiresHttpsUrl shouldBe true

            val channels = client.listRemoteWebhookChannels().shouldBeRight()
            channels.shouldHaveSize(2)
            channels[0].id shouldBe "ch-1"
            channels[0].urlHost shouldBe "miru.example.com"
            channels[0].enabled shouldBe true
            channels[1].id shouldBe "ch-2"
            channels[1].consecutiveFailures shouldBe 3
            channels[1].disabledReason shouldBe "HTTP 404"
        }

        test("createRemoteWebhookChannel posts generic server channel and redacts signingSecret in toString") {
            var capturedBody = ""
            val engine =
                MockEngine { request ->
                    request.method shouldBe HttpMethod.Post
                    request.url.encodedPath shouldBe "/api/v2/admin/notifications/server-channels"
                    capturedBody = (request.body as TextContent).text
                    respond(
                        content =
                            """
                            {
                              "id": "01JCHANNEL",
                              "name": "Miru",
                              "type": "generic",
                              "url_host": "miru.example.com",
                              "signing_secret": "silo_signing_secret_value_123456"
                            }
                            """.trimIndent(),
                        status = HttpStatusCode.Created,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

            val client = createClient(engine)
            val created =
                client
                    .createRemoteWebhookChannel(
                        RemoteWebhookChannelCreateRequest(
                            name = "Miru",
                            url = "https://miru.example.com/api/v1/webhooks/inbound/ep-1",
                            notifyRequests = true,
                            notifyCatalog = false,
                        ),
                    ).shouldBeRight()

            val json = Json.parseToJsonElement(capturedBody).jsonObject
            json["type"]?.jsonPrimitive?.content shouldBe "generic"
            json["notify_request_submitted"]?.jsonPrimitive?.boolean shouldBe true
            json["notify_request_approved"]?.jsonPrimitive?.boolean shouldBe true
            json["notify_request_declined"]?.jsonPrimitive?.boolean shouldBe true
            json["notify_request_fulfilled"]?.jsonPrimitive?.boolean shouldBe true
            json["notify_new_movies"]?.jsonPrimitive?.boolean shouldBe false
            json["notify_new_episodes"]?.jsonPrimitive?.boolean shouldBe false

            created.id shouldBe "01JCHANNEL"
            created.signingSecret shouldBe "silo_signing_secret_value_123456"
            created.toString() shouldNotContain "silo_signing_secret_value_123456"
        }

        test("maps 403 scoped key and 422 private destination errors cleanly") {
            val forbiddenEngine =
                MockEngine {
                    respond(
                        content = """{"title":"Forbidden","detail":"insufficient scope"}""",
                        status = HttpStatusCode.Forbidden,
                        headers = headersOf(HttpHeaders.ContentType, "application/problem+json"),
                    )
                }
            val authErr =
                createClient(forbiddenEngine)
                    .createRemoteWebhookChannel(
                        RemoteWebhookChannelCreateRequest(name = "Miru", url = "https://miru.example.com/hook"),
                    ).shouldBeLeft() as MiruError.UpstreamAuthError
            authErr.reason shouldBe UpstreamAuthReason.INSUFFICIENT_SCOPE
            authErr.httpStatusCode shouldBe 403

            val privateIpEngine =
                MockEngine {
                    respond(
                        content =
                            """{"title":"Validation failed",""" +
                                """"detail":"webhook destinations on private or special-use networks are not allowed"}""",
                        status = HttpStatusCode.UnprocessableEntity,
                        headers = headersOf(HttpHeaders.ContentType, "application/problem+json"),
                    )
                }
            val privateErr =
                createClient(privateIpEngine)
                    .createRemoteWebhookChannel(
                        RemoteWebhookChannelCreateRequest(name = "Miru", url = "https://192.168.1.50/hook"),
                    ).shouldBeLeft() as MiruError.ValidationError
            privateErr.message shouldContain "/admin/settings/notifications"
            privateErr.message shouldContain "Allow webhooks to private addresses"

            val genericInvalidEngine =
                MockEngine {
                    respond(
                        content =
                            """{"title":"Validation failed",""" +
                                """"detail":"Invalid notification destination configuration."}""",
                        status = HttpStatusCode.UnprocessableEntity,
                        headers = headersOf(HttpHeaders.ContentType, "application/problem+json"),
                    )
                }
            val genericErr =
                createClient(genericInvalidEngine)
                    .createRemoteWebhookChannel(
                        RemoteWebhookChannelCreateRequest(name = "Miru", url = "https://miru.internal/hook"),
                    ).shouldBeLeft() as MiruError.ValidationError
            genericErr.message shouldContain "/admin/settings/notifications"
            genericErr.message shouldContain "Allow webhooks to private addresses"
            genericErr.message shouldContain "https://"
        }

        test("rotateRemoteWebhookSecret, testRemoteWebhookChannel, and deleteRemoteWebhookChannel work end-to-end") {
            val engine =
                MockEngine { request ->
                    when (request.url.encodedPath) {
                        "/api/v2/admin/notifications/server-channels/ch-1/rotate-secret" -> {
                            request.method shouldBe HttpMethod.Post
                            respond(
                                content = """{"signing_secret":"rotated_silo_secret_987654321"}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }

                        "/api/v2/admin/notifications/server-channels/ch-1/test" -> {
                            request.method shouldBe HttpMethod.Post
                            respond(
                                content = """{"ok":true,"http_status":200,"duration_ms":37,"message":""}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }

                        "/api/v2/admin/notifications/server-channels/ch-1" -> {
                            request.method shouldBe HttpMethod.Delete
                            respond(content = "", status = HttpStatusCode.NoContent)
                        }

                        "/api/v2/admin/notifications/server-channels/missing-ch" -> {
                            request.method shouldBe HttpMethod.Delete
                            respond(content = "", status = HttpStatusCode.NotFound)
                        }

                        else -> error("Unexpected request: ${request.url}")
                    }
                }

            val client = createClient(engine)
            client.rotateRemoteWebhookSecret("ch-1").shouldBeRight() shouldBe "rotated_silo_secret_987654321"
            val testRes = client.testRemoteWebhookChannel("ch-1").shouldBeRight()
            testRes.ok shouldBe true
            testRes.httpStatus shouldBe 200
            testRes.durationMs shouldBe 37L
            testRes.message shouldBe null

            client.deleteRemoteWebhookChannel("ch-1").shouldBeRight()
            // 404 on DELETE is treated as idempotent success
            client.deleteRemoteWebhookChannel("missing-ch").shouldBeRight()
        }
    })
