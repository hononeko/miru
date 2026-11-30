package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.PlexConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.miruModule
import arrow.core.Either
import arrow.core.left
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
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory

@Serializable
private data class SamplePayload(
    val id: String,
)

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
                plex = PlexConfig(baseUrl = "http://plex.local:32400", token = "test-token"),
                session = SessionConfig(),
                auth = AuthConfig(mode = AuthMode.NONE),
            )

        test("maps every MiruError variant to expected HTTP status code") {
            val expected =
                listOf(
                    MiruError.ValidationError("bad input") to HttpStatusCode.BadRequest,
                    MiruError.Unauthorized() to HttpStatusCode.Unauthorized,
                    MiruError.Forbidden() to HttpStatusCode.Forbidden,
                    MiruError.NotFound("User", "42") to HttpStatusCode.NotFound,
                    MiruError.Conflict("already exists") to HttpStatusCode.Conflict,
                    MiruError.PayloadTooLarge(maxBytes = 1024L, message = "too large") to HttpStatusCode.PayloadTooLarge,
                    MiruError.TooManyRequests("slow down", 15L) to HttpStatusCode.TooManyRequests,
                    MiruError.ServiceUnavailable("standing by", 2L) to HttpStatusCode.ServiceUnavailable,
                    MiruError.UpstreamAuthError("plex", "invalid token") to HttpStatusCode.BadGateway,
                    MiruError.UpstreamUnavailable("plex", "connection refused") to HttpStatusCode.BadGateway,
                    MiruError.PersistenceError("insert", "constraint violation") to HttpStatusCode.InternalServerError,
                    MiruError.InternalError("boom") to HttpStatusCode.InternalServerError,
                )

            expected.forEach { (error, status) ->
                error.toHttpStatus() shouldBe status
                error.toProblemDetails("/test").status shouldBe status.value
            }
        }

        test("upstream auth errors hide the message and show only a detail meant for clients") {
            MiruError.UpstreamAuthError("plex", "raw upstream message").toProblemDetails().detail shouldBe
                "Authentication with upstream provider 'plex' failed"
            MiruError
                .UpstreamAuthError("plex", "raw upstream message", detail = "Needs Plex Pass")
                .toProblemDetails()
                .detail shouldBe "Needs Plex Pass"
        }

        test("logs the path of a failed request, but not its query, which can hold credentials") {
            val errors =
                listOf(
                    MiruError.ValidationError("bad input"),
                    MiruError.UpstreamAuthError("plex", "invalid token"),
                    MiruError.UpstreamUnavailable("plex", "connection refused"),
                    MiruError.PersistenceError("insert", "constraint violation"),
                    MiruError.InternalError("boom"),
                )
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            val errorLogger = LoggerFactory.getLogger("app.hononeko.miru") as Logger
            val previousLevel = errorLogger.level
            errorLogger.level = Level.DEBUG
            errorLogger.addAppender(appender)
            try {
                testApplication {
                    application {
                        miruModule(config = testConfig)
                        routing {
                            errors.forEachIndexed { index, error -> get("/test/error/$index") { call.respondError(error) } }
                        }
                    }
                    errors.indices.forEach { client.get("/test/error/$it?apikey=query-secret") }
                }
            } finally {
                errorLogger.detachAppender(appender)
                errorLogger.level = previousLevel
            }
            val log = appender.list.joinToString("\n") { it.formattedMessage }
            errors.indices.forEach { log shouldContain "/test/error/$it" }
            log shouldNotContain "query-secret"
        }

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

        test("respondEither serializes Right payload and RFC 7807 ProblemDetails for Left") {
            testApplication {
                application {
                    miruModule(config = testConfig)
                    routing {
                        get("/test/ok") {
                            call.respondEither(SamplePayload("abc").right(), HttpStatusCode.Created)
                        }
                        get("/test/validation") {
                            val err: Either<MiruError, SamplePayload> =
                                MiruError
                                    .ValidationError(
                                        message = "Invalid query",
                                        fieldErrors = mapOf("page" to "must be >= 1"),
                                    ).left()
                            call.respondEither(err)
                        }
                        get("/test/not-found") {
                            val err: Either<MiruError, SamplePayload> =
                                MiruError.NotFound(resource = "HistoryEntry", id = "99").left()
                            call.respondEither(err)
                        }
                        get("/test/persistence") {
                            val err: Either<MiruError, SamplePayload> =
                                MiruError
                                    .PersistenceError(
                                        operation = "select_history",
                                        message = "raw sql detail with sensitive column",
                                        cause = IllegalStateException("internal jdbc detail"),
                                    ).left()
                            call.respondEither(err)
                        }
                        get("/test/bad-request") {
                            throw BadRequestException("Invalid JSON body")
                        }
                        get("/test/crash") {
                            throw IllegalStateException("super-secret-stack-detail")
                        }
                        get("/test/rate-limit") {
                            val err: Either<MiruError, SamplePayload> =
                                MiruError.TooManyRequests("Too many requests", retryAfterSeconds = 42L).left()
                            call.respondEither(err)
                        }
                        get("/test/service-unavailable") {
                            val err: Either<MiruError, SamplePayload> =
                                MiruError.ServiceUnavailable("Standing by during rollout", retryAfterSeconds = 3L).left()
                            call.respondEither(err)
                        }
                        get("/test/service-unavailable-clamped") {
                            val err: Either<MiruError, SamplePayload> =
                                MiruError.ServiceUnavailable(retryAfterSeconds = 0L).left()
                            call.respondEither(err)
                        }
                    }
                }

                val okResponse = client.get("/test/ok")
                okResponse.status shouldBe HttpStatusCode.Created
                MiruJson.decodeFromString<SamplePayload>(okResponse.bodyAsText()) shouldBe SamplePayload("abc")

                val validationResponse = client.get("/test/validation")
                validationResponse.status shouldBe HttpStatusCode.BadRequest
                validationResponse.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson
                val validationProblem = MiruJson.decodeFromString<ProblemDetails>(validationResponse.bodyAsText())
                validationProblem.status shouldBe 400
                validationProblem.instance shouldBe "/test/validation"
                validationProblem.errors shouldBe mapOf("page" to "must be >= 1")

                val notFoundResponse = client.get("/test/not-found")
                notFoundResponse.status shouldBe HttpStatusCode.NotFound
                val notFoundProblem = MiruJson.decodeFromString<ProblemDetails>(notFoundResponse.bodyAsText())
                notFoundProblem.detail shouldBe "HistoryEntry '99' was not found"

                val dbResponse = client.get("/test/persistence")
                dbResponse.status shouldBe HttpStatusCode.InternalServerError
                val dbBody = dbResponse.bodyAsText()
                dbBody shouldNotContain "raw sql detail"
                dbBody shouldNotContain "internal jdbc detail"

                val badReqResponse = client.get("/test/bad-request")
                badReqResponse.status shouldBe HttpStatusCode.BadRequest
                badReqResponse.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson

                val crashResponse = client.get("/test/crash")
                crashResponse.status shouldBe HttpStatusCode.InternalServerError
                crashResponse.bodyAsText() shouldNotContain "super-secret-stack-detail"

                val rateLimitResp = client.get("/test/rate-limit")
                rateLimitResp.status shouldBe HttpStatusCode.TooManyRequests
                rateLimitResp.headers[HttpHeaders.RetryAfter] shouldBe "42"
                rateLimitResp.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson

                val unavailableResp = client.get("/test/service-unavailable")
                unavailableResp.status shouldBe HttpStatusCode.ServiceUnavailable
                unavailableResp.headers[HttpHeaders.RetryAfter] shouldBe "3"
                unavailableResp.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson
                val unavailableProblem = MiruJson.decodeFromString<ProblemDetails>(unavailableResp.bodyAsText())
                unavailableProblem.type shouldBe "https://miru.hononeko.app/errors/service-unavailable"
                unavailableProblem.title shouldBe "Service Unavailable"
                unavailableProblem.status shouldBe 503
                unavailableProblem.detail shouldBe "Standing by during rollout"

                val clampedUnavailableResp = client.get("/test/service-unavailable-clamped")
                clampedUnavailableResp.status shouldBe HttpStatusCode.ServiceUnavailable
                clampedUnavailableResp.headers[HttpHeaders.RetryAfter] shouldBe "1"
                clampedUnavailableResp.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson
            }
        }
    })
