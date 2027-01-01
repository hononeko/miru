package app.hononeko.miru.http

import app.hononeko.miru.config.CorsOrigin
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.getOrElse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.decodeURLPart
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import java.net.URI

private val SAFE_HTTP_METHODS = setOf(HttpMethod.Get, HttpMethod.Head, HttpMethod.Options)
private const val CSRF_ERROR_MESSAGE = "Cross-origin state-changing request blocked by CSRF protection"

/**
 * Application-wide CSRF guard for state-changing HTTP requests (`POST`, `PUT`, `PATCH`, `DELETE`).
 *
 * Uses Fetch Metadata (`Sec-Fetch-Site`) and `Origin` (with `Referer` fallback) to reject
 * cross-origin and same-site sibling-subdomain browser requests unless explicitly allowlisted
 * via `MIRU_CORS_ALLOWED_ORIGINS`. Requests authenticated via `X-Api-Key` or `Authorization: Bearer`
 * bypass the check because browsers never attach custom auth headers automatically cross-site.
 */
fun Application.installCsrfGuard(
    corsAllowedOrigins: List<String>,
    trustProxyHeaders: Boolean,
) {
    val allowedOrigins = corsAllowedOrigins.mapNotNull { CorsOrigin.parse(it) }
    val plugin =
        createApplicationPlugin(name = "MiruCsrfGuard") {
            onCall { call ->
                if (!shouldEnforceCsrf(call)) return@onCall
                if (!isAllowedCsrfRequest(call, allowedOrigins, trustProxyHeaders)) {
                    call.respondError(MiruError.Forbidden(CSRF_ERROR_MESSAGE))
                }
            }
        }
    install(plugin)
}

internal fun shouldEnforceCsrf(call: ApplicationCall): Boolean {
    if (call.request.httpMethod in SAFE_HTTP_METHODS) return false
    val segments = canonicalizeCsrfPathSegments(call.request.path())
    if (segments.firstOrNull() != "api") return false
    if (isInboundWebhookIngressPath(segments)) return false
    if (!call.request.headers["X-Api-Key"].isNullOrBlank()) return false
    val authHeader = call.request.headers[HttpHeaders.Authorization]?.trim()
    if (authHeader != null && authHeader.startsWith("Bearer ", ignoreCase = true) && authHeader.length > "Bearer ".length) {
        return false
    }
    return true
}

private fun isInboundWebhookIngressPath(segments: List<String>): Boolean =
    segments.size >= 5 &&
        segments[0] == "api" &&
        segments[1] == "v1" &&
        segments[2] == "webhooks" &&
        segments[3] == "inbound" &&
        segments[4].isNotEmpty() &&
        (segments.size == 5 || segments[5] == "issue-tracker")

internal fun isAllowedCsrfRequest(
    call: ApplicationCall,
    allowedOrigins: List<CorsOrigin>,
    trustProxyHeaders: Boolean,
): Boolean {
    val secFetchSite =
        call.request.headers["Sec-Fetch-Site"]
            ?.trim()
            ?.lowercase()
            ?.takeIf { it.isNotEmpty() }
    val originHeader =
        call.request.headers[HttpHeaders.Origin]
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    if (secFetchSite != null) {
        if (secFetchSite == "same-origin" || secFetchSite == "none") return true
        // cross-site, same-site (e.g. sibling subdomain), or unknown: require an explicitly allowlisted CORS origin
        val parsedOrigin = originHeader?.let { CorsOrigin.parse(it) } ?: return false
        return allowedOrigins.any { it.matches(parsedOrigin) }
    }

    if (originHeader != null) {
        if (originHeader.equals("null", ignoreCase = true)) return false
        val parsedOrigin = CorsOrigin.parse(originHeader) ?: return false
        return isOriginAllowedOrSameOrigin(call, parsedOrigin, allowedOrigins, trustProxyHeaders)
    }

    val refererHeader =
        call.request.headers[HttpHeaders.Referrer]
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return true
    val refererOrigin = extractOriginFromUrl(refererHeader) ?: return false
    return isOriginAllowedOrSameOrigin(call, refererOrigin, allowedOrigins, trustProxyHeaders)
}

