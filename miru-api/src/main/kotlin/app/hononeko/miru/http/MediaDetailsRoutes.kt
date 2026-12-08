package app.hononeko.miru.http

import app.hononeko.miru.auth.requireAuth
import app.hononeko.miru.auth.requireMiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.service.MediaDetailsService
import arrow.core.raise.either
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route

fun Route.mediaDetailsRoutes(mediaDetailsService: MediaDetailsService) {
    requireAuth {
        route("/api/v1/media") {
            get("/{ratingKey}") {
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        val ratingKey = call.parameters["ratingKey"].orEmpty()
                        val serverId = call.request.queryParameters["serverId"]
                        val archived = parseArchivedParam(call.request.queryParameters["archived"]).bind()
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

private fun parseArchivedParam(raw: String?) =
    either {
        when (raw?.trim()?.lowercase()) {
            null, "", "false" -> false
            "true" -> true
            else ->
                raise(
                    MiruError.ValidationError(
                        message = "Invalid archived parameter",
                        fieldErrors = mapOf("archived" to "Must be true or false"),
                    ),
                )
        }
    }
