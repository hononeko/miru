package app.hononeko.miru.backup

import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.domain.OutboundIpPolicy
import app.hononeko.miru.domain.OutboundUrlSafety
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.net.InetAddress
import java.net.URI

private val BUCKET_REGEX = Regex("^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$")
private val IPV4_LITERAL_REGEX = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")
private val REGION_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}$")
private const val MAX_PREFIX_LENGTH = 512

/**
 * Validates S3 endpoint URLs, bucket names, regions, and object key prefixes with SSRF protection.
 *
 * Blocks loopback, link-local, unspecified, multicast, and cloud metadata endpoints while
 * permitting RFC 1918 LAN and Kubernetes cluster-internal S3 servers (MinIO, Garage, Ceph RGW, SeaweedFS).
 */
object S3EndpointUrlSafety {
    fun validateEndpoint(raw: String): Either<MiruError.ValidationError, String> =
        OutboundUrlSafety.validateUrlSyntax(
            rawUrl = raw,
            policy = OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK,
            urlLabel = "S3 endpoint URL",
            fieldName = "endpoint",
            allowQueryAndFragment = false,
            stripTrailingSlash = true,
        )

    fun resolveAndValidateEndpointHost(
        endpoint: String,
        dnsResolver: DnsResolver = SystemDnsResolver,
    ): Either<MiruError, List<InetAddress>> =
        either {
            val validated = validateEndpoint(endpoint).bind()
            val host = extractHost(validated).bind()
            resolveAndValidateHost(host = host, dnsResolver = dnsResolver).bind()
        }

    /**
     * Resolves and validates the actual outbound S3 request host for [endpoint] + [bucket]:
     * - When [forcePathStyle] is `true`, validates the endpoint host.
     * - When [forcePathStyle] is `false`, validates addressing style, bucket syntax, and resolves
     *   the virtual-hosted request host (`"<bucket>.<endpointHost>"`) so bucket subdomains
     *   pointing to loopback, link-local, or cloud metadata IPs cannot bypass SSRF protection.
     */
    fun resolveAndValidateRequestHost(
        endpoint: String,
        bucket: String,
        forcePathStyle: Boolean,
        dnsResolver: DnsResolver = SystemDnsResolver,
    ): Either<MiruError, List<InetAddress>> =
        either {
            val validatedEndpoint = validateEndpoint(endpoint).bind()
            validateAddressingStyle(validatedEndpoint, forcePathStyle).bind()
            val endpointHost = extractHost(validatedEndpoint).bind()
            if (forcePathStyle) {
                resolveAndValidateHost(host = endpointHost, dnsResolver = dnsResolver).bind()
            } else {
                val validatedBucket = validateBucket(bucket).bind()
                val virtualHost = "$validatedBucket.$endpointHost"
                resolveAndValidateHost(host = virtualHost, dnsResolver = dnsResolver).bind()
            }
        }

    fun resolveAndValidateHost(
        host: String,
        dnsResolver: DnsResolver = SystemDnsResolver,
    ): Either<MiruError, List<InetAddress>> =
        OutboundUrlSafety.resolveAndValidateHost(
            host = host,
            policy = OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK,
            targetLabel = "S3 endpoint",
            fieldName = "endpoint",
            provider = "s3",
            resolveAll = dnsResolver::resolveAll,
        )

    private fun extractHost(validatedEndpoint: String): Either<MiruError.ValidationError, String> =
        either {
            URI(validatedEndpoint).host?.trim()?.takeIf { it.isNotEmpty() }
                ?: raise(
                    MiruError.ValidationError(
                        message = "S3 endpoint URL must include a host",
                        fieldErrors = mapOf("endpoint" to "must include a non-blank host"),
                    ),
                )
        }

    fun validateBucket(raw: String): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = raw.trim()
            ensure(BUCKET_REGEX.matches(trimmed) && !trimmed.contains("..") && !IPV4_LITERAL_REGEX.matches(trimmed)) {
                MiruError.ValidationError(
                    message = "Invalid S3 bucket name",
                    fieldErrors =
                        mapOf(
                            "bucket" to
                                "must be 3-63 lowercase letters, digits, hyphens, or dots (no '..' or IP address)",
                        ),
                )
            }
            trimmed
        }

    fun validateRegion(raw: String): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = raw.trim()
            ensure(REGION_REGEX.matches(trimmed)) {
                MiruError.ValidationError(
                    message = "Invalid S3 region",
                    fieldErrors = mapOf("region" to "must be 1-64 letters, digits, hyphens, or underscores"),
                )
            }
            trimmed
        }

    fun normalizePrefix(raw: String?): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return@either ""
            ensure(trimmed.length <= MAX_PREFIX_LENGTH) {
                MiruError.ValidationError(
                    message = "S3 prefix is too long",
                    fieldErrors = mapOf("prefix" to "must be at most $MAX_PREFIX_LENGTH characters"),
                )
            }
            ensure(trimmed.none { it.code < 0x20 || it.code == 0x7F || it == '\\' }) {
                MiruError.ValidationError(
                    message = "S3 prefix contains invalid characters",
                    fieldErrors = mapOf("prefix" to "must not contain control characters or backslashes"),
                )
            }
            val withoutLeading = trimmed.trimStart('/')
            ensure(!withoutLeading.contains("..")) {
                MiruError.ValidationError(
                    message = "S3 prefix must not contain '..'",
                    fieldErrors = mapOf("prefix" to "must not contain path traversal segments ('..')"),
                )
            }
            if (withoutLeading.isEmpty()) {
                ""
            } else if (withoutLeading.endsWith('/')) {
                withoutLeading
            } else {
                "$withoutLeading/"
            }
        }

    fun isIpLiteralHost(host: String): Boolean {
        val normalized = OutboundUrlSafety.unbracketHost(host.trim())
        return IPV4_LITERAL_REGEX.matches(normalized) || normalized.contains(':')
    }

    fun validateAddressingStyle(
        endpoint: String,
        forcePathStyle: Boolean,
    ): Either<MiruError.ValidationError, Unit> =
        either {
            if (forcePathStyle || endpoint.isBlank()) return@either
            val host = Either.catch { URI(endpoint).host }.getOrNull().orEmpty()
            ensure(!isIpLiteralHost(host)) {
                MiruError.ValidationError(
                    message = "Path-style access is required when the S3 endpoint uses an IP address",
                    fieldErrors = mapOf("forcePathStyle" to "must be enabled for IP address endpoints"),
                )
            }
        }
}
