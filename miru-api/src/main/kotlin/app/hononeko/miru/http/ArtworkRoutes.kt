package app.hononeko.miru.http

import app.hononeko.miru.artwork.ArtworkKind
import app.hononeko.miru.artwork.ArtworkProxy
import app.hononeko.miru.artwork.CachedArtwork
import app.hononeko.miru.artwork.ImageOutputFormat
import app.hononeko.miru.http.auth.requireAuth
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.getOrElse
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route

const val ARTWORK_CACHE_CONTROL_IMMUTABLE = "private, max-age=2592000, immutable"
const val ARTWORK_CACHE_CONTROL_UNVERSIONED = "private, max-age=86400, stale-while-revalidate=604800"
internal val ARTWORK_VERSION_QUERY_REGEX = Regex("^[A-Za-z0-9_-]{1,32}$")

fun Route.artworkRoutes(artworkProxyService: ArtworkProxy) {
    requireAuth {
        route("/api/v1") {
            get("/media/{ratingKey}/thumb") {
                call.handleMediaArtwork(artworkProxyService, ArtworkKind.THUMB)
            }

            get("/media/{ratingKey}/art") {
                call.handleMediaArtwork(artworkProxyService, ArtworkKind.ART)
            }

            get("/users/{id}/avatar") {
                val userId = call.parameters["id"].orEmpty()
                val version = call.request.queryParameters["v"]?.trim()?.takeIf { it.isNotEmpty() }
                val preferredFormat = ImageOutputFormat.negotiate(call.request.headers[HttpHeaders.Accept])
                val result: Either<MiruError, CachedArtwork> =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        if (version != null) {
                            ensure(ARTWORK_VERSION_QUERY_REGEX.matches(version)) {
                                MiruError.ValidationError(
                                    message = "Invalid artwork version parameter",
                                    fieldErrors = mapOf("v" to "must match ^[A-Za-z0-9_-]{1,32}$"),
                                )
                            }
                        }
                        artworkProxyService
                            .getUserAvatar(
                                principal = principal,
                                userId = userId,
                                preferredFormat = preferredFormat,
                            ).bind()
                    }
                call.respondArtworkEither(result, versioned = version != null)
            }
        }
    }
}

private suspend fun ApplicationCall.handleMediaArtwork(
    artworkProxyService: ArtworkProxy,
    kind: ArtworkKind,
) {
    val ratingKey = parameters["ratingKey"].orEmpty()
    val widthRaw = request.queryParameters["w"]
    val heightRaw = request.queryParameters["h"]
    val serverId = request.queryParameters["serverId"]
    val version = request.queryParameters["v"]?.trim()?.takeIf { it.isNotEmpty() }
    val preferredFormat = ImageOutputFormat.negotiate(request.headers[HttpHeaders.Accept])

    val result: Either<MiruError, CachedArtwork> =
        either {
            val principal = requireMiruPrincipal().bind()
            val (width, height) = parseDimensions(widthRaw = widthRaw, heightRaw = heightRaw).bind()
            artworkProxyService
                .getMediaArtwork(
                    principal = principal,
                    ratingKey = ratingKey,
                    kind = kind,
                    width = width,
                    height = height,
                    serverId = serverId,
                    preferredFormat = preferredFormat,
                    version = version,
                ).bind()
        }
    respondArtworkEither(result, versioned = version != null)
}

private fun parseDimensions(
    widthRaw: String?,
    heightRaw: String?,
): Either<MiruError.ValidationError, Pair<Int?, Int?>> =
    either {
        val errors = linkedMapOf<String, String>()
        val width =
            if (widthRaw != null) {
                widthRaw.toIntOrNull().also { parsed ->
                    if (parsed == null) errors["w"] = "must be a valid integer"
                }
            } else {
                null
            }
        val height =
            if (heightRaw != null) {
                heightRaw.toIntOrNull().also { parsed ->
                    if (parsed == null) errors["h"] = "must be a valid integer"
                }
            } else {
                null
            }
        ensure(errors.isEmpty()) {
            MiruError.ValidationError(
                message = "Invalid artwork dimensions",
                fieldErrors = errors,
            )
        }
        width to height
    }

internal fun parseOptionalArtworkWidth(widthRaw: String?): Either<MiruError.ValidationError, Int?> =
    either {
        if (widthRaw == null) return@either null
        widthRaw.toIntOrNull()
            ?: raise(
                MiruError.ValidationError(
                    message = "Invalid artwork dimensions",
                    fieldErrors = mapOf("w" to "must be a valid integer"),
                ),
            )
    }

internal suspend fun ApplicationCall.respondArtworkEither(
    result: Either<MiruError, CachedArtwork>,
    versioned: Boolean = false,
) {
    result.fold(
        ifLeft = { error -> respondError(error) },
        ifRight = { cached ->
            val cacheControl =
                if (versioned) ARTWORK_CACHE_CONTROL_IMMUTABLE else ARTWORK_CACHE_CONTROL_UNVERSIONED
            response.header(HttpHeaders.ETag, cached.etag)
            response.header(HttpHeaders.CacheControl, cacheControl)
            response.header(HttpHeaders.Vary, HttpHeaders.Accept)

            val ifNoneMatch = request.headers[HttpHeaders.IfNoneMatch]
            if (ArtworkProxy.matchesIfNoneMatch(ifNoneMatch, cached.etag)) {
                respond(HttpStatusCode.NotModified)
            } else {
                val isSafeRaster = ArtworkProxy.isSafeRasterImageContentType(cached.contentType)
                val parsedContentType =
                    if (isSafeRaster) {
                        Either
                            .catch { ContentType.parse(cached.contentType) }
                            .getOrElse { ContentType.Application.OctetStream }
                    } else {
                        ContentType.Application.OctetStream
                    }
                if (!isSafeRaster) {
                    response.header(HttpHeaders.ContentDisposition, "attachment")
                }
                respondBytes(
                    bytes = cached.bytes,
                    contentType = parsedContentType,
                    status = HttpStatusCode.OK,
                )
            }
        },
    )
}
