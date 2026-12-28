package app.hononeko.miru.domain

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException

private const val MAX_URL_LENGTH = 2048
private const val MAX_PORT = 65_535
private const val HTTP_DEFAULT_PORT = 80
private const val HTTPS_DEFAULT_PORT = 443
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F
private const val LOCALHOST_HOSTNAME = "localhost"
private const val LOCALHOST_SUFFIX = ".localhost"
private val BLOCKED_METADATA_HOSTS =
    setOf(
        "metadata.google.internal",
        "metadata",
        "metadata.goog",
        "instance-data",
    )
private val NUMERIC_HOST_LABEL_REGEX = Regex("^(?:0[xX][0-9a-fA-F]+|[0-9]+)$")
private val CANONICAL_IPV4_OCTET_REGEX = Regex("^(?:0|[1-9][0-9]{0,2})$")
private val ALIBABA_IMDS_IPV4 = byteArrayOf(100, 100, 100, 200.toByte())
private val AWS_IPV6_IMDS =
    byteArrayOf(
        0xFD.toByte(), 0x00, 0x0E, 0xC2.toByte(),
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0x02, 0x54,
    )

private fun hasBytesPrefix(
    b: IntArray,
    vararg expected: Int,
): Boolean {
    for (i in expected.indices) {
        if (b[i] != expected[i]) return false
    }
    return true
}

private fun isAllZero(
    b: IntArray,
    fromInclusive: Int,
    toExclusive: Int,
): Boolean {
    for (i in fromInclusive until toExclusive) {
        if (b[i] != 0) return false
    }
    return true
}

private fun isZeroOrLoopbackV4Tail(b: IntArray): Boolean =
    isAllZero(b, 12, 15) && b[15] <= 1

/**
 * Thrown when outbound DNS validation or literal-IP policy enforcement rejects a connect target
 * (SSRF / DNS-rebinding block) or when DNS resolution returns no addresses.
 *
 * Extends [UnknownHostException] to satisfy socket/HTTP `Dns` contracts while carrying the
 * structured [MiruError] so callers can distinguish SSRF validation blocks from DNS failures.
 */
class BlockedOutboundHostException(
    val error: MiruError,
) : UnknownHostException(error.message)

/**
 * IP range policy enforced by [OutboundUrlSafety] across Miru's outbound HTTP surfaces.
 */
enum class OutboundIpPolicy {
    /**
     * Public internet addresses only (external avatar CDNs). Blocks loopback, RFC 1918 private,
     * CGNAT, IPv6 ULA, link-local, cloud metadata, documentation, benchmarking, multicast,
     * unspecified, and embedded/transition non-public addresses.
     */
    PUBLIC_ONLY,

    /**
     * Permits RFC 1918 LAN, Kubernetes cluster, CGNAT/Tailscale, and IPv6 ULA addresses while
     * blocking loopback (`127.0.0.0/8`, `::1`, `localhost`), link-local / cloud metadata
     * (`169.254.0.0/16`, `fe80::/10`, `fd00:ec2::254`, `100.100.100.200`), unspecified, and
     * multicast/reserved ranges. Used by outbound webhooks and S3 backups.
     */
    ALLOW_PRIVATE_BLOCK_LOOPBACK,

    /**
     * Permits RFC 1918 LAN, Kubernetes cluster, CGNAT/Tailscale, IPv6 ULA, and loopback addresses
     * while blocking link-local / cloud metadata (`169.254.0.0/16`, `fe80::/10`, `fd00:ec2::254`,
     * `100.100.100.200`), unspecified, and multicast/reserved ranges. Used by self-hosted media
     * servers, external integrations, and OIDC identity providers.
     */
    ALLOW_PRIVATE_AND_LOOPBACK,
}

/**
 * Unified pure SSRF / outbound URL and IP safety engine shared across avatar fetching, media server
 * URLs, outbound webhooks, S3 backup endpoints, external integrations, and OIDC discovery/endpoints.
 */
object OutboundUrlSafety {
    fun validateUrlSyntax(
        rawUrl: String,
        policy: OutboundIpPolicy,
        urlLabel: String,
        fieldName: String,
        allowQueryAndFragment: Boolean = false,
        stripTrailingSlash: Boolean = true,
    ): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = if (stripTrailingSlash) rawUrl.trim().trimEnd('/') else rawUrl.trim()
            ensure(trimmed.isNotEmpty() && trimmed.length <= MAX_URL_LENGTH) {
                urlError(urlLabel, fieldName, "must be between 1 and $MAX_URL_LENGTH characters")
            }
            ensure(trimmed.none { it.code <= ASCII_SPACE || it.code == ASCII_DEL }) {
                urlError(urlLabel, fieldName, "must not contain whitespace or control characters")
            }

