package app.hononeko.miru.http

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.ProblemDetails
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel

class RequestBodyLimitUnitTest :
    FunSpec({
        test("installRequestBodyLimit applies default and per-route limits using unified routing traversal") {
            testApplication {
                application {
                    install(StatusPages) {
                        exception<Throwable> { call, cause ->
                            val tooLarge = findPayloadTooLargeCause(cause)
                            if (tooLarge != null) {
                                call.respondError(payloadTooLargeErrorForCall(call, jsonMaxBodyBytes = 32L))
                            } else {
                                call.respondError(MiruError.InternalError("unexpected"))
                            }
                        }
                    }
                    routing {
                        route("/api/v1") {
                            post("/default-limit") {
                                call.respondText(call.receiveText())
                            }
                            routeBodyLimit(
                                maxBytes = 128L,
                                onPayloadTooLarge = {
                                    MiruError.PayloadTooLarge(maxBytes = 128L, message = "Custom payload too large")
                                },
                            ) {
                                post("/custom-limit") {
                                    call.respondText(call.receiveText())
                                }
                            }
                            routeBodyLimit(maxBytes = Long.MAX_VALUE) {
                                post("/exempt") {
                                    call.respondText(call.receiveText())
                                }
                            }
                        }
                    }
                    installRequestBodyLimit(jsonMaxBodyBytes = 32L)
                }

                // Under default limit -> 200
                client
                    .post("/api/v1/default-limit") {
                        contentType(ContentType.Text.Plain)
                        setBody("hello")
                    }.status shouldBe HttpStatusCode.OK

                // Over default limit (declared Content-Length) -> 413
                client
                    .post("/api/v1/default-limit") {
                        contentType(ContentType.Text.Plain)
                        setBody("x".repeat(40))
                    }.shouldBeProblem(HttpStatusCode.PayloadTooLarge)
                    .detail shouldContain "32 bytes"

                // Over default limit (chunked/unknown length) -> 413 during receiveText
                client
                    .post("/api/v1/default-limit") {
                        contentType(ContentType.Text.Plain)
                        setBody(ByteReadChannel("y".repeat(48).encodeToByteArray()))
                    }.shouldBeProblem(HttpStatusCode.PayloadTooLarge)

                // Custom per-route limit allows 64 bytes and rejects 200 bytes with custom message
                client
                    .post("/api/v1/custom-limit") {
                        contentType(ContentType.Text.Plain)
                        setBody("a".repeat(64))
                    }.status shouldBe HttpStatusCode.OK

                val customErr: ProblemDetails =
                    client
                        .post("/api/v1/custom-limit") {
                            contentType(ContentType.Text.Plain)
                            setBody("a".repeat(200))
                        }.shouldBeProblem(HttpStatusCode.PayloadTooLarge)
                customErr.detail shouldBe "Custom payload too large"

                // Exempt route (maxBytes = 0) allows payloads exceeding default limit
                client
                    .post("/api/v1/exempt") {
                        contentType(ContentType.Text.Plain)
                        setBody("z".repeat(256))
                    }.status shouldBe HttpStatusCode.OK
            }
        }

        test("findPayloadTooLargeCause walks nested causes and ignores cyclic or unrelated exceptions") {
            val root = PayloadTooLargeException(64L)
            val wrapped = IllegalStateException("wrapper", RuntimeException("mid", root))
            findPayloadTooLargeCause(wrapped) shouldBe root
            findPayloadTooLargeCause(IllegalArgumentException("other")).shouldBeNull()
        }
    })
