package app.hononeko.miru.adapter.http

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.DEFAULT_PORT
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import java.net.InetAddress
import java.net.URI

/**
 * Normalized `(scheme, host, port)` origin used by [ServerOriginGuard] to pin a per-server HTTP or
 * WebSocket client strictly to its configured media server (and any explicit provider allowlist).
 */
data class ServerOrigin(
    val scheme: String,
    val host: String,
    val port: Int,
) {
    fun toOriginString(): String {
        val formattedHost = if (host.contains(':')) "[$host]" else host
        val isDefaultPort =
            ((scheme == "http" || scheme == "ws") && port == HTTP_DEFAULT_PORT) ||
                ((scheme == "https" || scheme == "wss") && port == HTTPS_DEFAULT_PORT)
        return if (isDefaultPort) "$scheme://$formattedHost" else "$scheme://$formattedHost:$port"
    }

    override fun toString(): String = toOriginString()

    companion object {
        private const val HTTP_DEFAULT_PORT = 80
        private const val HTTPS_DEFAULT_PORT = 443
        private const val MAX_PORT = 65_535
        private const val ASCII_SPACE = 0x20
        private const val ASCII_DEL = 0x7F
        private val HTTP_SCHEMES = setOf("http", "https")
        private val WS_SCHEMES = setOf("ws", "wss")
        private val ALL_SCHEMES = HTTP_SCHEMES + WS_SCHEMES

        /** Parses an HTTP or HTTPS URL into a normalized [ServerOrigin], returning `null` if invalid. */
        fun fromHttpUrl(rawUrl: String): ServerOrigin? = parseUrl(rawUrl, allowedSchemes = HTTP_SCHEMES)

        /**
         * Parses an HTTP(S) base URL or WS(S) endpoint URL into its normalized WebSocket [ServerOrigin]
         * (`http` -> `ws`, `https` -> `wss`), returning `null` if invalid.
         */
        fun fromWebSocketBaseUrl(rawUrl: String): ServerOrigin? {
            val parsed = parseUrl(rawUrl, allowedSchemes = ALL_SCHEMES) ?: return null
            val wsScheme =
                when (parsed.scheme) {
                    "http", "ws" -> "ws"
                    "https", "wss" -> "wss"
                    else -> return null
                }
            return parsed.copy(scheme = wsScheme)
        }

        /** Extracts the normalized [ServerOrigin] from a Ktor [URLBuilder], rejecting userinfo or invalid hosts/ports. */
        fun fromRequestUrl(url: URLBuilder): ServerOrigin? {
            if (url.user != null || url.password != null) return null
            val scheme = url.protocol.name.lowercase()
            if (scheme !in ALL_SCHEMES) return null
            val normalizedHost = normalizeHost(url.host) ?: return null
            val port =
                when {
                    url.port in 1..MAX_PORT -> url.port
                    url.port == DEFAULT_PORT -> defaultPortFor(scheme)
                    else -> return null
                }
            return ServerOrigin(scheme = scheme, host = normalizedHost, port = port)
        }

        private fun parseUrl(
            rawUrl: String,
            allowedSchemes: Set<String>,
        ): ServerOrigin? {
            if (rawUrl.any { it.code < ASCII_SPACE || it.code == ASCII_DEL }) {
                return null
            }
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty() || trimmed.any { it.code <= ASCII_SPACE }) {
                return null
            }
            val uri = Either.catch { URI(trimmed) }.getOrNull() ?: return null
            if (uri.rawUserInfo != null || uri.rawAuthority?.contains('@') == true) {
                return null
            }
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme !in allowedSchemes) {
                return null
            }
            val normalizedHost = uri.host?.let(::normalizeHost) ?: return null
            val port =
                when {
                    uri.port == -1 -> defaultPortFor(scheme)
                    uri.port in 1..MAX_PORT -> uri.port
                    else -> return null
                }
            return ServerOrigin(scheme = scheme, host = normalizedHost, port = port)
        }

        private fun defaultPortFor(scheme: String): Int =
            when (scheme) {
                "http", "ws" -> HTTP_DEFAULT_PORT
                "https", "wss" -> HTTPS_DEFAULT_PORT
                else -> error("Unsupported scheme: $scheme")
            }

        private fun normalizeHost(rawHost: String): String? {
            val trimmed = rawHost.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.any { it.code <= ASCII_SPACE || it.code == ASCII_DEL || it in INVALID_HOST_CHARS }) {
                return null
            }
            val unbracketed =
                if (trimmed.startsWith('[') && trimmed.endsWith(']')) {
                    trimmed.substring(1, trimmed.length - 1)
                } else {
                    trimmed
                }
            if (unbracketed.isEmpty() || unbracketed.contains('[') || unbracketed.contains(']')) {
                return null
            }
            val lowered = unbracketed.lowercase()
            if (lowered.contains(':')) {
                return canonicalizeIpv6Literal(lowered)
            }
            return lowered.trimEnd('.').takeIf { it.isNotEmpty() }
        }

        private fun canonicalizeIpv6Literal(lowered: String): String? {
            if (!IPV6_LITERAL_REGEX.matches(lowered)) {
                return null
            }
            return Either.catch { InetAddress.getByName(lowered).hostAddress.lowercase() }.getOrNull()
        }

        private val INVALID_HOST_CHARS = setOf('@', '/', '\\', '?', '#')
        private val IPV6_LITERAL_REGEX = Regex("^[0-9a-f:.]+$")
    }
}

