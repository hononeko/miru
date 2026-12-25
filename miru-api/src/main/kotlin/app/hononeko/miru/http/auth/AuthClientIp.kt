package app.hononeko.miru.http.auth

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall

private const val UNKNOWN_CLIENT_IP = "unknown"

/**
 * Extracts the client IP address for auth rate limiting.
 *
 * When [trustProxyHeaders] is enabled (single trusted reverse proxy), reads all `X-Forwarded-For`
 * header values and takes the rightmost non-empty entry added by that trusted proxy so clients
 * cannot spoof earlier entries or split headers, falling back to `X-Real-IP` and then peer address.
 */
fun resolveAuthClientIp(
    call: ApplicationCall,
    trustProxyHeaders: Boolean,
): String {
    if (trustProxyHeaders) {
        val rightmostForwarded =
            call.request.headers
                .getAll(HttpHeaders.XForwardedFor)
                .orEmpty()
                .asSequence()
                .flatMap { it.split(',').asSequence() }
                .map { it.trim() }
                .lastOrNull { it.isNotEmpty() }
        if (!rightmostForwarded.isNullOrEmpty()) {
            return rightmostForwarded
        }

        val xRealIp =
            call.request.headers
                .getAll("X-Real-IP")
                .orEmpty()
                .asSequence()
                .flatMap { it.split(',').asSequence() }
                .map { it.trim() }
                .lastOrNull { it.isNotEmpty() }
        if (xRealIp != null) {
            return xRealIp
        }
    }
    return call.request.local.remoteAddress.trim().ifEmpty { UNKNOWN_CLIENT_IP }
}
