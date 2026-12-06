package app.hononeko.miru.http

import app.hononeko.miru.auth.requireAdmin
import app.hononeko.miru.auth.requireAuth
import app.hononeko.miru.auth.requireMiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.service.MediaServerManagementService
import app.hononeko.miru.service.MediaServerStatusService
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.http.HttpHeaders
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post

fun Route.serverRoutes(
    mediaServerStatusService: MediaServerStatusService,
    mediaServerManagementService: MediaServerManagementService? = null,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    requireAuth {
        get("/api/v1/servers") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val result =
                either {
                    val principal = call.requireMiruPrincipal().bind()
                    mediaServerStatusService.listPublicServersFor(principal).bind()
                }
            call.respondEither(result)
        }
    }

    requireAdmin {
        get("/api/v1/admin/servers") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondEither(Either.Right(mediaServerStatusService.listAdminServers()))
        }

        leaderOnly(
            leadershipState = leadershipState,
            detail = "Server disconnect is temporarily unavailable while this instance is standing by " +
                "during a rolling update; please retry shortly.",
        ) {
            post("/api/v1/admin/servers/{id}/disconnect") {
                val service =
                    mediaServerManagementService
                        ?: return@post call.respondError(MiruError.InternalError("Server management service is not configured"))
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        service.disconnectServer(principal, call.parameters["id"].orEmpty()).bind()
                    }
                call.respondEither(result)
            }
        }

        delete("/api/v1/admin/servers/{id}") {
            val service =
                mediaServerManagementService
                    ?: return@delete call.respondError(MiruError.InternalError("Server management service is not configured"))
            val result =
                either {
                    val principal = call.requireMiruPrincipal().bind()
                    service.removeServer(principal, call.parameters["id"].orEmpty()).bind()
                }
            call.respondEither(result)
        }

        patch("/api/v1/admin/servers/{id}") {
            val service =
                mediaServerManagementService
                    ?: return@patch call.respondError(MiruError.InternalError("Server management service is not configured"))
            val result =
                either {
                    val principal = call.requireMiruPrincipal().bind()
                    val request = call.receive<UpdateMediaServerRequest>()
                    service.updateExternalUrl(principal, call.parameters["id"].orEmpty(), request.externalUrl).bind()
                }
            call.respondEither(result)
        }
    }
}
