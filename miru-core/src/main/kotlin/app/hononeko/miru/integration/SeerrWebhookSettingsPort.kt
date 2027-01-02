package app.hononeko.miru.integration

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import java.net.URI
import java.util.Locale

/**
 * Seerr `Notification` bitmask flags (`server/lib/notifications/index.ts`).
 */
object SeerrNotificationTypeFlags {
    const val MEDIA_PENDING: Int = 2
    const val MEDIA_APPROVED: Int = 4
    const val MEDIA_AVAILABLE: Int = 8
    const val MEDIA_FAILED: Int = 16
    const val TEST_NOTIFICATION: Int = 32
    const val MEDIA_DECLINED: Int = 64
    const val MEDIA_AUTO_APPROVED: Int = 128
    const val ISSUE_CREATED: Int = 256
    const val ISSUE_COMMENT: Int = 512
    const val ISSUE_RESOLVED: Int = 1024
    const val ISSUE_REOPENED: Int = 2048
    const val MEDIA_AUTO_REQUESTED: Int = 4096

    const val ALL_REQUEST_EVENTS: Int =
        MEDIA_PENDING or
            MEDIA_APPROVED or
            MEDIA_AVAILABLE or
            MEDIA_FAILED or
            MEDIA_DECLINED or
            MEDIA_AUTO_APPROVED or
            MEDIA_AUTO_REQUESTED

    const val ALL_ISSUE_EVENTS: Int =
        ISSUE_CREATED or
            ISSUE_COMMENT or
            ISSUE_RESOLVED or
            ISSUE_REOPENED

    fun forTopics(
        requestsEnabled: Boolean,
        issuesEnabled: Boolean,
    ): Int {
        var mask = 0
        if (requestsEnabled) mask = mask or ALL_REQUEST_EVENTS
        if (issuesEnabled) mask = mask or ALL_ISSUE_EVENTS
        return mask
    }
}

/**
 * Key/value header pair configured on Seerr's global Webhook notification agent.
 */
data class SeerrWebhookCustomHeader(
    val key: String,
    val value: String,
) {
    override fun toString(): String = "SeerrWebhookCustomHeader(key=$key, value=***)"
}

/**
 * Canonical settings snapshot for Seerr's singleton Webhook notification agent
 * (`/api/v1/settings/notifications/webhook`).
 */
data class SeerrWebhookAgentSettings(
    val enabled: Boolean = false,
    val embedPoster: Boolean = false,
    val types: Int = 0,
    val webhookUrl: String = "",
    val authHeader: String = "",
    val jsonPayload: String = "",
    val customHeaders: List<SeerrWebhookCustomHeader> = emptyList(),
    val supportVariables: Boolean = false,
) {
    override fun toString(): String {
        val redactedUrl =
            if (webhookUrl.isBlank()) {
                ""
            } else {
                val parsed = Either.catch { URI(webhookUrl.trim()) }.getOrNull()
                val scheme = parsed?.scheme?.lowercase(Locale.ROOT)
                val host = parsed?.host?.takeIf(String::isNotBlank)
                if ((scheme == "http" || scheme == "https") && host != null) {
                    val portPart = if (parsed.port > 0) ":${parsed.port}" else ""
                    "$scheme://$host$portPart/***"
                } else {
                    "***"
                }
            }
        return "SeerrWebhookAgentSettings(enabled=$enabled, embedPoster=$embedPoster, types=$types, " +
            "webhookUrl=$redactedUrl, authHeader=${if (authHeader.isNotBlank()) "***" else ""}, " +
            "customHeaders=${customHeaders.size}, supportVariables=$supportVariables)"
    }
}

/**
 * Outcome of triggering Seerr's synchronous `/api/v1/settings/notifications/webhook/test`.
 */
data class SeerrWebhookTestResult(
    val ok: Boolean,
    val message: String? = null,
)

/**
 * Pure outbound port for inspecting, updating, and testing Seerr's global Webhook notification
 * agent (`/api/v1/settings/notifications/webhook{,/test}`).
 */
interface SeerrWebhookSettingsPort {
    suspend fun getWebhookSettings(
        baseUrl: String,
        apiKey: String,
    ): Either<MiruError, SeerrWebhookAgentSettings>

    suspend fun updateWebhookSettings(
        baseUrl: String,
        apiKey: String,
        settings: SeerrWebhookAgentSettings,
    ): Either<MiruError, SeerrWebhookAgentSettings>

    suspend fun testWebhookSettings(
        baseUrl: String,
        apiKey: String,
        settings: SeerrWebhookAgentSettings,
    ): Either<MiruError, SeerrWebhookTestResult>
}
