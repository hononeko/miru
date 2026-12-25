package app.hononeko.miru.artwork.runtime

import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.getOrElse
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.net.URI

private const val HTTP_DEFAULT_PORT = 80
private const val HTTPS_DEFAULT_PORT = 443
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F
private const val PHOTON_PLEX_AVATAR_PREFIX = "/plex.tv/avatars/"
private const val EXTERNAL_AVATAR_PROVIDER = "avatar"

val DEFAULT_ALLOWED_AVATAR_HOSTS: Set<String> =
    setOf(
        "plex.tv",
        "gravatar.com",
        "secure.gravatar.com",
    )

private val GRAVATAR_PHOTON_HOSTS: Set<String> =
    setOf(
        "i0.wp.com",
        "i1.wp.com",
        "i2.wp.com",
        "i3.wp.com",
    )

sealed interface AvatarTarget {
    data class ServerPath(
        val path: String,
    ) : AvatarTarget

    data class ExternalHttpsUrl(
        val url: String,
    ) : AvatarTarget
}

/**
 * Validates media-server relative avatar paths and SSRF-allowlisted external HTTPS avatar URLs,
 * including safe redirect resolution and origin matching against configured media servers.
 */
internal class AvatarUrlPolicy(
    private val adapterResolver: ServerAdapterResolver,
    allowedAvatarHosts: Set<String> = DEFAULT_ALLOWED_AVATAR_HOSTS,
) {
    private val normalizedAllowedHosts: Set<String> =
        allowedAvatarHosts
            .map { it.trim().lowercase().trimEnd('.') }
            .filter { it.isNotEmpty() }
            .toSet()

    private val gravatarPhotonFallbackEnabled: Boolean =
        ("gravatar.com" in normalizedAllowedHosts || "secure.gravatar.com" in normalizedAllowedHosts) &&
            "plex.tv" in normalizedAllowedHosts

    fun validateAvatarTarget(
        rawUrl: String,
        serverType: String? = null,
    ): Either<MiruError.ValidationError, AvatarTarget> =
        either {
            val trimmed = rawUrl.trim()
            ensure(trimmed.isNotEmpty()) { invalidAvatarTargetError("Avatar URL must not be blank") }
            ensure(!containsUnsafeChars(trimmed)) { invalidAvatarTargetError("Avatar URL contains disallowed characters") }
            ensure(!containsPathTraversal(trimmed)) { invalidAvatarTargetError("Avatar URL contains disallowed path traversal") }
            ensure(!trimmed.contains('#')) { invalidAvatarTargetError("Avatar URL must not contain fragments") }

            if (trimmed.startsWith("/")) {
                ensure(isSafeRelativeServerPath(trimmed, serverType)) {
                    invalidAvatarTargetError("Avatar path is not a safe relative path")
                }
                return@either AvatarTarget.ServerPath(trimmed)
            }

            val uri =
                Either.catch { URI(trimmed) }.getOrElse {
                    raise(invalidAvatarTargetError("Avatar URL is malformed"))
                }

            val scheme = uri.scheme?.lowercase()
            ensure(scheme == "http" || scheme == "https") {
                invalidAvatarTargetError("Avatar URL scheme is not allowed")
            }
            ensure(uri.rawUserInfo == null && uri.userInfo == null) {
                invalidAvatarTargetError("Avatar URL must not contain userinfo")
            }

            val rawAuthority = uri.rawAuthority
            ensure(!rawAuthority.isNullOrBlank() && !rawAuthority.contains('@')) {
                invalidAvatarTargetError("Avatar URL authority is invalid")
            }

            val host = uri.host?.lowercase()?.trimEnd('.')
            ensure(!host.isNullOrBlank()) {
                invalidAvatarTargetError("Avatar URL host is missing")
            }

            val origin = NormalizedOrigin(scheme = scheme, host = host, port = effectivePort(scheme, uri.port))
            if (origin in currentServerOrigins()) {
                val basePath = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
                val pathWithQuery = uri.rawQuery?.let { query -> "$basePath?$query" }
                val serverPath =
                    if (pathWithQuery != null && isSafeRelativeServerPath(pathWithQuery, serverType)) {
                        pathWithQuery
                    } else {
                        ensure(isSafeRelativeServerPath(basePath, serverType)) {
                            invalidAvatarTargetError("Media server avatar path is not a safe relative path")
                        }
                        basePath
                    }
                return@either AvatarTarget.ServerPath(serverPath)
            }

            ensure(scheme == "https") {
                invalidAvatarTargetError("External avatar URL must use HTTPS")
            }
            ensure(uri.port == -1 || uri.port == HTTPS_DEFAULT_PORT) {
                invalidAvatarTargetError("External avatar URL must use port 443")
            }
            ensure(!isIpLiteral(host)) {
                invalidAvatarTargetError("External avatar host must not be an IP address")
            }
            ensure(isAllowedAvatarUrl(host = host, rawPath = uri.rawPath)) {
                invalidAvatarTargetError("External avatar host is not in the allowlist")
            }

            AvatarTarget.ExternalHttpsUrl(trimmed)
        }

    fun resolveAndValidateRedirectTarget(
        currentUrl: String,
        response: ExternalAvatarHttpResponse,
    ): Either<MiruError.UpstreamUnavailable, String> =
        either {
            val location =
                response.locationHeader
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: raise(
                        MiruError.UpstreamUnavailable(
                            provider = EXTERNAL_AVATAR_PROVIDER,
                            message = "External avatar host returned redirect without Location header",
                        ),
                    )

            ensure(!containsPathTraversal(location)) {
                MiruError.UpstreamUnavailable(
                    provider = EXTERNAL_AVATAR_PROVIDER,
                    message = "External avatar redirect target contains disallowed path traversal",
                )
            }

            val resolvedUrl =
                Either.catch { URI(currentUrl).resolve(location).toString() }.getOrElse { e ->
                    raise(
                        MiruError.UpstreamUnavailable(
                            provider = EXTERNAL_AVATAR_PROVIDER,
                            message = "External avatar host returned malformed redirect Location",
                            cause = e,
                        ),
                    )
                }

            val validatedTarget =
                validateAvatarTarget(resolvedUrl).getOrElse { validationError ->
                    val detail = validationError.fieldErrors["thumbUrl"] ?: validationError.message
                    raise(
                        MiruError.UpstreamUnavailable(
                            provider = EXTERNAL_AVATAR_PROVIDER,
                            message = "External avatar redirect target blocked: $detail",
                        ),
                    )
                }

            val externalTarget =
                validatedTarget as? AvatarTarget.ExternalHttpsUrl
                    ?: raise(
                        MiruError.UpstreamUnavailable(
                            provider = EXTERNAL_AVATAR_PROVIDER,
                            message = "External avatar redirect target must be an allowlisted HTTPS URL",
                        ),
                    )

            externalTarget.url
        }

    fun extractHost(url: String): Either<MiruError.UpstreamUnavailable, String> =
        either {
            Either
                .catch { URI(url).host?.lowercase()?.trimEnd('.') }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
                ?: raise(
                    MiruError.UpstreamUnavailable(
                        provider = EXTERNAL_AVATAR_PROVIDER,
                        message = "External avatar URL is missing a host",
                    ),
                )
        }

    private fun currentServerOrigins(): List<NormalizedOrigin> =
        adapterResolver
            .configuredBaseUrls()
            .mapNotNull { raw -> raw.trim().takeIf { it.isNotEmpty() }?.let(::parseOrigin) }
            .distinct()

    private fun isAllowedAvatarUrl(
        host: String,
        rawPath: String?,
    ): Boolean {
        if (isAllowedAvatarHost(host)) return true
        if (!gravatarPhotonFallbackEnabled) return false
        return host in GRAVATAR_PHOTON_HOSTS &&
            rawPath != null &&
            rawPath.startsWith(PHOTON_PLEX_AVATAR_PREFIX) &&
            !rawPath.contains("//")
    }

    private fun isAllowedAvatarHost(host: String): Boolean {
        if (!HOSTNAME_REGEX.matches(host)) return false
        return host in normalizedAllowedHosts ||
            normalizedAllowedHosts.any { allowed -> host.endsWith(".$allowed") }
    }

    private fun isSafeRelativeServerPath(
        path: String,
        serverType: String? = null,
    ): Boolean {
        if (!path.startsWith("/") || path.startsWith("//")) {
            return false
        }
        val lowered = path.lowercase()
        val hasDisallowedDelimiter =
            path.contains("://") ||
                path.contains('@') ||
                lowered.contains("%2f") ||
                lowered.contains("%5c")
        if (hasDisallowedDelimiter) {
            return false
        }
        return isAllowedRelativeServerImagePath(path, serverType)
    }

    private fun isAllowedRelativeServerImagePath(
        path: String,
        serverType: String?,
    ): Boolean {
        val normalizedType = serverType?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedType != null) {
            adapterResolver.providerForType(normalizedType)?.let { provider ->
                return provider.isAllowedRelativeAvatarPath(path)
            }
        }
        return MediaServerProviderCatalog.isAllowedRelativeAvatarPath(path = path, serverType = normalizedType)
    }

    private fun containsUnsafeChars(value: String): Boolean =
        value.contains('\\') ||
            value.any { ch -> ch.code <= ASCII_SPACE || ch.code == ASCII_DEL }

    private fun containsPathTraversal(value: String): Boolean {
        val lowered = value.lowercase()
        return value.contains("..") ||
            lowered.contains("%2e%2e") ||
            lowered.contains(".%2e") ||
            lowered.contains("%2e.")
    }

    private fun isIpLiteral(host: String): Boolean =
        host.startsWith("[") ||
            host.contains(':') ||
            IPV4_REGEX.matches(host) ||
            host.all { it.isDigit() } ||
            host.startsWith("0x")

    private fun invalidAvatarTargetError(reason: String): MiruError.ValidationError =
        MiruError.ValidationError(
            message = "Invalid avatar URL",
            fieldErrors = mapOf("thumbUrl" to reason),
        )

    private data class NormalizedOrigin(
        val scheme: String,
        val host: String,
        val port: Int,
    )

    private fun parseOrigin(rawUrl: String): NormalizedOrigin? =
        Either
            .catch {
                val uri = URI(rawUrl)
                val scheme = uri.scheme?.lowercase() ?: return@catch null
                val host = uri.host?.lowercase()?.trimEnd('.') ?: return@catch null
                NormalizedOrigin(scheme = scheme, host = host, port = effectivePort(scheme, uri.port))
            }.getOrNull()

    private fun effectivePort(
        scheme: String,
        port: Int,
    ): Int =
        when {
            port > 0 -> port
            scheme == "http" -> HTTP_DEFAULT_PORT
            scheme == "https" -> HTTPS_DEFAULT_PORT
            else -> -1
        }

    private companion object {
        val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
        val HOSTNAME_REGEX = Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*$")
    }
}
