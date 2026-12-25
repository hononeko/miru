package app.hononeko.miru.webhook

import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.domain.OutboundIpPolicy
import app.hononeko.miru.domain.OutboundUrlSafety
import app.hononeko.miru.domain.UrlRedactor
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.net.InetAddress
import java.net.URI
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private const val HTTP_DEFAULT_PORT = 80
private const val HTTPS_DEFAULT_PORT = 443
private const val MAX_HEADER_NAME_LENGTH = 128
private const val MAX_ERROR_LENGTH = 500
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F
private const val HMAC_SHA256_ALGORITHM = "HmacSHA256"
private val HEADER_NAME_REGEX = Regex("^[A-Za-z0-9!#$%&'*+\\-.^_`|~]+$")
private val FORBIDDEN_AUTH_HEADER_NAMES =
    setOf(
        "host",
        "content-length",
        "content-type",
        "transfer-encoding",
        "connection",
        "upgrade",
        "user-agent",
        "x-miru-event",
        "x-miru-delivery",
        "x-miru-signature-256",
    )

/**
 * URL validation, SSRF IP filtering, secret/query redaction, and HMAC-SHA256 payload signing for outbound webhooks.
 *
 * Blocks loopback (`127.0.0.0/8`, `::1`, `localhost`), cloud metadata / link-local (`169.254.0.0/16`, `fe80::/10`,
 * `fd00:ec2::254`, `100.100.100.200`), unspecified (`0.0.0.0/8`, `::`), and multicast/reserved ranges while
 * intentionally permitting RFC 1918 LAN and Kubernetes cluster-internal hosts.
 */
object WebhookUrlSafety {
    fun validateUrl(raw: String): Either<MiruError.ValidationError, String> =
        OutboundUrlSafety.validateUrlSyntax(
            rawUrl = raw,
            policy = OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK,
            urlLabel = "webhook URL",
            fieldName = "url",
            allowQueryAndFragment = true,
            stripTrailingSlash = false,
        )

    fun resolveAndValidateHost(
        host: String,
        dnsResolver: DnsResolver = SystemDnsResolver,
    ): Either<MiruError, List<InetAddress>> =
        OutboundUrlSafety.resolveAndValidateHost(
            host = host,
            policy = OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK,
            targetLabel = "Webhook target",
            fieldName = "url",
            provider = "webhook",
            resolveAll = dnsResolver::resolveAll,
        )

    fun isAllowedWebhookAddress(address: InetAddress): Boolean =
        OutboundUrlSafety.isAllowedAddress(address, OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK)

    fun validateAuthHeaderName(raw: String): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = raw.trim()
            ensure(trimmed.isNotEmpty() && trimmed.length <= MAX_HEADER_NAME_LENGTH && HEADER_NAME_REGEX.matches(trimmed)) {
                MiruError.ValidationError(
                    message = "Invalid auth header name",
                    fieldErrors = mapOf("authHeaderName" to "must be a valid HTTP header name (1..$MAX_HEADER_NAME_LENGTH chars)"),
                )
            }
            ensure(trimmed.lowercase() !in FORBIDDEN_AUTH_HEADER_NAMES) {
                MiruError.ValidationError(
                    message = "Auth header name '$trimmed' is reserved",
                    fieldErrors = mapOf("authHeaderName" to "header name '$trimmed' cannot be overridden"),
                )
            }
            trimmed
        }

    fun isSameOrigin(
        urlA: String,
        urlB: String,
    ): Boolean {
        val originA = parseOrigin(urlA) ?: return false
        val originB = parseOrigin(urlB) ?: return false
        return originA == originB
    }

    private data class NormalizedOrigin(
        val scheme: String,
        val host: String,
        val port: Int,
    )

    private fun parseOrigin(raw: String): NormalizedOrigin? {
        val uri = Either.catch { URI(raw.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return null
        val rawHost = uri.host?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val normalizedHost = OutboundUrlSafety.normalizeHost(rawHost)
        val defaultPort = if (scheme == "https") HTTPS_DEFAULT_PORT else HTTP_DEFAULT_PORT
        val effectivePort = uri.port.takeIf { it > 0 } ?: defaultPort
        return NormalizedOrigin(scheme = scheme, host = normalizedHost, port = effectivePort)
    }

    fun redactUrl(raw: String): String = UrlRedactor.redactUrl(raw)

    fun signPayload(
        secret: String,
        bodyBytes: ByteArray,
    ): String {
        val mac = Mac.getInstance(HMAC_SHA256_ALGORITHM)
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), HMAC_SHA256_ALGORITHM))
        val digest = mac.doFinal(bodyBytes)
        val hex = CharArray(digest.size * 2)
        val digits = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return "sha256=" + String(hex)
    }

    fun sanitizeErrorMessage(
        raw: String?,
        secretsToRedact: List<String> = emptyList(),
    ): String {
        var cleaned = raw.orEmpty().trim()
        if (cleaned.isEmpty()) return "Unknown webhook delivery error"
        for (secret in secretsToRedact) {
            if (secret.isNotBlank()) {
                cleaned = cleaned.replace(secret, "***")
            }
        }
        cleaned = cleaned.replace(Regex("""https?://[^\s"'<>]+""")) { match -> redactUrl(match.value) }
        cleaned = cleaned.replace(Regex("""[\r\n\t]+"""), " ")
        cleaned = cleaned.filterNot { it.code < ASCII_SPACE || it.code == ASCII_DEL }.trim()
        if (cleaned.isEmpty()) return "Webhook delivery failed"
        return if (cleaned.length <= MAX_ERROR_LENGTH) cleaned else cleaned.take(MAX_ERROR_LENGTH - 1) + "…"
    }
}
