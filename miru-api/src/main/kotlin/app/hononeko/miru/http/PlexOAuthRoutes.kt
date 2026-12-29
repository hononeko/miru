package app.hononeko.miru.http

import app.hononeko.miru.service.PlexOAuthService
import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.leadership.LeadershipState
import arrow.core.raise.either
import io.ktor.http.HttpHeaders
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

fun Route.plexOAuthRoutes(
    plexOAuthService: PlexOAuthService,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    requireAdmin {
        route("/api/v1/admin/plex") {
            leaderOnly(
                leadershipState = leadershipState,
                detail = "Plex OAuth is temporarily unavailable while this instance is standing by " +
                    "during a rolling update; please retry shortly.",
            ) {
                post("/oauth/start") {
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            plexOAuthService.startOAuth(ownerAccountId = principal.accountId).bind().toResponse()
                        }
                    call.respondEither(result)
                }

                get("/oauth/poll/{pinId}") {
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            val pinId = parsePositiveLongParam(call.parameters["pinId"], "pinId").bind()
                            plexOAuthService.pollOAuth(pinId = pinId, ownerAccountId = principal.accountId).bind().toResponse()
                        }
                    call.respondEither(result)
                }

                get("/oauth/servers") {
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            val pinId = parsePositiveLongParam(call.request.queryParameters["pinId"], "pinId").bind()
                            plexOAuthService.discoverServers(pinId = pinId, ownerAccountId = principal.accountId).bind().toResponse()
                        }
                    call.respondEither(result)
                }

                post("/oauth/libraries") {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    val request = call.receive<PlexProbeLibrariesRequest>()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            plexOAuthService
                                .probeServerLibraries(
                                    pinId = request.pinId,
                                    machineId = request.machineId,
                                    connectionUri = request.connectionUri,
                                    externalUrl = request.externalUrl,
                                    slug = request.slug,
                                    ownerAccountId = principal.accountId,
                                ).bind()
                                .toResponse()
                        }
                    call.respondEither(result)
                }

                post("/oauth/select") {
                    val request = call.receive<PlexSelectServerRequest>()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            plexOAuthService
                                .selectServer(
                                    pinId = request.pinId,
                                    machineId = request.machineId,
                                    connectionUri = request.connectionUri,
                                    externalUrl = request.externalUrl,
                                    slug = request.slug,
                                    excludedSectionKeys = request.excludedSectionKeys,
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
