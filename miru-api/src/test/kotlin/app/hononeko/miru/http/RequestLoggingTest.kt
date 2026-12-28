package app.hononeko.miru.http

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class RequestLoggingTest :
    FunSpec({
        test("logs passing readiness probes at DEBUG, failing ones and other requests at INFO, and skips /healthz") {
            val ready = AtomicBoolean(true)
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            val requestLogger = AtomicReference<Logger>()
            val previousLevel = AtomicReference<Level>()

            try {
                testApplication {
                    application {
                        val logger = environment.log as Logger
                        previousLevel.set(logger.level)
                        logger.level = Level.DEBUG
                        logger.addAppender(appender)
                        requestLogger.set(logger)

                        installRequestLogging()
                        routing {
                            get("/readyz") {
                                val status = if (ready.get()) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
                                call.respondText("{}", status = status)
                            }
                            get("/healthz") { call.respond(HttpStatusCode.OK) }
                            get("/api/v1/ping") { call.respondText("pong") }
                            get("/api/v1/redirect") {
                                call.response.header(
                                    HttpHeaders.Location,
                                    "https://idp.example.com/authorize?state=secret-state&nonce=secret-nonce#frag=1",
                                )
                                call.respond(HttpStatusCode.Found)
                            }
                            get("/api/v1/empty-location") {
                                call.response.header(HttpHeaders.Location, "")
                                call.respond(HttpStatusCode.Found)
                            }
                            get("/api/v1/query-only-location") {
                                call.response.header(HttpHeaders.Location, "?state=secret-state")
                                call.respond(HttpStatusCode.Found)
                            }
                        }
                    }

                    client.get("/readyz")
                    ready.set(false)
                    client.get("/readyz")
                    client.get("/healthz")
                    client.get("/api/v1/ping?apikey=secret-api-key")
                    val noRedirectClient = createClient { followRedirects = false }
                    noRedirectClient.get("/api/v1/redirect")
                    noRedirectClient.get("/api/v1/empty-location")
                    noRedirectClient.get("/api/v1/query-only-location")
                }
            } finally {
                requestLogger.get()?.let { logger ->
                    logger.detachAppender(appender)
                    logger.level = previousLevel.get()
                }
            }

            val allMessages = appender.list.toList().map { it.formattedMessage }
            allMessages.forEach { msg ->
                msg shouldNotContain "secret-api-key"
                msg shouldNotContain "secret-state"
                msg shouldNotContain "secret-nonce"
                msg shouldNotContain "frag=1"
            }

            val requestLine = Regex("""(.+): GET - (\S+) in \d+ms(?: -> (\S+))?""")
            val logged =
                appender.list.toList().mapNotNull { event ->
                    requestLine.matchEntire(event.formattedMessage)?.let { match ->
                        listOf(event.level.toString(), match.groupValues[1], match.groupValues[2], match.groupValues[3])
                    }
                }

            logged shouldContainExactly
                listOf(
                    listOf("DEBUG", "200 OK", "/readyz", ""),
                    listOf("INFO", "503 Service Unavailable", "/readyz", ""),
                    listOf("INFO", "200 OK", "/api/v1/ping", ""),
                    listOf("INFO", "302 Found", "/api/v1/redirect", "https://idp.example.com/authorize"),
                    listOf("INFO", "302 Found", "/api/v1/empty-location", ""),
                    listOf("INFO", "302 Found", "/api/v1/query-only-location", ""),
                )
        }
    })
