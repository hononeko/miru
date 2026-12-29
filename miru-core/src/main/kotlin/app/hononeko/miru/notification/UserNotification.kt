package app.hononeko.miru.notification

import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal

private const val MAX_TITLE_LENGTH = 160
private const val MAX_DETAIL_LENGTH = 320
private const val MAX_ACTION_LABEL_LENGTH = 48
private const val MAX_DEDUPE_KEY_LENGTH = 160
private const val MAX_INLINE_SCOPE_LENGTH = 64
private const val MAX_ACTION_HREF_LENGTH = 256
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F

enum class UserNotificationSeverity(
    val wireValue: String,
) {
    INFO("info"),
    SUCCESS("success"),
    WARNING("warning"),
    ERROR("error"),
}

enum class UserNotificationKind(
    val wireValue: String,
) {
    IMPORT_COMPLETED("import_completed"),
    IMPORT_FAILED("import_failed"),
    RECONCILE_PREVIEW_COMPLETED("reconcile_preview_completed"),
    RECONCILE_PREVIEW_FAILED("reconcile_preview_failed"),
    RECONCILE_APPLY_COMPLETED("reconcile_apply_completed"),
    RECONCILE_APPLY_FAILED("reconcile_apply_failed"),
    LIBRARY_SYNC_COMPLETED("library_sync_completed"),
    LIBRARY_SYNC_FAILED("library_sync_failed"),
    SCHEDULED_JOB_COMPLETED("scheduled_job_completed"),
    SCHEDULED_JOB_FAILED("scheduled_job_failed"),
    BACKUP_CREATED("backup_created"),
    BACKUP_VERIFIED("backup_verified"),
    BACKUP_S3_UPLOADED("backup_s3_uploaded"),
    BACKUP_FAILED("backup_failed"),
    MEDIA_REQUEST_RECEIVED("media_request_received"),
    MEDIA_REQUEST_FAILED("media_request_failed"),
    MEDIA_REQUEST_AVAILABLE("media_request_available"),
    MEDIA_ISSUE_REPORTED("media_issue_reported"),
}

/**
 * Ephemeral, strictly per-account informative notification pushed to an interactive user's
 * active browser sessions over `/api/v1/streams/events` (and, when [channels] includes
 * [NotificationChannel.BROWSER_PUSH], to subscribed Web Push devices) when a background action
 * finishes or fails.
 */
data class UserNotification(
    val id: String = "",
    val targetAccountId: String,
    val kind: UserNotificationKind,
    val severity: UserNotificationSeverity,
    val title: String,
    val detail: String? = null,
    val dedupeKey: String? = null,
    val inlineScope: String? = null,
    val actionHref: String? = null,
    val actionLabel: String? = null,
    val createdAtMs: Long,
    val channels: Set<NotificationChannel> = NotificationCatalog.defaultChannelsFor(kind),
    val topic: NotificationTopic = NotificationCatalog.defaultTopicFor(kind),
) {
    val deliversInApp: Boolean
        get() = NotificationChannel.IN_APP in channels

    val deliversToBrowserPush: Boolean
        get() = NotificationChannel.BROWSER_PUSH in channels
}

/**
 * Non-blocking sink for per-account in-app notifications. Mirrors [app.hononeko.miru.webhook.WebhookEmitter]:
 * emissions must never throw into or stall domain operations.
 */
fun interface UserNotificationEmitter {
    fun emit(notification: UserNotification)

    companion object {
        val Noop: UserNotificationEmitter = UserNotificationEmitter {}
    }
}

/**
 * Returns the acting account ID when this request belongs to an interactive browser session
 * (`SESSION_COOKIE` or `NO_AUTH`), and `null` for machine consumers (`API_KEY`) so automated
 * integrations never spam an admin's interactive browser tabs.
 */
fun MiruPrincipal.interactiveAccountIdOrNull(): String? =
    accountId.trim().takeIf { authSource != AuthSource.API_KEY && it.isNotEmpty() }

internal fun sanitizeNotificationText(
    raw: String?,
    maxLength: Int,
): String? {
    if (raw == null || maxLength <= 0) return null
    val cleaned =
        buildString(raw.length) {
            var lastWasSpace = true
            for (ch in raw) {
                val isControl = ch.code < ASCII_SPACE || ch.code == ASCII_DEL
                if (isControl || ch.isWhitespace()) {
                    if (!lastWasSpace) {
                        append(' ')
                        lastWasSpace = true
                    }
                } else {
                    append(ch)
                    lastWasSpace = false
                }
            }
        }.trim()
    if (cleaned.isEmpty()) return null
    return if (cleaned.length <= maxLength) {
        cleaned
    } else if (maxLength == 1) {
        "…"
    } else {
        cleaned.take(maxLength - 1).trimEnd() + "…"
    }
}

/**
 * Accepts only safe same-origin relative SPA paths (e.g. `/admin#backups`, `/libraries`,
 * `/admin?section=import&source=tautulli`). Rejects protocol-relative URLs (`//`), schemes,
 * control characters, and whitespace.
 */
private fun Char.isForbiddenHrefChar(): Boolean =
    code < ASCII_SPACE || code == ASCII_DEL || isWhitespace() || this == '\\'

internal fun sanitizeNotificationHref(raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_ACTION_HREF_LENGTH } ?: return null
    if (!trimmed.startsWith("/") || trimmed.startsWith("//") || trimmed.startsWith("/\\")) {
        return null
    }
    if (trimmed.any(Char::isForbiddenHrefChar)) {
        return null
    }
    return trimmed
}

fun UserNotification.sanitized(assignedId: String): UserNotification? {
    val accountId = targetAccountId.trim().takeIf { it.isNotEmpty() } ?: return null
    val cleanTitle = sanitizeNotificationText(title, MAX_TITLE_LENGTH) ?: return null
    if (channels.isEmpty()) return null
    val cleanHref = sanitizeNotificationHref(actionHref)
    val cleanLabel = if (cleanHref != null) sanitizeNotificationText(actionLabel, MAX_ACTION_LABEL_LENGTH) else null
    return copy(
        id = assignedId,
        targetAccountId = accountId,
        title = cleanTitle,
        detail = sanitizeNotificationText(detail, MAX_DETAIL_LENGTH),
        dedupeKey = sanitizeNotificationText(dedupeKey, MAX_DEDUPE_KEY_LENGTH),
        inlineScope = sanitizeNotificationText(inlineScope, MAX_INLINE_SCOPE_LENGTH),
        actionHref = cleanHref,
        actionLabel = cleanLabel,
        channels = channels.toSet(),
    )
}
