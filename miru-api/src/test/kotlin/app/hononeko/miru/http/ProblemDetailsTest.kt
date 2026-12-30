package app.hononeko.miru.http

import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsCacheKey
import app.hononeko.miru.analytics.cache.StatsHttpResponse
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.service.AnalyticsMetric
import app.hononeko.miru.analytics.service.ClientStats
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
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
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.domain.error.toProblemDetails

@Serializable
private data class ProblemTestPayload(
    val id: String,
)

class ProblemDetailsTest :
    FunSpec({
        test("maps every MiruError variant to expected HTTP status code") {
            val expected =
                listOf(
                    MiruError.ValidationError("bad input") to HttpStatusCode.BadRequest,
                    MiruError.Unauthorized() to HttpStatusCode.Unauthorized,
                    MiruError.Forbidden() to HttpStatusCode.Forbidden,
                    MiruError.NotFound("User", "42") to HttpStatusCode.NotFound,
                    MiruError.Conflict("already exists") to HttpStatusCode.Conflict,
                    MiruError.PayloadTooLarge(maxBytes = 1024L, message = "too large") to HttpStatusCode.PayloadTooLarge,
                    MiruError.UnsupportedMediaType("compressed encoding rejected") to HttpStatusCode.UnsupportedMediaType,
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
                        install(ContentNegotiation) { json(MiruJson) }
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

        test("respondEither serializes Right payload and RFC 7807 ProblemDetails for Left") {
            testApplication {
                application {
                    install(ContentNegotiation) { json(MiruJson) }
                    routing {
                        get("/test/ok") {
                            call.respondEither(ProblemTestPayload("abc").right(), HttpStatusCode.Created)
                        }
                        get("/test/validation") {
                            val err: Either<MiruError, ProblemTestPayload> =
                                MiruError
                                    .ValidationError(
                                        message = "Invalid query",
                                        fieldErrors = mapOf("page" to "must be >= 1"),
                                    ).left()
                            call.respondEither(err)
                        }
                        get("/test/not-found") {
                            val err: Either<MiruError, ProblemTestPayload> =
                                MiruError.NotFound(resource = "HistoryEntry", id = "99").left()
                            call.respondEither(err)
                        }
                        get("/test/persistence") {
                            val err: Either<MiruError, ProblemTestPayload> =
                                MiruError
                                    .PersistenceError(
                                        operation = "select_history",
                                        message = "raw sql detail with sensitive column",
                                        cause = IllegalStateException("internal jdbc detail"),
                                    ).left()
                            call.respondEither(err)
                        }
                        get("/test/rate-limit") {
                            val err: Either<MiruError, ProblemTestPayload> =
                                MiruError.TooManyRequests("Too many requests", retryAfterSeconds = 42L).left()
                            call.respondEither(err)
                        }
                        get("/test/service-unavailable") {
                            val err: Either<MiruError, ProblemTestPayload> =
                                MiruError.ServiceUnavailable("Standing by during rollout", retryAfterSeconds = 3L).left()
                            call.respondEither(err)
                        }
                        get("/test/service-unavailable-clamped") {
                            val err: Either<MiruError, ProblemTestPayload> =
                                MiruError.ServiceUnavailable(retryAfterSeconds = 0L).left()
                            call.respondEither(err)
                        }
                    }
                }

                val okResponse = client.get("/test/ok")
                okResponse.status shouldBe HttpStatusCode.Created
                MiruJson.decodeFromString<ProblemTestPayload>(okResponse.bodyAsText()) shouldBe ProblemTestPayload("abc")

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

        test("respondEitherStreaming and respondCachedStats stream JSON for Direct and PreEncoded responses") {
            testApplication {
                application {
                    install(ContentNegotiation) { json(MiruJson) }
                    routing {
                        get("/test/stream/ok") {
                            call.respondEitherStreaming(ProblemTestPayload("streamed").right(), HttpStatusCode.Accepted)
                        }
                        get("/test/stream/err") {
                            val err: Either<MiruError, ProblemTestPayload> = MiruError.ValidationError("bad stream").left()
                            call.respondEitherStreaming(err)
                        }
                        get("/test/cached/direct") {
                            val direct: Either<MiruError, StatsHttpResponse<ProblemTestPayload>> =
                                StatsHttpResponse.Direct(ProblemTestPayload("direct-stream")).right()
                            call.respondCachedStats(direct)
                        }
                        get("/test/cached/preencoded") {
                            val cache = StatsResultCache()
                            val key =
                                StatsCacheKey(
                                    generation = cache.currentGeneration(),
                                    endpoint = StatsCacheEndpoint.Clients,
                                    serverId = null,
                                    scopedUserIds = null,
                                    viewerId = null,
                                    period = "30d",
                                    metric = AnalyticsMetric.PLAYS,
                                    utcDay = 20_000L,
                                )
                            val pre =
                                cache.getOrComputeEncoded(key, nowMs = 10_000L) {
                                    ClientStats(
                                        range = "30d",
                                        fromMs = 1_000L,
                                        totalPlays = 5L,
                                        totalWatchDurationSec = 600L,
                                        transcodeOrRemuxPlays = 1L,
                                        players = emptyList(),
                                        platforms = emptyList(),
                                        videoCodecs = emptyList(),
                                        audioCodecs = emptyList(),
                                        transcodeReasons = emptyList(),
                                    ).right()
                                }
                            call.respondCachedStats(pre)
                        }
                        get("/test/cached/err") {
                            val err: Either<MiruError, StatsHttpResponse<ProblemTestPayload>> =
                                MiruError.NotFound("Stats", "x").left()
                            call.respondCachedStats(err)
                        }
                    }
                }

                val streamOk = client.get("/test/stream/ok")
                streamOk.status shouldBe HttpStatusCode.Accepted
                streamOk.contentType()?.withoutParameters() shouldBe ContentType.Application.Json
                MiruJson.decodeFromString<ProblemTestPayload>(streamOk.bodyAsText()) shouldBe ProblemTestPayload("streamed")

                val streamErr = client.get("/test/stream/err")
                streamErr.status shouldBe HttpStatusCode.BadRequest

                val cachedDirect = client.get("/test/cached/direct")
                cachedDirect.status shouldBe HttpStatusCode.OK
                cachedDirect.contentType()?.withoutParameters() shouldBe ContentType.Application.Json
                MiruJson.decodeFromString<ProblemTestPayload>(cachedDirect.bodyAsText()) shouldBe ProblemTestPayload("direct-stream")

                val cachedPre = client.get("/test/cached/preencoded")
                cachedPre.status shouldBe HttpStatusCode.OK
                MiruJson.decodeFromString<ClientStats>(cachedPre.bodyAsText()).totalPlays shouldBe 5L

                val cachedErr = client.get("/test/cached/err")
                cachedErr.status shouldBe HttpStatusCode.NotFound
            }
        }
    })
