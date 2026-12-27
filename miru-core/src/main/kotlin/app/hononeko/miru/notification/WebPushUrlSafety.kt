package app.hononeko.miru.notification

import app.hononeko.miru.domain.OutboundIpPolicy
import app.hononeko.miru.domain.OutboundUrlSafety
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.net.InetAddress
import java.net.URI

/**
 * SSRF and URL syntax validation for Web Push subscription endpoints.
 * Enforces HTTPS-only public internet push relays (`OutboundIpPolicy.PUBLIC_ONLY`), blocking
 * loopback, RFC 1918 private, link-local, cloud metadata, and non-canonical numeric hosts.
 */
object WebPushUrlSafety {
    fun validateEndpointSyntax(
        rawUrl: String,
        fieldName: String = "endpoint",
    ): Either<MiruError.ValidationError, String> =
        either {
            val validated =
                OutboundUrlSafety
                    .validateUrlSyntax(
                        rawUrl = rawUrl,
                        policy = OutboundIpPolicy.PUBLIC_ONLY,
                        urlLabel = "push subscription endpoint",
                        fieldName = fieldName,
                        allowQueryAndFragment = true,
                        stripTrailingSlash = false,
                    ).bind()
            val uri =
                Either.catch { URI(validated) }.getOrNull()
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Invalid push subscription endpoint",
                            fieldErrors = mapOf(fieldName to "must be a valid https:// URL"),
                        ),
                    )
            ensure(uri.scheme?.equals("https", ignoreCase = true) == true) {
                MiruError.ValidationError(
                    message = "Invalid push subscription endpoint",
                    fieldErrors = mapOf(fieldName to "scheme must be https"),
                )
            }
            validated
        }

    fun resolveAndValidateEndpoint(
        endpointUrl: String,
        dnsResolver: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    ): Either<MiruError, List<InetAddress>> =
        either {
            val validated = validateEndpointSyntax(endpointUrl).bind()
            val host =
                URI(validated).host?.trim()?.takeIf { it.isNotEmpty() }
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Invalid push subscription endpoint",
                            fieldErrors = mapOf("endpoint" to "must include a non-blank host"),
                        ),
                    )
            OutboundUrlSafety
                .resolveAndValidateHost(
                    host = host,
                    policy = OutboundIpPolicy.PUBLIC_ONLY,
                    targetLabel = "push subscription endpoint",
                    fieldName = "endpoint",
                    provider = "Web Push",
                    resolveAll = { h -> dnsResolver(h).toList() },
                ).bind()
        }
}
