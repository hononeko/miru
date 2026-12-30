package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.notification.UserNotificationKind
import app.hononeko.miru.notification.UserNotificationSeverity
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.DeduplicatedReportedIssue
import app.hononeko.miru.persistence.model.ReportedIssueCacheRecord
import app.hononeko.miru.persistence.model.ReportedIssueDeduplicator
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.isNoAuth
import app.hononeko.miru.persistence.model.isUnclaimed
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import org.slf4j.LoggerFactory
import java.util.Locale

private val reportedIssueNotificationsLogger =
    LoggerFactory.getLogger("app.hononeko.miru.service.ReportedIssueNotifications")

internal const val REPORTED_ISSUE_BURST_COALESCE_THRESHOLD = 3
private const val ISSUE_BURST_TITLE_PREVIEW_LIMIT = 3
private const val UNKNOWN_REPORTER_LABEL = "Unknown reporter"
private const val ISSUE_INLINE_SCOPE = "issues:queue"

internal data class SyncIssueChangeTracker(
    val preSyncRecordsById: Map<String, ReportedIssueCacheRecord>,
    val baselineRecordIds: MutableSet<String> = LinkedHashSet(),
    val nonBaselineSyncedIds: MutableSet<String> = LinkedHashSet(),
    val nonBaselineNewIds: MutableSet<String> = LinkedHashSet(),
    val sourceDisplayNames: MutableMap<Pair<String, String>, String> = LinkedHashMap(),
    val sourceExternalBaseUrls: MutableMap<Pair<String, String>, String> = LinkedHashMap(),
) {
    fun registerSource(
        sourceType: String,
        sourceInstanceId: String,
        displayName: String,
        externalBaseUrl: String?,
    ) {
        val key = sourceType.trim().lowercase(Locale.ROOT) to sourceInstanceId
        sourceDisplayNames[key] = displayName
        externalBaseUrl?.trim()?.takeIf(String::isNotEmpty)?.let { url ->
            sourceExternalBaseUrls[key] = url
        }
    }

    fun recordSyncedSource(
        sourceType: String,
        sourceInstanceId: String,
        displayName: String,
        externalBaseUrl: String?,
        isBaseline: Boolean,
        records: List<ReportedIssueCacheRecord>,
        existingByExternalId: Map<String, ReportedIssueCacheRecord>,
    ) {
        registerSource(sourceType, sourceInstanceId, displayName, externalBaseUrl)
        for (record in records) {
            if (isBaseline) {
                baselineRecordIds += record.id
            } else {
                nonBaselineSyncedIds += record.id
                if (record.externalIssueId !in existingByExternalId) {
                    nonBaselineNewIds += record.id
                }
            }
        }
    }
}

internal class ReportedIssueActorContext(
    val lookup: CanonicalActorIdentityLookup,
    val adminAccountIds: List<String>,
    private val accountDisplayNamesById: Map<String, String>,
    private val accountUsernamesById: Map<String, String>,
    private val userShownNamesById: Map<String, String>,
    private val userUsernamesById: Map<String, String>,
) {
    fun resolveReporterName(record: ReportedIssueCacheRecord): String =
        record.miruAccountId?.let { accountDisplayNamesById[it] }
            ?: record.miruUserId?.let { userShownNamesById[it] }
            ?: record.miruAccountId?.let { accountUsernamesById[it] }
            ?: record.miruUserId?.let { userUsernamesById[it] }
            ?: record.reporterDisplayName?.trim()?.takeIf(String::isNotEmpty)
            ?: UNKNOWN_REPORTER_LABEL

    companion object {
        fun from(
            users: List<UserRecord>,
            mediaUserToAccount: Map<String, String>,
            accounts: List<AuthAccountRecord>,
            authMode: AuthMode = AuthMode.LOCAL,
        ): ReportedIssueActorContext {
            val activeAccounts =
                accounts.filter { account ->
                    !account.disabled &&
                        !account.isUnclaimed() &&
                        (authMode == AuthMode.NONE || !account.isNoAuth())
                }
            val adminAccountIds =
                activeAccounts
                    .asSequence()
                    .filter { it.role.equals(MiruRole.ADMIN.name, ignoreCase = true) }
                    .map { it.id }
                    .distinct()
                    .toList()
            val accountDisplayNames =
                buildMap(accounts.size) {
                    for (account in accounts) {
                        account.displayName?.trim()?.takeIf(String::isNotEmpty)?.let { put(account.id, it) }
                    }
                }
            val accountUsernames =
                buildMap(accounts.size) {
                    for (account in accounts) {
                        account.username.trim().takeIf(String::isNotEmpty)?.let { put(account.id, it) }
                    }
                }
            val userShownNames =
                buildMap(users.size) {
                    for (user in users) {
                        user.shownName?.trim()?.takeIf(String::isNotEmpty)?.let { put(user.id, it) }
                    }
                }
            val userUsernames =
                buildMap(users.size) {
                    for (user in users) {
                        user.username.trim().takeIf(String::isNotEmpty)?.let { put(user.id, it) }
                    }
                }
            return ReportedIssueActorContext(
                lookup =
                    CanonicalActorIdentityLookup.from(
                        users = users,
                        mediaUserToAccount = mediaUserToAccount,
                        accounts = accounts,
                    ),
                adminAccountIds = adminAccountIds,
                accountDisplayNamesById = accountDisplayNames,
                accountUsernamesById = accountUsernames,
                userShownNamesById = userShownNames,
                userUsernamesById = userUsernames,
            )
        }
    }
}

