package app.hononeko.miru.http

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import kotlin.io.path.writeText

class SecurityHeadersTest :
    FunSpec({
        fun expectedSha256Source(body: String): String {
            val normalized = body.replace("\r\n", "\n").replace("\r", "\n")
            val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
            return "'sha256-${Base64.getEncoder().encodeToString(digest)}'"
        }

        test("extractInlineScriptSha256Hashes hashes inline scripts with CRLF normalization and skips external src scripts") {
            @Suppress("StringShouldBeRawString")
            val inlineOne = "\n\tconsole.log('boot');\n"
            val inlineTwoCrlf = "\r\nwindow.__x = 1;\r\n"
            val html =
                """
                <!doctype html>
                <html>
                  <head>
                    <script src="/theme-init.js"></script>
                    <script type="module" src="/app.js"></script>
                    <script>   </script>
                  </head>
                  <body>
                    <script>$inlineOne</script>
                    <SCRIPT defer>$inlineTwoCrlf</SCRIPT>
                    <script>$inlineOne</script>
                  </body>
                </html>
                """.trimIndent()

            val hashes = extractInlineScriptSha256Hashes(html)
            hashes shouldContainExactly
                listOf(
                    expectedSha256Source(inlineOne),
                    expectedSha256Source(inlineTwoCrlf),
                )
        }

        test("emits global security headers on static web routes with SvelteKit inline script hashes and strict API CSP") {
            val dir = Files.createTempDirectory("miru-sec-headers-")
            val webDir = Files.createDirectory(dir.resolve("static"))
            val inlineScript = "\nconst kit = { start: true };\n"
            val expectedHash = expectedSha256Source(inlineScript)
            webDir.resolve("index.html").writeText(
                "<!doctype html><html><head><script src=\"/theme-init.js\"></script></head>" +
                    "<body><script>$inlineScript</script></body></html>",
            )
            webDir.resolve("theme-init.js").writeText("console.log('theme');")

            try {
                testApplication {
                    application {
                        installSecurityHeaders(resolveWebContentSecurityPolicy(webDir.toString()))
                        routing {
                            get("/healthz") { call.respondText("ok") }
                            get("/readyz") { call.respondText("ok") }
                            get("/api/v1/auth/providers") { call.respondText("{}") }
                            get("/api/v1/auth/me") { call.respond(HttpStatusCode.Unauthorized) }
                            staticWebRoutes(webDir.toString())
                        }
                    }

                    for (webPath in listOf("/", "/users/u-123", "/theme-init.js")) {
                        val res = client.get(webPath)
                        res.status shouldBe HttpStatusCode.OK
                        res.headers["X-Content-Type-Options"] shouldBe "nosniff"
                        res.headers.getAll("X-Content-Type-Options")!! shouldHaveSize 1
                        res.headers["X-Frame-Options"] shouldBe "DENY"
                        res.headers["Referrer-Policy"] shouldBe "strict-origin-when-cross-origin"
                        res.headers["Permissions-Policy"] shouldBe "camera=(), microphone=(), geolocation=()"

                        val csp = res.headers["Content-Security-Policy"]!!
                        csp shouldContain "default-src 'self'"
                        csp shouldContain "script-src 'self' $expectedHash"
                        val scriptDirective = csp.split(';').first { it.trim().startsWith("script-src") }
                        scriptDirective shouldNotContain "'unsafe-inline'"
                        csp shouldContain "frame-ancestors 'none'"
                        csp shouldContain "object-src 'none'"
                        csp shouldContain "base-uri 'self'"
                        csp shouldContain "form-action 'self'"
                        csp shouldContain "style-src 'self' 'unsafe-inline'"
                        csp shouldContain "font-src 'self'"
                        csp shouldNotContain "fonts.googleapis.com"
                        csp shouldNotContain "fonts.gstatic.com"
                    }

                    for (apiCase in listOf(
                        "/healthz" to HttpStatusCode.OK,
                        "/readyz" to HttpStatusCode.OK,
                        "/api/v1/auth/providers" to HttpStatusCode.OK,
                        "/api/v1/auth/me" to HttpStatusCode.Unauthorized,
                        "/api/v1/nonexistent" to HttpStatusCode.NotFound,
                    )) {
                        val (path, expectedStatus) = apiCase
                        val res = client.get(path)
                        res.status shouldBe expectedStatus
                        res.headers["X-Content-Type-Options"] shouldBe "nosniff"
                        res.headers["X-Frame-Options"] shouldBe "DENY"
                        res.headers["Referrer-Policy"] shouldBe "strict-origin-when-cross-origin"
                        res.headers["Permissions-Policy"] shouldBe "camera=(), microphone=(), geolocation=()"
                        res.headers["Content-Security-Policy"] shouldBe "default-src 'none'; frame-ancestors 'none'"
                    }
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
