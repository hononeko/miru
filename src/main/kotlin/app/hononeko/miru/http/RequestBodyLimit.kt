package app.hononeko.miru.http

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.TautulliImportJobManager
import io.ktor.http.HttpMethod
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.request.contentLength
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path

private const val TAUTULLI_IMPORT_PATH = "/api/v1/admin/imports/tautulli"
private const val TAUTULLI_UPLOADS_PREFIX = "/api/v1/admin/imports/tautulli/uploads/"
private const val TAUTULLI_CHUNK_OVERHEAD_BYTES = 64L * 1024L
private const val TAUTULLI_CHUNK_PATH_PARTS = 3
private const val SELF_AVATAR_PATH = "/api/v1/auth/me/avatar"
private const val ADMIN_ACCOUNTS_PREFIX = "/api/v1/admin/accounts/"
private const val AVATAR_SUFFIX = "/avatar"

/**
 * Enforces bounded request bodies across all routes: [jsonMaxBodyBytes] by default, the Tautulli
 * multipart ceiling on `/api/v1/admin/imports/tautulli`, and `Long.MAX_VALUE` on avatar PUT routes
 * so [receiveBoundedAvatarBytes] preserves its 512 KiB `413 Payload Too Large` + `errors.avatar` contract.
 */
internal fun Application.installRequestBodyLimit(
    jsonMaxBodyBytes: Long,
    tautulliMaxUploadBytes: Long,
) {
    install(RequestBodyLimit) {
        bodyLimit { call ->
            resolveRequestBodyLimitBytes(
                call = call,
                jsonMaxBodyBytes = jsonMaxBodyBytes,
                tautulliMaxUploadBytes = tautulliMaxUploadBytes,
            )
        }
    }
}

/** Resolves the effective `RequestBodyLimit` byte cap for [call]. */
internal fun resolveRequestBodyLimitBytes(
    call: ApplicationCall,
    jsonMaxBodyBytes: Long,
    tautulliMaxUploadBytes: Long,
): Long {
    val method = call.request.httpMethod
    val path = call.request.path()
    return when {
        isTautulliImportRequest(method, path) -> tautulliMaxUploadBytes + MULTIPART_OVERHEAD_BYTES
        isTautulliChunkUploadRequest(method, path) ->
            TautulliImportJobManager.MAX_CHUNK_BYTES + TAUTULLI_CHUNK_OVERHEAD_BYTES
        isAvatarUploadRequest(method, path) -> Long.MAX_VALUE
        else -> jsonMaxBodyBytes
    }
}

/** Builds the RFC 7807 `413 Payload Too Large` domain error for [call] when [RequestBodyLimit] trips. */
internal fun payloadTooLargeErrorForCall(
    call: ApplicationCall,
    jsonMaxBodyBytes: Long,
    tautulliMaxUploadBytes: Long,
): MiruError.PayloadTooLarge {
    if (isTautulliImportRequest(call.request.httpMethod, call.request.path())) {
        return tautulliUploadTooLarge(tautulliMaxUploadBytes, receivedBytes = call.request.contentLength())
    }
    val effectiveLimit =
        resolveRequestBodyLimitBytes(
            call = call,
            jsonMaxBodyBytes = jsonMaxBodyBytes,
            tautulliMaxUploadBytes = tautulliMaxUploadBytes,
        )
    return MiruError.PayloadTooLarge(
        maxBytes = effectiveLimit,
        message = "Request body exceeds maximum allowed size of ${formatBinarySize(effectiveLimit)}",
    )
}

/**
 * Walks [cause] because Ktor's `ContentNegotiation` wraps streaming `PayloadTooLargeException`s
 * inside `BadRequestException` when reading chunked JSON bodies without `Content-Length`.
 */
internal fun findPayloadTooLargeCause(cause: Throwable): PayloadTooLargeException? =
    generateSequence(cause) { it.cause }
        .filterIsInstance<PayloadTooLargeException>()
        .firstOrNull()

private fun isTautulliImportRequest(
    method: HttpMethod,
    path: String,
): Boolean = method == HttpMethod.Post && path == TAUTULLI_IMPORT_PATH

private fun isTautulliChunkUploadRequest(
    method: HttpMethod,
    path: String,
): Boolean {
    if (method != HttpMethod.Put || !path.startsWith(TAUTULLI_UPLOADS_PREFIX)) return false
    val parts = path.removePrefix(TAUTULLI_UPLOADS_PREFIX).split('/')
    return parts.size == TAUTULLI_CHUNK_PATH_PARTS &&
        parts[0].isNotEmpty() &&
        parts[1] == "chunks" &&
        parts[2].isNotEmpty()
}

private fun isAvatarUploadRequest(
    method: HttpMethod,
    path: String,
): Boolean {
    if (method != HttpMethod.Put) return false
    if (path == SELF_AVATAR_PATH) return true
    if (path.length <= ADMIN_ACCOUNTS_PREFIX.length + AVATAR_SUFFIX.length ||
        !path.startsWith(ADMIN_ACCOUNTS_PREFIX) ||
        !path.endsWith(AVATAR_SUFFIX)
    ) {
        return false
    }
    val accountId = path.substring(ADMIN_ACCOUNTS_PREFIX.length, path.length - AVATAR_SUFFIX.length)
    return '/' !in accountId
}
