package app.hononeko.miru.backup

import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.webhook.WebhookUrlSafety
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
        either {
            val trimmed = raw.trim()
            val validated =
                WebhookUrlSafety
                    .validateUrl(trimmed)
                    .mapLeft { err ->
                        MiruError.ValidationError(
                            message = err.message.replace("Webhook URL", "S3 endpoint URL"),
                            fieldErrors = mapOf("endpoint" to (err.fieldErrors["url"] ?: err.message)),
                        )
                    }.bind()
            val uri = URI(validated)
            ensure(uri.rawQuery == null && uri.rawFragment == null) {
                MiruError.ValidationError(
                    message = "S3 endpoint URL must not include a query string or fragment",
                    fieldErrors = mapOf("endpoint" to "must not include query parameters or fragments"),
                )
            }
            validated.trimEnd('/')
        }

    fun resolveAndValidateEndpointHost(
        endpoint: String,
        dnsResolver: DnsResolver = SystemDnsResolver,
    ): Either<MiruError, List<InetAddress>> =
        either {
            val validated = validateEndpoint(endpoint).bind()
            val host =
                URI(validated).host?.trim()?.takeIf { it.isNotEmpty() }
                    ?: raise(
                        MiruError.ValidationError(
                            message = "S3 endpoint URL must include a host",
                            fieldErrors = mapOf("endpoint" to "must include a non-blank host"),
                        ),
                    )
            WebhookUrlSafety
                .resolveAndValidateHost(host = host, dnsResolver = dnsResolver)
                .mapLeft { err ->
                    when (err) {
                        is MiruError.ValidationError ->
                            MiruError.ValidationError(
                                message = err.message.replace("Webhook target", "S3 endpoint"),
                                fieldErrors = mapOf("endpoint" to (err.fieldErrors["url"] ?: err.message)),
                            )

                        is MiruError.UpstreamUnavailable ->
                            MiruError.UpstreamUnavailable(
                                provider = "s3",
                                message = err.message.replace("webhook", "S3"),
                                cause = err.cause,
                            )

                        else -> err
                    }
                }.bind()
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
        val normalized = host.trim().removePrefix("[").removeSuffix("]")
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
