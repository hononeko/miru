package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.RemoteCompanionEventPushWriteRequest
import app.hononeko.miru.adapter.RemoteIssueTrackerUpsertRequest
import app.hononeko.miru.adapter.http.MediaServerHttpClient
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class SiloCompanionPluginClientTest :
    FunSpec({
        val baseUrl = "https://silo.example.test"
        val syntheticAdminKey = TestCredentials.token(prefix = "silo_admin", seed = "companion-client")
        val syntheticWebhookSecret = TestCredentials.token(prefix = "miru_wh", seed = "companion-secret")
        val endpointUuid = "11111111-2222-4333-8444-555555555555"

        fun createClient(engine: MockEngine): SiloCompanionPluginClient {
            val httpClient = createSiloHttpClient(engine = engine, allowedOrigins = siloAllowedRestOrigins(baseUrl))
            val sharedHttp =
                MediaServerHttpClient(
                    provider = SiloMediaServerAdapter.PROVIDER_NAME,
                    displayName = "Silo",
                    httpClient = httpClient,
                    allowedOrigins = siloAllowedRestOrigins(baseUrl),
                    applyDefaultHeaders = { header(HttpHeaders.Authorization, "Bearer $syntheticAdminKey") },
                )
            return SiloCompanionPluginClient(baseUrl = baseUrl, sharedHttp = sharedHttp)
        }

        fun jsonHeaders() = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

        test("inspectCompanionPlugin paginates installations and reads trackers, available kinds, and issue settings") {
            val engine =
                MockEngine { request ->
                    when (request.url.encodedPath) {
                        "/api/v2/admin/plugins/installations" -> {
                            val cursor = request.url.parameters["cursor"]
                            if (cursor == null) {
                                respond(
                                    content =
                                        """
                                        {
                                          "items": [
                                            { "id": "1", "plugin_id": "silo.seerr", "version": "1.2.0", "enabled": true }
                                          ],
                                          "page": { "has_more": true, "next_cursor": "c2" }
                                        }
                                        """.trimIndent(),
                                    status = HttpStatusCode.OK,
                                    headers = jsonHeaders(),
                                )
                            } else {
                                cursor shouldBe "c2"
                                respond(
                                    content =
                                        """
                                        {
                                          "items": [
                                            {
                                              "id": "4",
                                              "plugin_id": "hononeko.miru",
                                              "version": "0.1.0",
                                              "enabled": true,
                                              "connection_check_supported": true,
                                              "env_managed": { "config_fields": { "event_push": ["miru_base_url"] } },
                                              "global_configs": [
                                                {
                                                  "key": "event_push",
                                                  "value": {
                                                    "enabled": true,
                                                    "miru_base_url": "http://miru:8080",
                                                    "endpoint_id": "$endpointUuid",
                                                    "auth_mode": "hmac_sha256",
                                                    "push_catalog_events": true,
                                                    "push_session_events": false,
                                                    "allow_private_urls": true
                                                  },
                                                  "configured_secrets": ["webhook_secret"]
                                                }
                                              ]
                                            }
                                          ],
                                          "page": { "has_more": false }
                                        }
                                        """.trimIndent(),
                                    status = HttpStatusCode.OK,
                                    headers = jsonHeaders(),
                                )
                            }
                        }

                        "/api/v2/admin/issue-trackers/available" ->
                            respond(
                                content =
                                    """{"items":[{"plugin_id":"hononeko.miru","capability_id":"miru"}]}""",
                                status = HttpStatusCode.OK,
                                headers = jsonHeaders(),
                            )

                        "/api/v2/admin/issue-trackers" ->
                            respond(
                                content =
                                    """
                                    {
                                      "items": [
                                        {
                                          "etag": "\"issue-tracker:trk-1:2\"",
                                          "id": "trk-1",
                                          "name": "Miru",
                                          "plugin_id": "hononeko.miru",
                                          "capability_id": "miru",
                                          "enabled": true,
                                          "base_url": "http://miru:8080",
                                          "api_key_set": true,
                                          "config": {
                                            "endpoint_id": "$endpointUuid",
                                            "auth_mode": "hmac_sha256",
                                            "allow_private_urls": true
                                          },
                                          "match_by_email": true,
                                          "relay_comments": true,
                                          "show_tracker_messages": true,
                                          "last_check_ok": true,
                                          "last_check_message": "Connected",
                                          "last_check_at": "2027-01-01T12:00:00Z"
                                        }
                                      ]
                                    }
                                    """.trimIndent(),
                                status = HttpStatusCode.OK,
                                headers = jsonHeaders(),
                            )

                        "/api/v2/admin/issue-settings" ->
                            respond(
                                content =
                                    """
                                    {
                                      "etag": "\"issue-settings:server:5\"",
                                      "enabled": true,
                                      "active_tracker_connection_id": "trk-1"
                                    }
                                    """.trimIndent(),
                                status = HttpStatusCode.OK,
                                headers = jsonHeaders(),
                            )

                        else -> error("Unexpected path: ${request.url.encodedPath}")
                    }
                }

            val client = createClient(engine)
            val snapshot = client.inspectCompanionPlugin().shouldBeRight()
            snapshot.pluginId shouldBe "hononeko.miru"
            snapshot.capabilityId shouldBe "miru"
            snapshot.trackerCapabilityAvailable shouldBe true

            val inst = snapshot.installation.shouldNotBeNull()
            inst.installationId shouldBe "4"
            inst.version shouldBe "0.1.0"
            inst.enabled shouldBe true
            inst.connectionCheckSupported shouldBe true
            inst.envManagedEventPushFields shouldContainExactly listOf("miru_base_url")
            val ep = inst.eventPushConfig.shouldNotBeNull()
            ep.enabled shouldBe true
            ep.endpointId shouldBe endpointUuid
            ep.authMode shouldBe InboundWebhookAuthMode.HMAC_SHA256
            ep.pushSessionEvents shouldBe false
            ep.secretConfigured shouldBe true

            snapshot.trackerConnections shouldHaveSize 1
            snapshot.trackerConnections.single().id shouldBe "trk-1"
            snapshot.trackerConnections.single().endpointId shouldBe endpointUuid
            snapshot.issueSettings?.activeTrackerConnectionId shouldBe "trk-1"
        }

        test("inspectCompanionPlugin maps 403 to INSUFFICIENT_SCOPE and 404 to UNSUPPORTED_CAPABILITY") {
            val forbiddenClient =
                createClient(
                    MockEngine {
                        respond("""{"title":"Forbidden"}""", HttpStatusCode.Forbidden, jsonHeaders())
                    },
                )
            val authErr = forbiddenClient.inspectCompanionPlugin().shouldBeLeft()
            authErr.shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            authErr.reason shouldBe UpstreamAuthReason.INSUFFICIENT_SCOPE

            val notFoundClient =
                createClient(
                    MockEngine {
                        respond("""{"title":"Not Found"}""", HttpStatusCode.NotFound, jsonHeaders())
                    },
                )
            val unsupportedErr = notFoundClient.inspectCompanionPlugin().shouldBeLeft()
            unsupportedErr.shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            unsupportedErr.reason shouldBe UpstreamFailureReason.UNSUPPORTED_CAPABILITY
        }

        test("tracker create, update, activate, test, delete and event_push write/test follow Silo v2 contracts") {
            val seen = mutableListOf<String>()
            val engine =
                MockEngine { request ->
                    seen += "${request.method.value} ${request.url.encodedPath}"
                    when {
                        request.method == HttpMethod.Post && request.url.encodedPath == "/api/v2/admin/issue-trackers" -> {
                            val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                            body["plugin_id"]?.jsonPrimitive?.content shouldBe "hononeko.miru"
                            body["capability_id"]?.jsonPrimitive?.content shouldBe "miru"
                            body["api_key"]?.jsonPrimitive?.content shouldBe syntheticWebhookSecret
                            body["config"]?.jsonObject?.get("endpoint_id")?.jsonPrimitive?.content shouldBe endpointUuid
                            respond(
                                content =
                                    """
                                    {
                                      "etag": "\"issue-tracker:trk-9:1\"",
                                      "id": "trk-9",
                                      "name": "Miru",
                                      "plugin_id": "hononeko.miru",
                                      "capability_id": "miru",
                                      "enabled": true,
                                      "base_url": "http://miru:8080",
                                      "api_key_set": true,
                                      "config": { "endpoint_id": "$endpointUuid", "auth_mode": "hmac_sha256" }
                                    }
                                    """.trimIndent(),
                                status = HttpStatusCode.Created,
                                headers = jsonHeaders(),
                            )
                        }

                        request.method == HttpMethod.Patch && request.url.encodedPath == "/api/v2/admin/issue-trackers/trk-9" -> {
                            request.headers[HttpHeaders.IfMatch] shouldBe "\"issue-tracker:trk-9:1\""
                            respond(
                                content =
                                    """
                                    {
                                      "etag": "\"issue-tracker:trk-9:2\"",
                                      "id": "trk-9",
                                      "name": "Miru",
                                      "plugin_id": "hononeko.miru",
                                      "capability_id": "miru",
                                      "enabled": true,
                                      "base_url": "http://miru:8080",
                                      "api_key_set": true
                                    }
                                    """.trimIndent(),
                                status = HttpStatusCode.OK,
                                headers = jsonHeaders(),
                            )
                        }

                        request.method == HttpMethod.Patch && request.url.encodedPath == "/api/v2/admin/issue-settings" -> {
                            request.headers[HttpHeaders.IfMatch] shouldBe "\"issue-settings:server:1\""
                            val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                            body["active_tracker_connection_id"]?.jsonPrimitive?.content shouldBe "trk-9"
                            respond(
                                content =
                                    """{"etag":"\"issue-settings:server:2\"","enabled":true,"active_tracker_connection_id":"trk-9"}""",
                                status = HttpStatusCode.OK,
                                headers = jsonHeaders(),
                            )
                        }

                        request.method == HttpMethod.Post && request.url.encodedPath == "/api/v2/admin/issue-trackers/trk-9/test" ->
                            respond(
                                content = """{"ok":true,"message":"Connected to Miru"}""",
                                status = HttpStatusCode.OK,
                                headers = jsonHeaders(),
                            )

                        request.method == HttpMethod.Delete && request.url.encodedPath == "/api/v2/admin/issue-trackers/trk-9" -> {
                            request.headers[HttpHeaders.IfMatch] shouldBe "\"issue-tracker:trk-9:2\""
                            respond("", HttpStatusCode.NoContent)
                        }

                        request.method == HttpMethod.Put && request.url.encodedPath == "/api/v2/admin/plugins/installations/4/config" -> {
                            val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                            body["key"]?.jsonPrimitive?.content shouldBe "event_push"
                            body["value"]?.jsonObject?.get("enabled")?.jsonPrimitive?.boolean shouldBe false
                            body["clear_secrets"]?.jsonArray?.single()?.jsonPrimitive?.content shouldBe "webhook_secret"
                            respond("", HttpStatusCode.NoContent)
                        }

                        request.method == HttpMethod.Post &&
                            request.url.encodedPath == "/api/v2/admin/plugins/installations/4/config/test" ->
                            respond(
                                content = """{"success":true,"message":"Event push OK"}""",
                                status = HttpStatusCode.OK,
                                headers = jsonHeaders(),
                            )

                        else -> error("Unexpected request: ${request.method} ${request.url.encodedPath}")
                    }
                }

            val client = createClient(engine)
            val upsertReq =
                RemoteIssueTrackerUpsertRequest(
                    name = "Miru",
                    baseUrl = "http://miru:8080",
                    apiKey = syntheticWebhookSecret,
                    endpointId = endpointUuid,
                    authMode = InboundWebhookAuthMode.HMAC_SHA256,
                )
            upsertReq.toString() shouldNotContain syntheticWebhookSecret

            val created = client.createIssueTrackerConnection(upsertReq).shouldBeRight()
            created.id shouldBe "trk-9"

            val updated = client.updateIssueTrackerConnection("trk-9", created.etag, upsertReq).shouldBeRight()
            updated.etag shouldBe "\"issue-tracker:trk-9:2\""

            val settings = client.setActiveIssueTracker("\"issue-settings:server:1\"", "trk-9").shouldBeRight()
            settings.activeTrackerConnectionId shouldBe "trk-9"

            val trackerTest = client.testIssueTrackerConnection("trk-9").shouldBeRight()
            trackerTest.ok shouldBe true
            trackerTest.message shouldBe "Connected to Miru"

            client.deleteIssueTrackerConnection("trk-9", updated.etag).shouldBeRight()

            val disableReq = RemoteCompanionEventPushWriteRequest(enabled = false, clearSecret = true)
            disableReq.toString() shouldNotContain syntheticWebhookSecret
            client.updateEventPushConfig("4", disableReq).shouldBeRight()

            val eventTest =
                client
                    .testEventPushConfig(
                        "4",
                        RemoteCompanionEventPushWriteRequest(
                            enabled = true,
                            miruBaseUrl = "http://miru:8080",
                            endpointId = endpointUuid,
                            webhookSecret = syntheticWebhookSecret,
                            authMode = InboundWebhookAuthMode.HMAC_SHA256,
                        ),
                    ).shouldBeRight()
            eventTest.ok shouldBe true
            eventTest.message shouldBe "Event push OK"

            seen shouldHaveSize 7
        }

        test("updateEventPushConfig maps env-managed 422 to Conflict and rejects invalid installationId") {
            val client =
                createClient(
                    MockEngine {
                        respond(
                            content =
                                """
                                {
                                  "title": "Validation failed",
                                  "errors": [
                                    {
                                      "location": "body.miru_base_url",
                                      "code": "managed_by_environment",
                                      "detail": "Set by environment."
                                    }
                                  ]
                                }
                                """.trimIndent(),
                            status = HttpStatusCode.UnprocessableEntity,
                            headers = jsonHeaders(),
                        )
                    },
                )

            val badIdErr =
                client
                    .updateEventPushConfig("not-a-number", RemoteCompanionEventPushWriteRequest(enabled = false))
                    .shouldBeLeft()
            badIdErr.shouldBeInstanceOf<MiruError.ValidationError>()

            val envErr =
                client
                    .updateEventPushConfig("4", RemoteCompanionEventPushWriteRequest(enabled = true))
                    .shouldBeLeft()
            envErr.shouldBeInstanceOf<MiruError.Conflict>()
            envErr.message shouldContain "Set by environment"
        }
    })