internal fun selectReportedIssueNotifications(
    allRecordsAfterSync: List<ReportedIssueCacheRecord>,
    tracker: SyncIssueChangeTracker,
): List<DeduplicatedReportedIssue> {
    if (tracker.nonBaselineSyncedIds.isEmpty()) return emptyList()

    val newlyReported = mutableListOf<DeduplicatedReportedIssue>()
    for (dedup in ReportedIssueDeduplicator.deduplicate(allRecordsAfterSync, tracker.sourceExternalBaseUrls)) {
        val postSyncMembers = dedup.allMembers()
        val allIds = postSyncMembers.map { it.id }
        if (allIds.any { it in tracker.baselineRecordIds } || allIds.none { it in tracker.nonBaselineSyncedIds }) {
            continue
        }

        val preSyncMembers = allIds.mapNotNull { tracker.preSyncRecordsById[it] }
        val isNewLogical = preSyncMembers.isEmpty() && allIds.any { it in tracker.nonBaselineNewIds }
        val isGroupOpen =
            postSyncMembers.any { it.status == CanonicalIssueStatus.OPEN } &&
                postSyncMembers.none {
                    it.status == CanonicalIssueStatus.RESOLVED || it.status == CanonicalIssueStatus.DISMISSED
                }
        if (isNewLogical && isGroupOpen) {
            newlyReported += dedup
        }
    }
    return newlyReported
}

internal fun dispatchReportedIssueNotifications(
    newlyReported: List<DeduplicatedReportedIssue>,
    sourceDisplayNames: Map<Pair<String, String>, String>,
    actorContext: ReportedIssueActorContext,
    nowMs: Long,
    userNotificationEmitter: UserNotificationEmitter,
    webhookEmitter: WebhookEmitter,
) {
    if (newlyReported.isEmpty()) return

    for (dedup in newlyReported) {
        emitIssueWebhookSafely(
            webhookEmitter = webhookEmitter,
            event = buildIssueReportedWebhookEvent(dedup, sourceDisplayNames, actorContext, nowMs),
            issueId = dedup.primary.id,
        )
    }

    if (actorContext.adminAccountIds.isEmpty()) return
    val notifications =
        if (newlyReported.size <= REPORTED_ISSUE_BURST_COALESCE_THRESHOLD) {
            newlyReported.map { buildSingleIssueNotificationSpec(it, sourceDisplayNames, actorContext) }
        } else {
            listOf(buildBurstIssueNotificationSpec(newlyReported))
        }
    for (spec in notifications) {
        for (adminId in actorContext.adminAccountIds) {
            emitIssueNotificationSafely(
                userNotificationEmitter = userNotificationEmitter,
                notification =
                    UserNotification(
                        targetAccountId = adminId,
                        kind = UserNotificationKind.MEDIA_ISSUE_REPORTED,
                        severity = UserNotificationSeverity.WARNING,
                        title = spec.title,
                        detail = spec.detail,
                        dedupeKey = spec.dedupeKey,
                        inlineScope = ISSUE_INLINE_SCOPE,
                        actionHref = spec.actionHref,
                        actionLabel = "View",
                        createdAtMs = nowMs,
                    ),
            )
        }
    }
}

private data class IssueNotificationSpec(
    val title: String,
    val detail: String,
    val dedupeKey: String,
    val actionHref: String,
)

private fun buildIssueReportedWebhookEvent(
    dedup: DeduplicatedReportedIssue,
    sourceDisplayNames: Map<Pair<String, String>, String>,
    actorContext: ReportedIssueActorContext,
    nowMs: Long,
): WebhookEvent.MediaIssueReported {
    val primary = dedup.primary
    val merged = dedup.merged
    val normalizedSourceType = primary.sourceType.trim().lowercase(Locale.ROOT)
    return WebhookEvent.MediaIssueReported(
        issueId = primary.id,
        externalIssueId = primary.externalIssueId,
        sourceType = normalizedSourceType,
        sourceDisplayName = resolveIssueSourceDisplayName(primary, sourceDisplayNames),
        serverId = primary.serverId ?: dedup.mirroredPartners.firstNotNullOfOrNull { it.serverId },
        mediaType = merged.mediaType.wireValue,
        title = resolveIssueRawTitle(merged),
        episodeTitle = merged.episodeTitle?.trim()?.takeIf(String::isNotEmpty),
        year = merged.year,
        seasonNumber = merged.seasonNumber,
        episodeNumber = merged.episodeNumber,
        category = merged.category.wireValue,
        status = CanonicalIssueStatus.OPEN.wireValue,
        reportCount = merged.reportCount,
        reporterName = actorContext.resolveReporterName(merged),
        summaryText = merged.summaryText?.trim()?.takeIf(String::isNotEmpty),
        userId = merged.miruUserId,
        timestampMs = nowMs,
    )
}