/**
 * Thrown before an outbound media server request or WebSocket handshake leaves the process when its
 * target URL violates the client's pinned [ServerOrigin] allowlist.
 */
class ServerOriginViolationException(
    val targetOrigin: String?,
    val allowedOrigins: Set<ServerOrigin>,
    message: String,
) : IllegalStateException(message)

/** Configuration for [ServerOriginGuard]. An empty [allowedOrigins] set fails closed on all requests. */
class ServerOriginGuardConfig {
    var allowedOrigins: Set<ServerOrigin> = emptySet()
    var allowCookies: Boolean = false
}

/**
 * Ktor client plugin that pins every outbound request on a per-server [io.ktor.client.HttpClient]
 * to its configured [ServerOrigin] allowlist and strips `Cookie` headers so credentials or session
 * state can never cross server boundaries on a shared [io.ktor.client.engine.HttpClientEngine].
 */
val ServerOriginGuard =
    createClientPlugin("ServerOriginGuard", ::ServerOriginGuardConfig) {
        val allowed = pluginConfig.allowedOrigins.toSet()
        val allowCookies = pluginConfig.allowCookies

        fun enforce(request: HttpRequestBuilder) {
            if (!allowCookies) {
                request.headers.remove(HttpHeaders.Cookie)
            }
            val target = ServerOrigin.fromRequestUrl(request.url)
            if (target == null || target !in allowed) {
                throw originViolation(target, allowed)
            }
        }

        onRequest { request, _ ->
            enforce(request)
        }

        on(Send) { request ->
            enforce(request)
            proceed(request)
        }
    }

/**
 * Validates that [rawUrl] resolves to one of [allowedOrigins] BEFORE credentials are attached to an
 * outbound HTTP request, returning the validated URL inside [Either.Right] or a
 * [ServerOriginViolationException] inside [Either.Left].
 */
internal fun requireAllowedHttpOrigin(
    rawUrl: String,
    allowedOrigins: Set<ServerOrigin>,
): Either<ServerOriginViolationException, String> {
    val target = ServerOrigin.fromHttpUrl(rawUrl)
    return if (target != null && target in allowedOrigins) {
        rawUrl.right()
    } else {
        originViolation(target, allowedOrigins).left()
    }
}

/**
 * Validates that [rawUrl] resolves to one of [allowedOrigins] BEFORE credentials are attached,
 * returning the validated URL inside [Either.Right] or a sanitized [MiruError.UpstreamUnavailable]
 * (with `cause = null`) inside [Either.Left].
 */
internal fun ensureHttpOriginAllowed(
    rawUrl: String,
    allowedOrigins: Set<ServerOrigin>,
    provider: String,
    operation: String? = null,
    sanitizeMessage: (String?) -> String = { it.orEmpty() },
): Either<MiruError.UpstreamUnavailable, String> =
    requireAllowedHttpOrigin(rawUrl, allowedOrigins).mapLeft { violation ->
        val prefix = if (!operation.isNullOrBlank()) "$provider request blocked during $operation: " else ""
        MiruError.UpstreamUnavailable(
            provider = provider,
            message = "$prefix${sanitizeMessage(violation.message)}",
            cause = null,
        )
    }

/**
 * Validates that a WebSocket URL [rawWsUrl] resolves strictly to [allowedOrigin] BEFORE opening a
 * socket or attaching auth headers. Throws [ServerOriginViolationException] on mismatch or invalid URL.
 */
internal fun ensureWebSocketOriginAllowed(
    rawWsUrl: String,
    allowedOrigin: ServerOrigin?,
) {
    val allowed = setOfNotNull(allowedOrigin)
    val target = ServerOrigin.fromWebSocketBaseUrl(rawWsUrl)
    if (target == null || target !in allowed) {
        throw originViolation(target, allowed)
    }
}

/** Builds the pinned WebSocket origin allowlist from a server's HTTP(S) base URL. */
internal fun webSocketAllowedOrigins(baseUrl: String): Set<ServerOrigin> =
    setOfNotNull(ServerOrigin.fromWebSocketBaseUrl(baseUrl))

private fun originViolation(
    target: ServerOrigin?,
    allowed: Set<ServerOrigin>,
): ServerOriginViolationException {
    val allowedSummary =
        if (allowed.isEmpty()) "<none>" else allowed.joinToString(", ") { it.toOriginString() }
    val targetSummary = target?.toOriginString() ?: "<invalid>"
    return ServerOriginViolationException(
        targetOrigin = target?.toOriginString(),
        allowedOrigins = allowed,
        message = "Blocked outbound media server request to unexpected origin '$targetSummary' (allowed: $allowedSummary)",
    )
}
