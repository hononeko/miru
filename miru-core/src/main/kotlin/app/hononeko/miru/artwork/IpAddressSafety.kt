package app.hononeko.miru.artwork

import app.hononeko.miru.domain.OutboundIpPolicy
import app.hononeko.miru.domain.OutboundUrlSafety
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException

fun interface DnsResolver {
    fun resolveAll(host: String): List<InetAddress>
}

object SystemDnsResolver : DnsResolver {
    override fun resolveAll(host: String): List<InetAddress> =
        InetAddress.getAllByName(host).toList()
}

/**
 * Validates resolved DNS addresses against loopback, RFC 1918 private, link-local, CGNAT,
 * unique-local IPv6, multicast, documentation, and transition/embedded non-public ranges.
 */
object IpAddressSafety {
    private const val PROVIDER = "avatar"

    fun resolveAndValidatePublicIps(
        host: String,
        dnsResolver: DnsResolver = SystemDnsResolver,
    ): Either<MiruError.UpstreamUnavailable, List<InetAddress>> =
        either {
            val resolved =
                try {
                    dnsResolver.resolveAll(host)
                } catch (e: UnknownHostException) {
                    raise(
                        MiruError.UpstreamUnavailable(
                            provider = PROVIDER,
                            message = "Failed to resolve external avatar host '$host'",
                            cause = e,
                        ),
                    )
                } catch (e: SecurityException) {
                    raise(
                        MiruError.UpstreamUnavailable(
                            provider = PROVIDER,
                            message = "DNS resolution blocked for external avatar host '$host'",
                            cause = e,
                        ),
                    )
                }

            ensure(resolved.isNotEmpty()) {
                MiruError.UpstreamUnavailable(
                    provider = PROVIDER,
                    message = "External avatar host '$host' resolved to no addresses",
                )
            }

            ensure(resolved.all(::isPublicAddress)) {
                MiruError.UpstreamUnavailable(
                    provider = PROVIDER,
                    message = "External avatar host '$host' resolved to a disallowed non-public IP address",
                )
            }

            val (ipv4, other) = resolved.partition { it is Inet4Address }
            ipv4 + other
        }

    fun isPublicAddress(address: InetAddress): Boolean =
        OutboundUrlSafety.isAllowedAddress(address, OutboundIpPolicy.PUBLIC_ONLY)

    internal fun isPublicIpv4(raw: ByteArray): Boolean =
        OutboundUrlSafety.isAllowedIpv4(raw, OutboundIpPolicy.PUBLIC_ONLY)

    fun isPublicIpv6(raw: ByteArray): Boolean =
        OutboundUrlSafety.isAllowedIpv6(raw, OutboundIpPolicy.PUBLIC_ONLY)
}
