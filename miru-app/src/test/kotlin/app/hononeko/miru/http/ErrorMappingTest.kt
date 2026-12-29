package app.hononeko.miru.http

import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.miruModule
import arrow.core.right
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.request.receive
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory

@Serializable
private data class SampleCountPayload(
    val count: Int,
)

class ErrorMappingTest :
    FunSpec({
        val testConfig =
            AppConfig(
                server = ServerConfig(host = "127.0.0.1", port = 8080),
                database = DatabaseConfig.Sqlite(":memory:"),
                session = SessionConfig(),
                auth = AuthConfig(mode = AuthMode.NONE),
            )

        test("answers every JSON body it cannot read with a 400 problem, never a 500") {
            testApplication {
                application {
                    miruModule(config = testConfig)
                    routing {
                        post("/test/json") { call.respondEither(call.receive<SampleCountPayload>().right()) }
                    }
                }

                suspend fun send(
                    contentType: String?,
                    body: String,
                ) = client.post("/test/json") {
                    contentType?.let { header(HttpHeaders.ContentType, it) }
                    setBody(body)
                }

                send("application/json", """{"count":2147483647}""").shouldHaveStatus(HttpStatusCode.OK)
                send("application/json; charset=utf-8", """{"count":-2147483648}""").shouldHaveStatus(HttpStatusCode.OK)

                // Not sent as JSON: Ktor throws IOExceptions here, which are not BadRequestExceptions
                for (contentType in listOf(null, "text/plain", "application/xml", "application/x-www-form-urlencoded")) {
                    val problem = send(contentType, """{"count":1}""").shouldBeProblem(field = HttpHeaders.ContentType)
                    problem.detail shouldContain "application/json"
                }

                val unreadable =
                    listOf(
                        "",
                        "{",
                        "[]",
                        "null",
                        """{"count":"one"}""",
                        """{"count":1.5}""",
                        """{"count":2147483648}""",
                        """{"count":-2147483649}""",
                        """{"count":99999999999999999999999999}""",
                        """{}""",
                    )
                for (body in unreadable) {
                    send("application/json", body).shouldBeProblem()
                }
            }
        }

        test("StatusPages maps BadRequestException to 400 ProblemDetails and hides internal exception details") {
            testApplication {
                application {
                    miruModule(config = testConfig)
                    routing {
                        get("/test/bad-request") {
                            throw BadRequestException("Invalid JSON body")
                        }
                        get("/test/crash") {
                            throw IllegalStateException("super-secret-stack-detail")
                        }
                    }
                }

                val badReqResponse = client.get("/test/bad-request")
                badReqResponse.status shouldBe HttpStatusCode.BadRequest
                badReqResponse.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson

                val crashResponse = client.get("/test/crash")
                crashResponse.status shouldBe HttpStatusCode.InternalServerError
                crashResponse.bodyAsText() shouldNotContain "super-secret-stack-detail"
            }
        }

        test("StatusPages rethrows CancellationException without logging ErrorMapper ERROR") {
            val errorAppender = ListAppender<ILoggingEvent>().apply { start() }
            val appAppender = ListAppender<ILoggingEvent>().apply { start() }
            val errorLogger = LoggerFactory.getLogger("app.hononeko.miru.http.ErrorMapper") as Logger
            val appLogger = LoggerFactory.getLogger("app.hononeko.miru.Application") as Logger
            val prevErrorLevel = errorLogger.level
            val prevAppLevel = appLogger.level
            errorLogger.level = Level.DEBUG
            appLogger.level = Level.DEBUG
            errorLogger.addAppender(errorAppender)
            appLogger.addAppender(appAppender)
            try {
                testApplication {
                    application {
                        miruModule(config = testConfig)
                        routing {
                            get("/test/cancelled") {
                                throw CancellationException("Response was cancelled")
                            }
                        }
                    }

                    val response = client.get("/test/cancelled")
                    response.contentType()?.withoutParameters() shouldBe null
                }
                errorAppender.list.filter { it.level == Level.ERROR } shouldBe emptyList()
                errorAppender.list.filter { it.formattedMessage.contains("Response was cancelled") } shouldBe emptyList()
                appAppender.list.any {
                    it.level == Level.DEBUG && it.formattedMessage.contains("Request cancelled at /test/cancelled")
                } shouldBe true
            } finally {
                errorLogger.level = prevErrorLevel
                appLogger.level = prevAppLevel
                errorLogger.detachAppender(errorAppender)
                appLogger.detachAppender(appAppender)
                errorAppender.stop()
                appAppender.stop()
            }
        }
    })
