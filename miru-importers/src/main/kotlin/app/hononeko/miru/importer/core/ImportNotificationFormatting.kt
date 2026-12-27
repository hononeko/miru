package app.hononeko.miru.importer.core

import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationKind
import app.hononeko.miru.notification.UserNotificationSeverity
import java.util.Locale

internal fun formatNotificationCount(
    count: Int,
    singular: String,
    plural: String = "${singular}s",
): String {
    val formatted = String.format(Locale.ROOT, "%,d", count)
    return if (count == 1) "$formatted $singular" else "$formatted $plural"
}

internal fun buildPlayImportDetail(
    imported: Int,
    upgraded: Int = 0,
    dryRun: Boolean = false,
): String {
    val verb = if (dryRun) "would import" else "imported"
    val parts = mutableListOf("${formatNotificationCount(imported, "play")} $verb")
    if (upgraded > 0) {
        parts += "${formatNotificationCount(upgraded, "play")} upgraded"
    }
    return parts.joinToString(", ")
}

@Suppress("LongParameterList")
internal fun buildImportFailureNotification(
    actorAccountId: String?,
    sourceLabel: String,
    sourceParam: String,
    jobId: String,
    failure: BackgroundJobFailure,
    cancelled: Boolean,
): UserNotification? {
    val accountId = actorAccountId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (cancelled) {
        return null
    }
    return UserNotification(
        targetAccountId = accountId,
        kind = UserNotificationKind.IMPORT_FAILED,
        severity = UserNotificationSeverity.ERROR,
        title = "$sourceLabel failed",
        detail = failure.problem.detail,
        dedupeKey = "import:$sourceParam:$jobId",
        inlineScope = "import:$sourceParam",
        actionHref = "/admin?section=import&source=$sourceParam",
        actionLabel = "View import",
        createdAtMs = failure.finishedAtMs,
    )
}
