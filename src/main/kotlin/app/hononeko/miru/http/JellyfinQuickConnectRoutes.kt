package app.hononeko.miru.http

import app.hononeko.miru.adapter.jellyfin.JellyfinQuickConnectService
import app.hononeko.miru.auth.requireAdmin
import app.hononeko.miru.leadership.LeadershipState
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
            get("/status") {
                call.respondEither(jellyfinQuickConnectService.getConnectionStatus())
            }

            leaderOnly(
                leadershipState = leadershipState,
                detail = "Jellyfin Quick Connect is temporarily unavailable while this instance is standing by " +
                    "during a rolling update; please retry shortly.",
            ) {
                post("/quick-connect") {
                    val request = call.receive<JellyfinQuickConnectStartRequest>()
                    call.respondEither(
                        jellyfinQuickConnectService.startQuickConnect(
                            rawBaseUrl = request.baseUrl,
                            rawExternalUrl = request.externalUrl,
                        ),
                    )
                }

                get("/quick-connect/{attemptId}") {
                    val attemptId = call.parameters["attemptId"].orEmpty()
                    call.respondEither(jellyfinQuickConnectService.pollQuickConnect(attemptId))
                }
            }
        }
    }
}
