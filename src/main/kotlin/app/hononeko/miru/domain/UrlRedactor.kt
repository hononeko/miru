package app.hononeko.miru.domain

import arrow.core.Either
import java.net.URI

/** Pure URL redaction helper stripping credentials, query strings, and fragments for safe logging/toString. */
object UrlRedactor {
    private val USERINFO_AUTHORITY_REGEX = Regex("""(https?://)([^/@]+)@""")

    fun redactUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return Either
            .catch {
                val uri = URI(trimmed)
                val scheme = uri.scheme
                val host = uri.host
                if (scheme.isNullOrBlank() || host.isNullOrBlank()) {
                    redactFallbackUrl(trimmed)
                } else {
                    buildString {
                        append(scheme).append("://")
                        if (!uri.rawUserInfo.isNullOrEmpty()) {
                            append("***@")
                        }
                        append(host)
                        if (uri.port != -1) {
                            append(':').append(uri.port)
                        }
                        append(uri.rawPath.orEmpty())
                        if (!uri.rawQuery.isNullOrEmpty()) {
                            append("?***")
                        }
                    }
                }
            }.fold(
                ifLeft = { redactFallbackUrl(trimmed) },
                ifRight = { it },
            )
    }

    private fun redactFallbackUrl(raw: String): String {
        val noFragment = raw.substringBefore('#')
        val queryIdx = noFragment.indexOf('?')
        val beforeQuery = if (queryIdx >= 0) noFragment.substring(0, queryIdx) else noFragment
        val redactedAuthority = beforeQuery.replace(USERINFO_AUTHORITY_REGEX, "$1***@")
        return if (queryIdx >= 0) "$redactedAuthority?***" else redactedAuthority
    }
}
