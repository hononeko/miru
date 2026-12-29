package app.hononeko.miru.http

import app.hononeko.miru.http.auth.requireAuth
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.service.MediaDetailsService
import arrow.core.raise.either
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route

fun Route.mediaDetailsRoutes(mediaDetailsService: MediaDetailsService) {
    requireAuth {
        route("/api/v1/media") {
            get("/resolve") {
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        val qp = call.request.queryParameters
                        mediaDetailsService
                            .resolveMediaByGuid(
                                principal = principal,
                                guidRaw = qp["guid"],
                                mediaTypeRaw = qp["mediaType"],
                                serverId = qp["serverId"],
                            ).bind()
                            .toResponse()
                    }
                call.respondEither(result)
            }

            get("/{ratingKey}/children") {
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        val ratingKey = call.parameters["ratingKey"].orEmpty()
                        val qp = call.request.queryParameters
                        val allLeaves =
                            parseBooleanQueryParam(
                                params = qp,
                                name = "allLeaves",
                                defaultValue = false,
                                message = "Invalid allLeaves parameter",
                                fieldError = "Must be true or false",
                            ).bind()
                        mediaDetailsService
                            .getMediaChildren(
                                principal = principal,
                                ratingKey = ratingKey,
                                serverId = qp["serverId"],
                                allLeaves = allLeaves,
                            ).bind()
                            .toResponse()
                    }
                call.respondEither(result)
            }

            get("/{ratingKey}/stats") {
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        val ratingKey = call.parameters["ratingKey"].orEmpty()
                        val qp = call.request.queryParameters
                        mediaDetailsService
                            .getMediaStats(
                                principal = principal,
                                ratingKey = ratingKey,
                                serverId = qp["serverId"],
                                daysRaw = qp["days"],
                            ).bind()
                            .toResponse()
                    }
                call.respondEither(result)
            }

            get("/{ratingKey}") {
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        val ratingKey = call.parameters["ratingKey"].orEmpty()
                        val serverId = call.request.queryParameters["serverId"]
                        val archived =
                            parseBooleanQueryParam(
                                params = call.request.queryParameters,
                                name = "archived",
                                defaultValue = false,
                                message = "Invalid archived parameter",
                                fieldError = "Must be true or false",
                            ).bind()
                        mediaDetailsService
                            .getMediaDetails(
                                principal = principal,
                                ratingKey = ratingKey,
                                serverId = serverId,
                                archivedOnly = archived,
                            ).bind()
                            .toResponse()
                    }
                call.respondEither(result)
            }
        }
    }
}
