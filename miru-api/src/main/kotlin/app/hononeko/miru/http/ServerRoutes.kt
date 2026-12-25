package app.hononeko.miru.http

import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireAuth
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.persistence.model.ExternalUrlUpdate
import app.hononeko.miru.persistence.model.NameUpdate
import app.hononeko.miru.persistence.model.SlugUpdate
import app.hononeko.miru.service.LibraryExclusionService
import app.hononeko.miru.service.MediaServerManagementService
import app.hononeko.miru.service.MediaServerOnboardingService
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
import io.ktor.server.routing.put
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

fun Route.serverRoutes(
    mediaServerStatusService: MediaServerStatusService,
    mediaServerManagementService: MediaServerManagementService? = null,
    mediaServerOnboardingService: MediaServerOnboardingService? = null,
    libraryExclusionService: LibraryExclusionService? = null,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    requireAuth {
        get("/api/v1/servers") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val result =
                either {
                    val principal = call.requireMiruPrincipal().bind()
                    mediaServerStatusService.listPublicServersFor(principal).bind().toResponse()
                }
            call.respondEither(result)
        }
    }

    requireAdmin {
        get("/api/v1/admin/servers") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondEither(Either.Right(mediaServerStatusService.listAdminServers().toResponse()))
        }

        leaderOnly(
            leadershipState = leadershipState,
            detail = "Connecting a media server is temporarily unavailable while this instance is standing by " +
                "during a rolling update; please retry shortly.",
        ) {
            post("/api/v1/admin/servers/probe") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val service =
                    mediaServerOnboardingService
                        ?: return@post call.respondError(MiruError.InternalError("Server onboarding service is not configured"))
                val request = call.receive<ProbeMediaServerRequest>()
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        service.probeServer(principal, request.toCommand()).bind().toResponse()
                    }
                call.respondEither(result)
            }

            post("/api/v1/admin/servers/connect") {
                val service =
                    mediaServerOnboardingService
                        ?: return@post call.respondError(MiruError.InternalError("Server onboarding service is not configured"))
                val request = call.receive<ConnectMediaServerRequest>()
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        service.connectServer(principal, request.toCommand()).bind().toResponse()
                    }
                call.respondEither(result)
            }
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
                        service.disconnectServer(principal, call.parameters["id"].orEmpty()).bind().toResponse()
                    }
                call.respondEither(result)
            }
        }

        leaderOnly(
            leadershipState = leadershipState,
            detail = "Removing a media server is temporarily unavailable while this instance is standing by " +
                "during a rolling update; please retry shortly.",
        ) {
            delete("/api/v1/admin/servers/{id}") {
                val service =
                    mediaServerManagementService
                        ?: return@delete call.respondError(MiruError.InternalError("Server management service is not configured"))
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        service.removeServer(principal, call.parameters["id"].orEmpty()).bind().toResponse()
                    }
                call.respondEither(result)
            }
        }

        leaderOnly(
            leadershipState = leadershipState,
            detail = "Updating a media server is temporarily unavailable while this instance is standing by " +
                "during a rolling update; please retry shortly.",
        ) {
            patch("/api/v1/admin/servers/{id}") {
                val service =
                    mediaServerManagementService
                        ?: return@patch call.respondError(MiruError.InternalError("Server management service is not configured"))
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        val body = call.receive<JsonObject>()
                        val patch = parseServerPatch(body).bind()
                        service
                            .updateServer(
                                principal = principal,
                                serverId = call.parameters["id"].orEmpty(),
                                externalUrl = patch.externalUrl,
                                slug = patch.slug,
                                name = patch.name,
                            ).bind()
                            .toDto()
                    }
                call.respondEither(result)
            }
        }

        registerAdminServerLibraryRoutes(
            libraryExclusionService = libraryExclusionService,
            leadershipState = leadershipState,
        )
    }
}

private fun Route.registerAdminServerLibraryRoutes(
    libraryExclusionService: LibraryExclusionService?,
    leadershipState: LeadershipState,
) {
    get("/api/v1/admin/servers/{id}/libraries") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val service =
            libraryExclusionService
                ?: return@get call.respondError(MiruError.InternalError("Library exclusion service is not configured"))
        val result =
            either {
                call.requireMiruPrincipal().map {}.bind()
                service.listServerLibraries(call.parameters["id"].orEmpty()).bind().toResponse()
            }
        call.respondEither(result)
    }

    leaderOnly(
        leadershipState = leadershipState,
        detail = "Updating excluded libraries is temporarily unavailable while this instance is standing by " +
            "during a rolling update; please retry shortly.",
    ) {
        put("/api/v1/admin/servers/{id}/excluded-libraries") {
            val service =
                libraryExclusionService
                    ?: return@put call.respondError(MiruError.InternalError("Library exclusion service is not configured"))
            val request = call.receive<UpdateExcludedLibrariesRequest>()
            val result =
                either {
                    val principal = call.requireMiruPrincipal().bind()
                    service
                        .replaceExcludedLibraries(
                            principal = principal,
                            serverId = call.parameters["id"].orEmpty(),
                            excludedSectionKeys = request.excludedSectionKeys.toSet(),
                        ).bind()
                        .toResponse()
                }
            call.respondEither(result)
        }
    }
}

private data class ServerPatchRequest(
    val externalUrl: ExternalUrlUpdate,
    val slug: SlugUpdate,
    val name: NameUpdate,
)

private fun parseServerPatch(body: JsonObject): Either<MiruError.ValidationError, ServerPatchRequest> =
    either {
        val externalUrl =
            if ("externalUrl" !in body) {
                ExternalUrlUpdate.Unchanged
            } else {
                when (val elem = body["externalUrl"]) {
                    null, JsonNull -> ExternalUrlUpdate.Set(null)
                    is JsonPrimitive if elem.isString -> ExternalUrlUpdate.Set(elem.content)
                    else ->
                        raise(
                            MiruError.ValidationError(
                                message = "Invalid external URL: must be a string or null",
                                fieldErrors = mapOf("externalUrl" to "must be a string or null"),
                            ),
                        )
                }
            }

        val slug =
            if ("slug" !in body) {
                SlugUpdate.Unchanged
            } else {
                when (val elem = body["slug"]) {
                    null, JsonNull ->
                        raise(
                            MiruError.ValidationError(
                                message = "Invalid slug: must not be empty",
                                fieldErrors = mapOf("slug" to "must not be empty"),
                            ),
                        )

                    is JsonPrimitive if elem.isString -> SlugUpdate.Set(elem.content)
                    else ->
                        raise(
                            MiruError.ValidationError(
                                message = "Invalid slug: must be a string",
                                fieldErrors = mapOf("slug" to "must be a string"),
                            ),
                        )
                }
            }

        val name =
            if ("name" !in body) {
                NameUpdate.Unchanged
            } else {
                when (val elem = body["name"]) {
                    null, JsonNull ->
                        raise(
                            MiruError.ValidationError(
                                message = "Invalid server name: must not be empty",
                                fieldErrors = mapOf("name" to "must not be empty"),
                            ),
                        )

                    is JsonPrimitive if elem.isString -> NameUpdate.Set(elem.content)
                    else ->
                        raise(
                            MiruError.ValidationError(
                                message = "Invalid server name: must be a string",
                                fieldErrors = mapOf("name" to "must be a string"),
                            ),
                        )
                }
            }

        ServerPatchRequest(externalUrl = externalUrl, slug = slug, name = name)
    }
