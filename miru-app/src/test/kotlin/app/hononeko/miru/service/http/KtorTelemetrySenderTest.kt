package app.hononeko.miru.service.http

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.service.VersionTelemetryService
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.content.TextContent
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException

class KtorTelemetrySenderTest :
    FunSpec({
        test("POSTs strict minimal JSON payload with Miru User-Agent and returns Right on 204") {
            var capturedMethod: HttpMethod? = null
            var capturedUrl: String? = null
            var capturedUserAgent: String? = null
            var capturedContentType: ContentType? = null
            var capturedBody: String? = null

            val client =
                createTelemetryHttpClient(
                    engine =
                        MockEngine { request ->
                            capturedMethod = request.method
                            capturedUrl = request.url.toString()
                            capturedUserAgent = request.headers[HttpHeaders.UserAgent]
                            capturedContentType = request.body.contentType
                            capturedBody = (request.body as? TextContent)?.text
                            respond(content = "", status = HttpStatusCode.NoContent)
                        },
                )
            try {
                val sender = ktorTelemetrySender { client }
                sender
                    .sendPing(
                        endpointUrl = VersionTelemetryService.DEFAULT_TELEMETRY_ENDPOINT_URL,
                        installationId = "550e8400-e29b-41d4-a716-446655440000",
                        version = "2.6.0-rc.9",
                    ).shouldBeRight()

                capturedMethod shouldBe HttpMethod.Post
                capturedUrl shouldBe VersionTelemetryService.DEFAULT_TELEMETRY_ENDPOINT_URL
                capturedUserAgent shouldBe "Miru/2.6.0-rc.9"
                capturedContentType shouldBe ContentType.Application.Json

                val json = MiruJson.parseToJsonElement(capturedBody!!).jsonObject
                json.keys shouldBe setOf("installationId", "version")
                json["installationId"]?.jsonPrimitive?.content shouldBe "550e8400-e29b-41d4-a716-446655440000"
                json["version"]?.jsonPrimitive?.content shouldBe "2.6.0-rc.9"
            } finally {
                client.close()
            }
        }

        test("returns UpstreamUnavailable on non-2xx HTTP status or network error") {
            val statusClient =
                createTelemetryHttpClient(
                    engine = MockEngine { respondError(HttpStatusCode.TooManyRequests) },
                )
            try {
                val err =
                    ktorTelemetrySender { statusClient }
                        .sendPing(
                            endpointUrl = VersionTelemetryService.DEFAULT_TELEMETRY_ENDPOINT_URL,
                            installationId = "550e8400-e29b-41d4-a716-446655440000",
                            version = "2.6.0",
                        ).shouldBeLeft()
                err.provider shouldBe "telemetry"
            } finally {
                statusClient.close()
            }

            val networkClient =
                createTelemetryHttpClient(
                    engine = MockEngine { throw IOException("air-gapped host") },
                )
            try {
                val err =
                    ktorTelemetrySender { networkClient }
                        .sendPing(
                            endpointUrl = VersionTelemetryService.DEFAULT_TELEMETRY_ENDPOINT_URL,
                            installationId = "550e8400-e29b-41d4-a716-446655440000",
                            version = "2.6.0",
                        ).shouldBeLeft()
                err.provider shouldBe "telemetry"
            } finally {
                networkClient.close()
            }
        }
    })
