package app.hononeko.miru.http

import app.hononeko.miru.http.auth.inboundWebhookApi
import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.http.auth.requireVerifiedInboundWebhook
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.service.InboundWebhookRateLimiter
import app.hononeko.miru.service.InboundWebhookReceiptOutcome
import app.hononeko.miru.service.InboundWebhookService
import arrow.core.raise.either
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route

private const val INBOUND_WEBHOOKS_LEADER_ONLY_DETAIL =
    "Inbound webhook endpoint changes are temporarily unavailable while this instance is standing by " +
        "during a rolling update; please retry shortly."

fun Route.inboundWebhookRoutes(
    inboundWebhookService: InboundWebhookService,
    rateLimiter: InboundWebhookRateLimiter = InboundWebhookRateLimiter(),
    trustProxyHeaders: Boolean = false,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    // Publicly reachable authenticated ingress endpoint (followerSafe + dedicated verifier plugin).
    route("/api/v1/webhooks/inbound/{endpointId}") {
        inboundWebhookApi(
            inboundWebhookService = inboundWebhookService,
            rateLimiter = rateLimiter,
            trustProxyHeaders = trustProxyHeaders,
            maxBodyBytes = InboundWebhookService.MAX_RAW_BODY_BYTES,
        ) {
            followerSafe {
                routeBodyLimit(maxBytes = Long.MAX_VALUE) {
                    post {
                        val result =
                            either {
                                val verified = call.requireVerifiedInboundWebhook().bind()
                                inboundWebhookService.processVerified(verified).bind()
                            }
                        result.fold(
                            ifLeft = { error -> call.respondError(error) },
                            ifRight = { processed ->
                                val status =
                                    if (processed.outcome == InboundWebhookReceiptOutcome.TEST_PING) {
                                        HttpStatusCode.OK
                                    } else {
                                        HttpStatusCode.Accepted
                                    }
                                call.respond(status, processed.toResponse())
                            },
                        )
                    }
                }
            }
        }
    }

    // Admin CRUD routes for inbound webhook endpoints.
    requireAdmin {
        route("/api/v1/admin/webhooks/inbound") {
            get {
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        inboundWebhookService.listEndpoints(principal).bind().toResponse()
                    }
                call.respondEither(result)
            }

            leaderOnly(
                leadershipState = leadershipState,
                detail = INBOUND_WEBHOOKS_LEADER_ONLY_DETAIL,
            ) {
                post {
                    val request = call.receive<CreateInboundWebhookEndpointRequest>()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            inboundWebhookService.createEndpoint(principal, request.toCommand()).bind().toResponse()
                        }
                    call.respondEither(result, successStatus = HttpStatusCode.Created)
                }

                patch("/{id}") {
                    val id = call.parameters["id"].orEmpty()
                    val request = call.receive<UpdateInboundWebhookEndpointRequest>()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            inboundWebhookService.updateEndpoint(principal, id, request.toCommand()).bind().toDto()
                        }
                    call.respondEither(result)
                }

                post("/{id}/rotate-secret") {
                    val id = call.parameters["id"].orEmpty()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            inboundWebhookService.rotateSecret(principal, id).bind().toResponse()
                        }
                    call.respondEither(result)
                }

                delete("/{id}") {
                    val id = call.parameters["id"].orEmpty()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            inboundWebhookService.deleteEndpoint(principal, id).bind()
                        }
                    result.fold(
                        ifLeft = { error -> call.respondError(error) },
                        ifRight = { call.respond(HttpStatusCode.NoContent) },
                    )
                }
            }
        }
    }
}
