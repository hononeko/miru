package app.hononeko.miru.http

import app.hononeko.miru.service.JellyfinQuickConnectService
import app.hononeko.miru.auth.requireAdmin
import app.hononeko.miru.auth.requireMiruPrincipal
import app.hononeko.miru.leadership.LeadershipState
import arrow.core.raise.either
import io.ktor.server.request.receive
import io.ktor.server.routing.Route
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
                                    ownerAccountId = principal.accountId,
                                ).bind()
                                .toResponse()
                        }
                    call.respondEither(result)
                }

                get("/quick-connect/{attemptId}") {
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
            }
        }
    }
}