            val uri =
                Either.catch { URI(trimmed) }.getOrNull()
                    ?: raise(urlError(urlLabel, fieldName, "must be a valid http:// or https:// URL"))

            ensure(!uri.isOpaque) {
                urlError(urlLabel, fieldName, "must be a valid http:// or https:// URL")
            }
            val scheme = uri.scheme?.lowercase()
            ensure(scheme == "http" || scheme == "https") {
                urlError(urlLabel, fieldName, "scheme must be http or https")
            }
            ensure(uri.rawUserInfo == null && uri.rawAuthority?.contains('@') != true) {
                urlError(urlLabel, fieldName, "must not include embedded credentials (userinfo)")
            }
            if (!allowQueryAndFragment) {
                ensure(uri.rawQuery == null && uri.rawFragment == null) {
                    urlError(urlLabel, fieldName, "must not include query parameters or fragments")
                }
            }
            val host = uri.host?.trim()?.takeIf { it.isNotEmpty() }
            ensure(host != null) {
                urlError(urlLabel, fieldName, "must include a non-blank host")
            }
            ensure(uri.port == -1 || uri.port in 1..MAX_PORT) {
                urlError(urlLabel, fieldName, "port must be between 1 and $MAX_PORT")
            }

            ensure(!isBlockedHostname(host, policy)) {
                urlError(urlLabel, fieldName, "host '$host' is blocked for SSRF protection")
            }
            ensure(!isNonCanonicalNumericIpv4Host(host)) {
                urlError(urlLabel, fieldName, "ambiguous numeric IPv4 host '$host' is not allowed")
            }

            parseLiteralIpAddress(host)?.let { literalIp ->
                ensure(isAllowedAddress(literalIp, policy)) {
                    urlError(urlLabel, fieldName, "target IP address is in a ${blockedRangeDescription(policy)}")
                }
            }

