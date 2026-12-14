package app.hononeko.miru.adapter

import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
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
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F
private val BLOCKED_METADATA_HOSTS =
    setOf(
        "metadata.google.internal",
        "metadata",
        "metadata.goog",
        "instance-data",
    )
private val NUMERIC_HOST_LABEL_REGEX = Regex("^(?:0[xX][0-9a-fA-F]+|[0-9]+)$")
private val CANONICAL_IPV4_OCTET_REGEX = Regex("^(?:0|[1-9][0-9]{0,2})$")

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

/**
 * Validates admin-configured Plex and Jellyfin server base URLs against cloud metadata, link-local,
 * unspecified, and multicast/reserved SSRF targets while permitting RFC 1918 LAN, Kubernetes internal,
 * Tailscale/CGNAT, IPv6 ULA, and local loopback addresses used by self-hosted media servers.
 */
object MediaServerUrlSafety {
    fun validateAndResolveBaseUrl(
        rawUrl: String,
        fieldName: String = "baseUrl",
        provider: String = "media-server",
        dnsResolver: DnsResolver = SystemDnsResolver,
    ): Either<MiruError, String> =
        either {
            val normalized = validateBaseUrlSyntax(rawUrl = rawUrl, fieldName = fieldName).bind()
            val host = URI(normalized).host.orEmpty()
            resolveAndValidateHost(
                host = host,
                fieldName = fieldName,
                provider = provider,
                dnsResolver = dnsResolver,
            ).map {}.bind()
            normalized
        }

    fun validateBaseUrlSyntax(
        rawUrl: String,
        fieldName: String = "baseUrl",
    ): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = rawUrl.trim().trimEnd('/')
            ensure(trimmed.isNotEmpty() && trimmed.length <= MAX_URL_LENGTH) {
                urlError(fieldName, "must be between 1 and $MAX_URL_LENGTH characters")
            }
            ensure(trimmed.none { it.code <= ASCII_SPACE || it.code == ASCII_DEL }) {
                urlError(fieldName, "must not contain whitespace or control characters")
            }

            val uri =
                Either.catch { URI(trimmed) }.getOrNull()
                    ?: raise(urlError(fieldName, "must be a valid http:// or https:// URL"))

            val scheme = uri.scheme?.lowercase()
            ensure(scheme == "http" || scheme == "https") {
                urlError(fieldName, "scheme must be http or https")
            }
            ensure(uri.rawUserInfo == null && uri.rawAuthority?.contains('@') != true) {
                urlError(fieldName, "must not include embedded credentials (userinfo)")
            }
            ensure(uri.rawQuery == null && uri.rawFragment == null) {
                urlError(fieldName, "must not include query parameters or fragments")
            }
            val host = uri.host?.trim()?.takeIf { it.isNotEmpty() }
            ensure(host != null) {
                urlError(fieldName, "must include a non-blank host")
            }
            ensure(uri.port == -1 || uri.port in 1..MAX_PORT) {
                urlError(fieldName, "port must be between 1 and $MAX_PORT")
            }

            val normalizedHost = unbracket(host).lowercase().trimEnd('.')
            ensure(normalizedHost !in BLOCKED_METADATA_HOSTS) {
                urlError(fieldName, "host '$host' is blocked for SSRF protection")
            }
            ensure(!isNonCanonicalNumericIpv4Host(normalizedHost)) {
                urlError(fieldName, "ambiguous numeric IPv4 host '$host' is not allowed")
            }

            parseLiteralIpAddress(host)?.let { literalIp ->
                ensure(isAllowedMediaServerAddress(literalIp)) {
                    urlError(fieldName, "target IP address is in a blocked metadata, link-local, multicast, or unspecified range")
                }
            }

