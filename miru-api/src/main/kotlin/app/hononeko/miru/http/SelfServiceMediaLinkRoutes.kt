package app.hononeko.miru.http

import app.hononeko.miru.auth.service.AuthRateLimiter
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.auth.AuthCapability
import app.hononeko.miru.http.auth.requireAuth
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.http.auth.resolveAuthClientIp
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.service.SelfServiceMediaLinkService
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

private const val SELF_LINK_LEADER_ONLY_DETAIL =
    "Self-service media account linking is temporarily unavailable while this instance is standing by " +
        "during a rolling update; please retry shortly."

fun Route.selfServiceMediaLinkRoutes(
    selfServiceMediaLinkService: SelfServiceMediaLinkService,
    authRateLimiter: AuthRateLimiter = AuthRateLimiter(),
    trustProxyHeaders: Boolean = false,
    webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    route("/api/v1/auth/me/media-links") {
        requireAuth {
            get("/options") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        selfServiceMediaLinkService.getOptions(principal).bind().toResponse()
                    }
                call.respondEither(result)
            }
        }

        requireAuth(AuthCapability.AUTH_ENABLED) {
            leaderOnly(
                leadershipState = leadershipState,
                detail = SELF_LINK_LEADER_ONLY_DETAIL,
            ) {
                post("/start") {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    val principal =
                        call.requireMiruPrincipal().fold(
                            ifLeft = {
                                call.respondError(it)
                                return@post
                            },
                            ifRight = { it },
                        )
                    val clientIp = resolveAuthClientIp(call, trustProxyHeaders)
                    authRateLimiter.checkAndConsumeSelfLinkStartIpAttempt(clientIp).onLeft { err ->
                        webhookEmitter.emitSelfLinkRateLimited("ip", clientIp, principal.username, err)
                        call.respondError(err)
                        return@post
                    }
                    authRateLimiter.checkAndConsumeSelfLinkStartAccountAttempt(principal.accountId).onLeft { err ->
                        webhookEmitter.emitSelfLinkRateLimited("account", clientIp, principal.username, err)
                        call.respondError(err)
                        return@post
                    }

                    val request = call.receive<StartSelfLinkRequest>()
                    val result =
                        selfServiceMediaLinkService
                            .startAttempt(principal = principal, rawServerId = request.serverId)
                            .map { it.toResponse() }
                    call.respondEither(result)
                }

                post("/attempts/{attemptId}/poll") {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    val attemptId = call.parameters["attemptId"].orEmpty()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            selfServiceMediaLinkService
                                .pollAttempt(principal = principal, rawAttemptId = attemptId)
                                .bind()
                                .toResponse()
                        }
                    call.respondEither(result)
                }

                post("/attempts/{attemptId}/confirm") {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    val attemptId = call.parameters["attemptId"].orEmpty()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            val body = call.receiveOptionalConfirmSelfLinkRequest().bind()
                            selfServiceMediaLinkService
                                .confirmAttempt(
                                    principal = principal,
                                    rawAttemptId = attemptId,
                                    mediaUserId = body.mediaUserId,
                                ).bind()
                                .toResponse()
                        }
                    call.respondEither(result)
                }

                delete("/attempts/{attemptId}") {
                    val attemptId = call.parameters["attemptId"].orEmpty()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            selfServiceMediaLinkService
                                .cancelAttempt(principal = principal, rawAttemptId = attemptId)
                                .bind()
                        }
                    result.fold(
                        ifLeft = { call.respondError(it) },
                        ifRight = { call.respond(HttpStatusCode.NoContent) },
                    )
                }
            }
        }
    }
}

private suspend fun ApplicationCall.receiveOptionalConfirmSelfLinkRequest(): Either<MiruError, ConfirmSelfLinkRequest> =
    either {
        val rawText = receiveText().trim()
        if (rawText.isEmpty()) {
            ConfirmSelfLinkRequest()
        } else {
            if (!request.contentType().match(ContentType.Application.Json)) {
                raise(MiruError.UnsupportedMediaType("Content-Type must be application/json"))
            }
            Either
                .catch { MiruJson.decodeFromString<ConfirmSelfLinkRequest>(rawText) }
                .mapLeft { MiruError.ValidationError("Invalid request body") }
                .bind()
        }
    }

private fun WebhookEmitter.emitSelfLinkRateLimited(
    limitType: String,
    clientIp: String,
    username: String?,
    error: MiruError.TooManyRequests,
) {
    emit(
        WebhookEvent.AuthRateLimited(
            endpoint = "self_link_start",
            limitType = limitType,
            clientIp = clientIp,
            username = username,
            retryAfterSeconds = error.retryAfterSeconds.toInt(),
            timestampMs = System.currentTimeMillis(),
        ),
    )
}
