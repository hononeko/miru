package app.hononeko.miru.http.auth

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.testing.testApplication

class AuthClientIpTest :
    FunSpec({
        test("resolveAuthClientIp ignores forwarding headers when untrusted and uses rightmost X-Forwarded-For when trusted") {
            testApplication {
                routing {
                    get("/untrusted") {
                        call.respondText(resolveAuthClientIp(call, trustProxyHeaders = false))
                    }
                    get("/trusted") {
                        call.respondText(resolveAuthClientIp(call, trustProxyHeaders = true))
                    }
                }

                val untrusted =
                    client.get("/untrusted") {
                        header(HttpHeaders.XForwardedFor, "1.2.3.4, 5.6.7.8")
                        header("X-Real-IP", "9.9.9.9")
                    }
                untrusted.status shouldBe HttpStatusCode.OK
                untrusted.bodyAsText() shouldBe "localhost"

                val trustedXff =
                    client.get("/trusted") {
                        header(HttpHeaders.XForwardedFor, "203.0.113.99, 198.51.100.42")
                        header("X-Real-IP", "9.9.9.9")
                    }
                trustedXff.status shouldBe HttpStatusCode.OK
                trustedXff.bodyAsText() shouldBe "198.51.100.42"

                val trustedRealIp =
                    client.get("/trusted") {
                        header(HttpHeaders.XForwardedFor, " , ")
                        header("X-Real-IP", "192.0.2.77")
                    }
                trustedRealIp.bodyAsText() shouldBe "192.0.2.77"

                val multiHeaderXff =
                    client.get("/trusted") {
                        headers.append(HttpHeaders.XForwardedFor, "203.0.113.1, 203.0.113.2")
                        headers.append(HttpHeaders.XForwardedFor, "198.51.100.77")
                    }
                multiHeaderXff.bodyAsText() shouldBe "198.51.100.77"

                val multiHeaderTrailingBlank =
                    client.get("/trusted") {
                        headers.append(HttpHeaders.XForwardedFor, "203.0.113.10")
                        headers.append(HttpHeaders.XForwardedFor, " , ")
                    }
                multiHeaderTrailingBlank.bodyAsText() shouldBe "203.0.113.10"

                val multiRealIp =
                    client.get("/trusted") {
                        headers.append("X-Real-IP", "203.0.113.99")
                        headers.append("X-Real-IP", "192.0.2.88")
                    }
                multiRealIp.bodyAsText() shouldBe "192.0.2.88"
            }
        }

        test("resolveAuthClientIp resolves IPv6 proxy headers") {
            testApplication {
                routing {
                    get("/trusted") {
                        call.respondText(resolveAuthClientIp(call, trustProxyHeaders = true))
                    }
                }

                val xffIpv6 =
                    client.get("/trusted") {
                        header(HttpHeaders.XForwardedFor, "203.0.113.99, 2001:0db8:85a3:0000:0000:8a2e:0370:7334")
                    }
                xffIpv6.status shouldBe HttpStatusCode.OK
                xffIpv6.bodyAsText() shouldBe "2001:0db8:85a3:0000:0000:8a2e:0370:7334"

                val realIpIpv6 =
                    client.get("/trusted") {
                        header("X-Real-IP", "2001:db8::cafe")
                    }
                realIpIpv6.bodyAsText() shouldBe "2001:db8::cafe"
            }
        }
    })
