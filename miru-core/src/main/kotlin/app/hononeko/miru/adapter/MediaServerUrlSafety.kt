package app.hononeko.miru.adapter

import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.domain.OutboundIpPolicy
import app.hononeko.miru.domain.OutboundUrlSafety
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import java.net.InetAddress
import java.net.URI

/**
 * Validates admin-configured Plex, Jellyfin, and self-hosted media server base URLs against cloud
 * metadata, link-local, unspecified, and multicast/reserved SSRF targets while permitting RFC 1918
 * LAN, Kubernetes internal, Tailscale/CGNAT, IPv6 ULA, and local loopback addresses used by
 * self-hosted media servers.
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
        OutboundUrlSafety.validateUrlSyntax(
            rawUrl = rawUrl,
            policy = OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK,
            urlLabel = "media server URL",
            fieldName = fieldName,
            allowQueryAndFragment = false,
            stripTrailingSlash = true,
        )

    fun resolveAndValidateHost(
        host: String,
        fieldName: String = "baseUrl",
        provider: String = "media-server",
        dnsResolver: DnsResolver = SystemDnsResolver,
    ): Either<MiruError, List<InetAddress>> =
        OutboundUrlSafety.resolveAndValidateHost(
            host = host,
            policy = OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK,
            targetLabel = "Media server",
            fieldName = fieldName,
            provider = provider,
            resolveAll = dnsResolver::resolveAll,
        )

    fun isAllowedMediaServerAddress(address: InetAddress): Boolean =
        OutboundUrlSafety.isAllowedAddress(address, OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK)
}