private fun isOriginAllowedOrSameOrigin(
    call: ApplicationCall,
    candidate: CorsOrigin,
    allowedOrigins: List<CorsOrigin>,
    trustProxyHeaders: Boolean,
): Boolean {
    if (allowedOrigins.any { it.matches(candidate) }) return true
    val targetOrigin = resolveTargetOrigin(call, trustProxyHeaders) ?: return false
    return targetOrigin.matches(candidate)
}

internal fun resolveTargetOrigin(
    call: ApplicationCall,
    trustProxyHeaders: Boolean,
): CorsOrigin? {
    val scheme = resolveRequestScheme(call, trustProxyHeaders)
    val hostWithPort = resolveRequestHost(call, trustProxyHeaders) ?: return null
    return CorsOrigin.parse("$scheme://$hostWithPort")
}

private fun resolveRequestScheme(
    call: ApplicationCall,
    trustProxyHeaders: Boolean,
): String {
    if (trustProxyHeaders) {
        val forwardedProto =
            extractRightmostHeaderToken(call.request.headers.getAll("X-Forwarded-Proto"))
                ?: extractRightmostForwardedParam(call.request.headers.getAll(HttpHeaders.Forwarded), "proto")
        val validProto =
            forwardedProto != null &&
                (forwardedProto.equals("http", ignoreCase = true) || forwardedProto.equals("https", ignoreCase = true))
        if (validProto) {
            return forwardedProto.lowercase()
        }
    }
    return call.request.local.scheme.lowercase()
}

private fun resolveRequestHost(
    call: ApplicationCall,
    trustProxyHeaders: Boolean,
): String? {
    if (trustProxyHeaders) {
        val forwardedHost =
            extractRightmostHeaderToken(call.request.headers.getAll("X-Forwarded-Host"))
                ?: extractRightmostForwardedParam(call.request.headers.getAll(HttpHeaders.Forwarded), "host")
        if (!forwardedHost.isNullOrBlank()) return forwardedHost
    }
    val hostHeader = call.request.headers[HttpHeaders.Host]?.trim()?.takeIf { it.isNotEmpty() }
    if (hostHeader != null) return hostHeader
    val localHost = call.request.local.serverHost.trim().takeIf { it.isNotEmpty() } ?: return null
    val localPort = call.request.local.serverPort
    return if (localPort > 0) "$localHost:$localPort" else localHost
}

internal fun extractRightmostHeaderToken(headerValues: List<String>?): String? =
    headerValues
        ?.asSequence()
        ?.flatMap { it.split(',').asSequence() }
        ?.map { it.trim() }
        ?.lastOrNull { it.isNotEmpty() }

internal fun extractRightmostForwardedParam(
    headerValues: List<String>?,
    paramName: String,
): String? {
    val prefix = "$paramName="
    return headerValues
        ?.asSequence()
        ?.flatMap { it.split(',').asSequence() }
        ?.mapNotNull { entry ->
            entry
                .split(';')
                .asSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith(prefix, ignoreCase = true) }
                ?.substring(prefix.length)
                ?.trim()
                ?.trim('"')
                ?.takeIf { it.isNotEmpty() }
        }?.lastOrNull()
}

private fun canonicalizeCsrfPathSegments(rawPath: String): List<String> {
    val resolved = ArrayList<String>()
    for (rawSegment in rawPath.trim().split('/')) {
        if (rawSegment.isEmpty()) continue
        val decoded = Either.catch { rawSegment.decodeURLPart() }.getOrElse { rawSegment }
        when (decoded) {
            "", "." -> Unit
            ".." -> if (resolved.isNotEmpty()) resolved.removeAt(resolved.lastIndex)
            else -> resolved += decoded
        }
    }
    return resolved
}

private fun extractOriginFromUrl(rawUrl: String): CorsOrigin? {
    val uri = Either.catch { URI(rawUrl) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    val host = uri.host?.lowercase() ?: return null
    val portSuffix = if (uri.port > 0) ":${uri.port}" else ""
    return CorsOrigin.parse("$scheme://$host$portSuffix")
}