            trimmed
        }

    fun resolveAndValidateHost(
        host: String,
        fieldName: String = "baseUrl",
        provider: String = "media-server",
        dnsResolver: DnsResolver = SystemDnsResolver,
    ): Either<MiruError, List<InetAddress>> =
        either {
            val lookupHost = unbracket(host)
            val normalizedHost = lookupHost.lowercase().trimEnd('.')
            ensure(normalizedHost !in BLOCKED_METADATA_HOSTS) {
                urlError(fieldName, "host '$host' is blocked for SSRF protection")
            }
            ensure(!isNonCanonicalNumericIpv4Host(normalizedHost)) {
                urlError(fieldName, "ambiguous numeric IPv4 host '$host' is not allowed")
            }

            val resolved =
                try {
                    dnsResolver.resolveAll(lookupHost)
                } catch (e: UnknownHostException) {
                    raise(
                        MiruError.UpstreamUnavailable(
                            provider = provider,
                            message = "Failed to resolve media server host '$host'",
                            cause = e,
                        ),
                    )
                } catch (e: SecurityException) {
                    raise(urlError(fieldName, "DNS resolution blocked for host '$host'"))
                }

            ensure(resolved.isNotEmpty()) {
                MiruError.UpstreamUnavailable(
                    provider = provider,
                    message = "Media server host '$host' resolved to no addresses",
                )
            }
            ensure(resolved.all(::isAllowedMediaServerAddress)) {
                urlError(fieldName, "resolved to a blocked metadata, link-local, multicast, or unspecified IP range")
            }
            resolved
        }

    fun isAllowedMediaServerAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLinkLocalAddress || address.isMulticastAddress) {
            return false
        }
        return when (address) {
            is Inet4Address -> isAllowedIpv4(address.address)
            is Inet6Address -> isAllowedIpv6(address.address)
            else -> false
        }
    }

    @Suppress("MagicNumber")
    private fun isAllowedIpv4(raw: ByteArray): Boolean {
        if (raw.size != 4) return false
        val b0 = raw[0].toInt() and 0xFF
        val b1 = raw[1].toInt() and 0xFF
        val b2 = raw[2].toInt() and 0xFF
        val b3 = raw[3].toInt() and 0xFF
        val disallowed =
            when {
                b0 == 0 -> true // 0.0.0.0/8 unspecified
                b0 == 169 && b1 == 254 -> true // 169.254.0.0/16 link-local / cloud metadata IMDS
                b0 == 100 && b1 == 100 && b2 == 100 && b3 == 200 -> true // 100.100.100.200 Alibaba Cloud IMDS
                b0 >= 224 -> true // 224.0.0.0/4 multicast + 240.0.0.0/4 reserved / broadcast
                else -> false
            }
        return !disallowed
    }

    @Suppress("MagicNumber")
    private fun isAllowedIpv6(raw: ByteArray): Boolean {
        if (raw.size != 16) return false
        val b = IntArray(16) { idx -> raw[idx].toInt() and 0xFF }
        if (hasDisallowedIpv6Prefix(b)) return false
        val embeddedIpv4 = extractEmbeddedIpv4(raw, b)
        return embeddedIpv4 == null || isAllowedIpv4(embeddedIpv4)
    }

    @Suppress("MagicNumber")
    private fun hasDisallowedIpv6Prefix(b: IntArray): Boolean =
        when {
            isAllZero(b, 0, 16) -> true // :: unspecified
            b[0] == 0xFF -> true // ff00::/8 multicast
            b[0] == 0xFE && (b[1] and 0xC0) == 0x80 -> true // fe80::/10 link-local
            isAwsIpv6Imds(b) -> true // fd00:ec2::254 AWS EC2 IPv6 IMDS
            else -> false
        }

    @Suppress("MagicNumber")
    private fun isAwsIpv6Imds(b: IntArray): Boolean =
        hasBytesPrefix(b, 0xFD, 0x00, 0x0E, 0xC2) &&
            isAllZero(b, 4, 14) &&
            b[14] == 0x02 &&
            b[15] == 0x54

    @Suppress("MagicNumber")
    private fun extractEmbeddedIpv4(
        raw: ByteArray,
        b: IntArray,
    ): ByteArray? =
        when {
            isAllZero(b, 0, 10) && b[10] == 0xFF && b[11] == 0xFF -> raw.copyOfRange(12, 16)
            isAllZero(b, 0, 12) && !(b[12] == 0 && b[13] == 0 && b[14] == 0 && b[15] <= 1) -> raw.copyOfRange(12, 16)
            hasBytesPrefix(b, 0x00, 0x64, 0xFF, 0x9B) && isAllZero(b, 4, 12) -> raw.copyOfRange(12, 16)
            hasBytesPrefix(b, 0x00, 0x64, 0xFF, 0x9B, 0x00, 0x01) -> raw.copyOfRange(12, 16)
            hasBytesPrefix(b, 0x20, 0x02) -> raw.copyOfRange(2, 6)
            else -> null
        }

    private fun isNonCanonicalNumericIpv4Host(normalizedHost: String): Boolean {
        if (normalizedHost.isEmpty() || normalizedHost.contains(':')) return false
        val labels = normalizedHost.split('.')
        if (!labels.all { NUMERIC_HOST_LABEL_REGEX.matches(it) }) return false
        if (labels.size != 4) return true
        return !labels.all { label ->
            CANONICAL_IPV4_OCTET_REGEX.matches(label) && (label.toIntOrNull()?.let { it in 0..255 } == true)
        }
    }

    private fun parseLiteralIpAddress(host: String): InetAddress? {
        val unbracketed = unbracket(host)
        val looksLikeIpv6 = unbracketed.contains(':')
        val looksLikeIpv4 = unbracketed.all { it.isDigit() || it == '.' } && unbracketed.contains('.')
        if (!looksLikeIpv6 && !looksLikeIpv4) return null
        return Either.catch { InetAddress.getByName(unbracketed) }.getOrNull()
    }

    private fun unbracket(host: String): String =
        if (host.startsWith('[') && host.endsWith(']')) host.substring(1, host.length - 1) else host

    private fun urlError(
        fieldName: String,
        detail: String,
    ): MiruError.ValidationError =
        MiruError.ValidationError(
            message = "Invalid media server URL: $detail",
            fieldErrors = mapOf(fieldName to detail),
        )
}
