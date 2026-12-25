package app.hononeko.miru.http

import app.hononeko.miru.service.JellyfinQuickConnectService
import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.leadership.LeadershipState
import arrow.core.raise.either
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

fun Route.jellyfinQuickConnectRoutes(
    jellyfinQuickConnectService: JellyfinQuickConnectService,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    requireAdmin {
        route("/api/v1/admin/jellyfin") {
            leaderOnly(
                leadershipState = leadershipState,
                detail = "Jellyfin Quick Connect is temporarily unavailable while this instance is standing by " +
                    "during a rolling update; please retry shortly.",
            ) {
                post("/quick-connect") {
                    val request = call.receive<JellyfinQuickConnectStartRequest>()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            jellyfinQuickConnectService
                                .startQuickConnect(
                                    rawBaseUrl = request.baseUrl,
                                    rawExternalUrl = request.externalUrl,
                                    rawSlug = request.slug,
                                    deferSave = request.deferSave,
                                    ownerAccountId = principal.accountId,
                                ).bind()
                                .toResponse()
                        }
                    call.respondEither(result)
                }

                get("/quick-connect/{attemptId}") {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    val attemptId = call.parameters["attemptId"].orEmpty()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            jellyfinQuickConnectService
                                .pollQuickConnect(
                                    attemptId = attemptId,
                                    ownerAccountId = principal.accountId,
                                ).bind()
                                .toResponse()
                        }
                    call.respondEither(result)
                }

                post("/quick-connect/{attemptId}/libraries") {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    val attemptId = call.parameters["attemptId"].orEmpty()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            jellyfinQuickConnectService
                                .probeLibraries(
                                    attemptId = attemptId,
                                    ownerAccountId = principal.accountId,
                                ).bind()
                                .toResponse()
                        }
                    call.respondEither(result)
                }

                post("/quick-connect/{attemptId}/complete") {
                    val attemptId = call.parameters["attemptId"].orEmpty()
                    val request = call.receive<JellyfinQuickConnectCompleteRequest?>()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            jellyfinQuickConnectService
                                .completeQuickConnect(
                                    attemptId = attemptId,
                                    excludedSectionKeys = request?.excludedSectionKeys,
                                    ownerAccountId = principal.accountId,
                                ).bind()
                                .toResponse()
                        }
                    call.respondEither(result)
                }

                delete("/quick-connect/{attemptId}") {
                    val attemptId = call.parameters["attemptId"].orEmpty()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            jellyfinQuickConnectService
                                .cancelQuickConnect(
                                    attemptId = attemptId,
                                    ownerAccountId = principal.accountId,
                                ).bind()
                        }
                    result.fold(
                        ifLeft = { err -> call.respondError(err) },
                        ifRight = { call.respond(HttpStatusCode.NoContent) },
                    )
                }
            }
        }
    }
}