            trimmed
        }

    fun resolveAndValidateHost(
        host: String,
        policy: OutboundIpPolicy,
        targetLabel: String,
        fieldName: String,
        provider: String,
        resolveAll: (String) -> List<InetAddress>,
    ): Either<MiruError, List<InetAddress>> =
        either {
            val lookupHost = unbracketHost(host.trim())
            ensure(lookupHost.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "$targetLabel host must not be blank",
                    fieldErrors = mapOf(fieldName to "must include a non-blank host"),
                )
            }
            ensure(!isBlockedHostname(lookupHost, policy)) {
                MiruError.ValidationError(
                    message = "$targetLabel host '$host' is blocked for SSRF protection",
                    fieldErrors = mapOf(fieldName to "host '$host' is blocked for SSRF protection"),
                )
            }
            ensure(!isNonCanonicalNumericIpv4Host(lookupHost)) {
                MiruError.ValidationError(
                    message = "$targetLabel host '$host' is an ambiguous numeric IPv4 literal",
                    fieldErrors = mapOf(fieldName to "ambiguous numeric IPv4 host '$host' is not allowed"),
                )
            }

            val resolved =
                try {
                    resolveAll(lookupHost)
                } catch (e: UnknownHostException) {
                    raise(
                        MiruError.UpstreamUnavailable(
                            provider = provider,
                            message = "Failed to resolve $targetLabel host '$host'",
                            cause = e,
                        ),
                    )
                } catch (e: SecurityException) {
                    raise(
                        MiruError.ValidationError(
                            message = "DNS resolution blocked for $targetLabel host '$host'",
                            fieldErrors = mapOf(fieldName to "DNS resolution blocked for host '$host'"),
                        ),
                    )
                }

            ensure(resolved.isNotEmpty()) {
                MiruError.UpstreamUnavailable(
                    provider = provider,
                    message = "$targetLabel host '$host' resolved to no addresses",
                )
            }
            ensure(resolved.all { isAllowedAddress(it, policy) }) {
                MiruError.ValidationError(
                    message = "$targetLabel host '$host' resolved to a ${blockedRangeDescription(policy)}",
                    fieldErrors = mapOf(fieldName to "resolved to a ${blockedRangeDescription(policy)}"),
                )
            }
            resolved
        }

    fun isAllowedAddress(
        address: InetAddress,
        policy: OutboundIpPolicy,
    ): Boolean {
        if (address.isAnyLocalAddress || address.isLinkLocalAddress || address.isMulticastAddress) {
            return false
        }
        if (policy != OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK && address.isLoopbackAddress) {
            return false
        }
        if (policy == OutboundIpPolicy.PUBLIC_ONLY && address.isSiteLocalAddress) {
            return false
        }
        return when (address) {
            is Inet4Address -> isAllowedIpv4(address.address, policy)
            is Inet6Address -> isAllowedIpv6(address.address, policy)
            else -> false
        }
    }

    fun isAllowedIpv4(
        raw: ByteArray,
        policy: OutboundIpPolicy,
    ): Boolean {
        if (raw.size != 4) return false
        val b0 = raw[0].toInt() and 0xFF
        val b1 = raw[1].toInt() and 0xFF
        val b2 = raw[2].toInt() and 0xFF
        if (isAlwaysDisallowedIpv4(raw, b0, b1)) return false
        if (policy != OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK && b0 == 127) return false
        if (policy == OutboundIpPolicy.PUBLIC_ONLY && isNonPublicIpv4(b0, b1, b2)) return false
        return true
    }

    fun isAllowedIpv6(
        raw: ByteArray,
        policy: OutboundIpPolicy,
    ): Boolean {
        if (raw.size != 16) return false
        val b = IntArray(16) { idx -> raw[idx].toInt() and 0xFF }
        if (hasDisallowedIpv6Prefix(raw, b, policy)) return false
        val embeddedIpv4 = extractEmbeddedIpv4(raw, b)
        return embeddedIpv4 == null || isAllowedIpv4(embeddedIpv4, policy)
    }

    fun isBlockedHostname(
        host: String,
        policy: OutboundIpPolicy,
    ): Boolean {
        val normalized = normalizeHost(host)
        if (normalized in BLOCKED_METADATA_HOSTS) return true
        if (policy != OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK) {
            return normalized == LOCALHOST_HOSTNAME || normalized.endsWith(LOCALHOST_SUFFIX)
        }
        return false
    }

    fun isNonCanonicalNumericIpv4Host(host: String): Boolean {
        val unbracketed = unbracketHost(host).trim().trimEnd('.')
        if (unbracketed.isEmpty() || unbracketed.contains(':')) return false
        val labels = unbracketed.split('.')
        if (!labels.all { NUMERIC_HOST_LABEL_REGEX.matches(it) }) return false
        if (labels.size != 4) return true
        return !labels.all { label ->
            CANONICAL_IPV4_OCTET_REGEX.matches(label) && (label.toIntOrNull()?.let { it in 0..255 } == true)
        }
    }

    fun parseLiteralIpAddress(host: String): InetAddress? {
        val unbracketed = unbracketHost(host)
        val looksLikeIpv6 = unbracketed.contains(':')
        val looksLikeIpv4 = unbracketed.all { it.isDigit() || it == '.' } && unbracketed.contains('.')
        if (!looksLikeIpv6 && !looksLikeIpv4) return null
        return Either.catch { InetAddress.getByName(unbracketed) }.getOrNull()
    }

    fun unbracketHost(host: String): String =
        if (host.startsWith('[') && host.endsWith(']')) host.substring(1, host.length - 1) else host

    fun normalizeHost(host: String): String =
        unbracketHost(host).lowercase().trimEnd('.')

    /**
     * Returns `true` when [urlA] and [urlB] are valid `http://` or `https://` URLs with identical
     * normalized scheme, host, and effective port (treating `:80` / `:443` as equal to omitted
     * default ports).
     */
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
        val normalizedHost = normalizeHost(rawHost)
        val defaultPort = if (scheme == "https") HTTPS_DEFAULT_PORT else HTTP_DEFAULT_PORT
        val effectivePort = uri.port.takeIf { it > 0 } ?: defaultPort
        return NormalizedOrigin(scheme = scheme, host = normalizedHost, port = effectivePort)
    }

    private fun isAlwaysDisallowedIpv4(
        raw: ByteArray,
        b0: Int,
        b1: Int,
    ): Boolean =
        when {
            b0 == 0 -> true // 0.0.0.0/8 unspecified ("this" network)
            b0 == 169 && b1 == 254 -> true // 169.254.0.0/16 link-local / cloud metadata IMDS
            raw.contentEquals(ALIBABA_IMDS_IPV4) -> true // 100.100.100.200 Alibaba Cloud IMDS
            b0 >= 224 -> true // 224.0.0.0/4 multicast + 240.0.0.0/4 reserved / broadcast
            else -> false
        }

    private fun isNonPublicIpv4(
        b0: Int,
        b1: Int,
        b2: Int,
    ): Boolean =
        when {
            b0 == 10 -> true // 10.0.0.0/8 (RFC 1918)
            b0 == 100 && (b1 and 0xC0) == 64 -> true // 100.64.0.0/10 (CGNAT RFC 6598)
            b0 == 172 && b1 in 16..31 -> true // 172.16.0.0/12 (RFC 1918)
            b0 == 192 && b1 == 0 && b2 == 0 -> true // 192.0.0.0/24 (IETF protocol assignments)
            b0 == 192 && b1 == 0 && b2 == 2 -> true // 192.0.2.0/24 (TEST-NET-1)
            b0 == 192 && b1 == 168 -> true // 192.168.0.0/16 (RFC 1918)
            b0 == 198 && (b1 == 18 || b1 == 19) -> true // 198.18.0.0/15 (benchmarking)
            b0 == 198 && b1 == 51 && b2 == 100 -> true // 198.51.100.0/24 (TEST-NET-2)
            b0 == 203 && b1 == 0 && b2 == 113 -> true // 203.0.113.0/24 (TEST-NET-3)
            else -> false
        }

    private fun hasDisallowedIpv6Prefix(
        raw: ByteArray,
        b: IntArray,
        policy: OutboundIpPolicy,
    ): Boolean {
        val alwaysBlocked =
            when {
                isAllZero(b, 0, 16) -> true // :: unspecified
                b[0] == 0xFF -> true // ff00::/8 multicast
                b[0] == 0xFE && (b[1] and 0xC0) == 0x80 -> true // fe80::/10 link-local
                raw.contentEquals(AWS_IPV6_IMDS) -> true // fd00:ec2::254 AWS EC2 IPv6 IMDS
                else -> false
            }
        if (alwaysBlocked) return true

        val loopbackBlocked =
            policy != OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK &&
                isAllZero(b, 0, 15) &&
                b[15] == 1
        if (loopbackBlocked) return true

        if (policy != OutboundIpPolicy.PUBLIC_ONLY) return false

        return when {
            (b[0] and 0xFE) == 0xFC -> true // fc00::/7 ULA
            b[0] == 0xFE && (b[1] and 0xC0) == 0xC0 -> true // fec0::/10 deprecated site-local
            hasBytesPrefix(b, 0x01, 0x00) && isAllZero(b, 2, 8) -> true // 0100::/64 discard-only
            hasBytesPrefix(b, 0x20, 0x01, 0x0D, 0xB8) -> true // 2001:db8::/32 documentation
            hasBytesPrefix(b, 0x00, 0x64, 0xFF, 0x9B, 0x00, 0x01) -> true // 64:ff9b:1::/48 local NAT64
            else -> false
        }
    }

    private fun extractEmbeddedIpv4(
        raw: ByteArray,
        b: IntArray,
    ): ByteArray? =
        when {
            // IPv4-mapped ::ffff:0:0/96
            isAllZero(b, 0, 10) && b[10] == 0xFF && b[11] == 0xFF -> raw.copyOfRange(12, 16)
            // IPv4-translated ::ffff:0:0:0/96 (RFC 2765)
            isAllZero(b, 0, 8) && b[8] == 0xFF && b[9] == 0xFF && b[10] == 0x00 && b[11] == 0x00 -> raw.copyOfRange(12, 16)
            // IPv4-compatible ::/96 (excluding :: and ::1)
            isAllZero(b, 0, 12) && !isZeroOrLoopbackV4Tail(b) -> raw.copyOfRange(12, 16)
            // Well-known NAT64 64:ff9b::/96
            hasBytesPrefix(b, 0x00, 0x64, 0xFF, 0x9B) && isAllZero(b, 4, 12) -> raw.copyOfRange(12, 16)
            // Local-use NAT64 64:ff9b:1::/48 (RFC 8215)
            hasBytesPrefix(b, 0x00, 0x64, 0xFF, 0x9B, 0x00, 0x01) -> raw.copyOfRange(12, 16)
            // 6to4 2002::/16 (embeds IPv4 in bits 16..47)
            hasBytesPrefix(b, 0x20, 0x02) -> raw.copyOfRange(2, 6)
            // Teredo 2001:0000::/32 (client IPv4 in bytes 12..15, XOR 0xFF)
            hasBytesPrefix(b, 0x20, 0x01, 0x00, 0x00) -> ByteArray(4) { i -> (b[12 + i] xor 0xFF).toByte() }
            else -> null
        }

    private fun blockedRangeDescription(policy: OutboundIpPolicy): String =
        when (policy) {
            OutboundIpPolicy.PUBLIC_ONLY ->
                "disallowed non-public IP range"

            OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK ->
                "blocked loopback, link-local, metadata, multicast, or unspecified IP range"

            OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK ->
                "blocked metadata, link-local, multicast, or unspecified IP range"
        }

    private fun urlError(
        urlLabel: String,
        fieldName: String,
        detail: String,
    ): MiruError.ValidationError =
        MiruError.ValidationError(
            message = "Invalid $urlLabel: $detail",
            fieldErrors = mapOf(fieldName to detail),
        )
}