private fun buildSingleIssueNotificationSpec(
    dedup: DeduplicatedReportedIssue,
    sourceDisplayNames: Map<Pair<String, String>, String>,
    actorContext: ReportedIssueActorContext,
): IssueNotificationSpec {
    val primary = dedup.primary
    val merged = dedup.merged
    val sourceDisplayName = resolveIssueSourceDisplayName(primary, sourceDisplayNames)
    val displayTitle = formatIssueDisplayTitle(merged)
    val categoryLabel = merged.category.wireValue.replaceFirstChar { it.titlecase(Locale.ROOT) }
    val reporter = actorContext.resolveReporterName(merged)
    val detail = "$categoryLabel · Reported by $reporter · $sourceDisplayName"
    return IssueNotificationSpec(
        title = "Issue reported: $displayTitle",
        detail = detail,
        dedupeKey = "media-issue:${primary.id}",
        actionHref = "/issues?issue=${primary.id}",
    )
}

private fun buildBurstIssueNotificationSpec(newlyReported: List<DeduplicatedReportedIssue>): IssueNotificationSpec {
    val count = newlyReported.size
    return IssueNotificationSpec(
        title = "$count new media issues reported",
        detail = formatIssueTitlesSummary(newlyReported),
        dedupeKey = "media-issue:batch:${newlyReported.first().primary.id}:$count",
        actionHref = "/issues",
    )
}

private fun emitIssueWebhookSafely(
    webhookEmitter: WebhookEmitter,
    event: WebhookEvent,
    issueId: String,
) {
    Either
        .catch { webhookEmitter.emit(event) }
        .onLeft { err ->
            reportedIssueNotificationsLogger.warn(
                "Failed to emit {} webhook for issue '{}': {}",
                event.eventType.eventKey,
                issueId,
                err.message,
            )
        }
}

private fun emitIssueNotificationSafely(
    userNotificationEmitter: UserNotificationEmitter,
    notification: UserNotification,
) {
    Either
        .catch { userNotificationEmitter.emit(notification) }
        .onLeft { err ->
            reportedIssueNotificationsLogger.warn(
                "Failed to emit {} notification for account '{}': {}",
                notification.kind,
                notification.targetAccountId,
                err.message,
            )
        }
}

private fun resolveIssueSourceDisplayName(
    primary: ReportedIssueCacheRecord,
    sourceDisplayNames: Map<Pair<String, String>, String>,
): String {
    val normalizedSourceType = primary.sourceType.trim().lowercase(Locale.ROOT)
    return sourceDisplayNames[normalizedSourceType to primary.sourceInstanceId]
        ?: fallbackIssueSourceDisplayName(normalizedSourceType)
}

internal fun fallbackIssueSourceDisplayName(normalizedSourceType: String): String =
    when (normalizedSourceType) {
        "silo" -> "Silo"
        "seerr" -> "Seerr"
        else -> normalizedSourceType.replaceFirstChar { it.titlecase(Locale.ROOT) }
    }

private fun resolveIssueRawTitle(record: ReportedIssueCacheRecord): String =
    record.title?.trim()?.takeIf(String::isNotEmpty) ?: fallbackIssueTitle(record)

internal fun fallbackIssueTitle(record: ReportedIssueCacheRecord): String =
    when {
        record.tmdbId != null -> "${record.mediaType.wireValue.replaceFirstChar { it.titlecase(Locale.ROOT) }} #${record.tmdbId}"
        record.tvdbId != null -> "${record.mediaType.wireValue.replaceFirstChar { it.titlecase(Locale.ROOT) }} #${record.tvdbId}"
        else -> "Issue #${record.externalIssueId}"
    }

private fun formatIssueTitlesSummary(items: List<DeduplicatedReportedIssue>): String {
    val preview =
        items
            .take(ISSUE_BURST_TITLE_PREVIEW_LIMIT)
            .joinToString(", ") { formatIssueDisplayTitle(it.merged) }
    val remainder = items.size - ISSUE_BURST_TITLE_PREVIEW_LIMIT
    return if (remainder > 0) "$preview and $remainder more" else preview
}

private fun formatIssueDisplayTitle(record: ReportedIssueCacheRecord): String {
    val base = resolveIssueRawTitle(record)
    return buildString {
        append(base)
        val season = record.seasonNumber
        val episode = record.episodeNumber
        if (season != null && episode != null) {
            append(" S")
            append(season.toString().padStart(2, '0'))
            append("E")
            append(episode.toString().padStart(2, '0'))
        } else if (season != null) {
            append(" · Season ")
            append(season)
        } else {
            record.year?.let { append(" ($it)") }
        }
    }
}
