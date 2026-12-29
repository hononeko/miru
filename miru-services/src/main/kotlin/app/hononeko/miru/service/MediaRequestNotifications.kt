package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.notification.UserNotificationKind
import app.hononeko.miru.notification.UserNotificationSeverity
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.DeduplicatedMediaRequest
import app.hononeko.miru.persistence.model.MediaRequestCacheRecord
import app.hononeko.miru.persistence.model.MediaRequestDeduplicator
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.isUnclaimed
import app.hononeko.miru.requests.CanonicalRequestStatus
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import org.slf4j.LoggerFactory
import java.util.Locale

private val mediaRequestNotificationsLogger = LoggerFactory.getLogger("app.hononeko.miru.service.MediaRequestNotifications")

internal const val MEDIA_REQUEST_BURST_COALESCE_THRESHOLD = 3
private const val BURST_TITLE_PREVIEW_LIMIT = 3
private const val UNKNOWN_REQUESTER_LABEL = "Unknown requester"

private val SKIPPED_NOTIFICATION_STATUSES =
    setOf(
        CanonicalRequestStatus.DECLINED,
        CanonicalRequestStatus.CANCELLED,
    )

internal data class SyncNewRequestTracker(
    val preSyncRecordIds: Set<String>,
    val baselineNewIds: MutableSet<String> = LinkedHashSet(),
    val nonBaselineNewIds: MutableSet<String> = LinkedHashSet(),
    val sourceDisplayNames: MutableMap<Pair<String, String>, String> = LinkedHashMap(),
) {
    fun recordNewIds(
        sourceType: String,
        sourceInstanceId: String,
        displayName: String,
        isBaseline: Boolean,
        records: List<MediaRequestCacheRecord>,
        existingByExternalId: Map<String, MediaRequestCacheRecord>,
    ) {
        val key = sourceType.trim().lowercase(Locale.ROOT) to sourceInstanceId
        sourceDisplayNames[key] = displayName
        val target = if (isBaseline) baselineNewIds else nonBaselineNewIds
        for (record in records) {
            if (record.externalRequestId !in existingByExternalId) {
                target += record.id
            }
        }
    }
}

internal class MediaRequestActorContext(
    val lookup: CanonicalActorIdentityLookup,
    val adminAccountIds: List<String>,
    private val accountDisplayNamesById: Map<String, String>,
    private val accountUsernamesById: Map<String, String>,
    private val userShownNamesById: Map<String, String>,
    private val userUsernamesById: Map<String, String>,
) {
    fun resolveRequesterName(record: MediaRequestCacheRecord): String =
        record.miruAccountId?.let { accountDisplayNamesById[it] }
            ?: record.miruUserId?.let { userShownNamesById[it] }
            ?: record.miruAccountId?.let { accountUsernamesById[it] }
            ?: record.miruUserId?.let { userUsernamesById[it] }
            ?: record.requesterDisplayName?.trim()?.takeIf(String::isNotEmpty)
            ?: UNKNOWN_REQUESTER_LABEL

    companion object {
        fun from(
            users: List<UserRecord>,
            mediaUserToAccount: Map<String, String>,
            accounts: List<AuthAccountRecord>,
        ): MediaRequestActorContext {
            val adminAccountIds =
                accounts
                    .asSequence()
                    .filter { account ->
                        account.role.equals(MiruRole.ADMIN.name, ignoreCase = true) &&
                            !account.disabled &&
                            !account.isUnclaimed()
                    }.map { it.id }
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
            return MediaRequestActorContext(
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

internal fun selectNewNotifiableRequests(
    allRecordsAfterSync: List<MediaRequestCacheRecord>,
    tracker: SyncNewRequestTracker,
): List<DeduplicatedMediaRequest> {
    if (tracker.nonBaselineNewIds.isEmpty()) return emptyList()
    return MediaRequestDeduplicator
        .deduplicate(allRecordsAfterSync)
        .filter { dedup ->
            val allIds = buildList(1 + dedup.mirroredPartners.size) {
                add(dedup.primary.id)
                for (partner in dedup.mirroredPartners) {
                    add(partner.id)
                }
            }
            allIds.none { it in tracker.preSyncRecordIds } &&
                allIds.none { it in tracker.baselineNewIds } &&
                allIds.any { it in tracker.nonBaselineNewIds } &&
                dedup.merged.requestStatus !in SKIPPED_NOTIFICATION_STATUSES
        }
}

internal fun dispatchNewMediaRequestNotifications(
    notifiable: List<DeduplicatedMediaRequest>,
    sourceDisplayNames: Map<Pair<String, String>, String>,
    actorContext: MediaRequestActorContext,
    nowMs: Long,
    userNotificationEmitter: UserNotificationEmitter,
    webhookEmitter: WebhookEmitter,
) {
    if (notifiable.isEmpty()) return

    for (dedup in notifiable) {
        val event = buildWebhookEvent(dedup, sourceDisplayNames, actorContext, nowMs)
        Either
            .catch { webhookEmitter.emit(event) }
            .onLeft { err ->
                mediaRequestNotificationsLogger.warn(
                    "Failed to emit media_request.created webhook for request '{}': {}",
                    dedup.primary.id,
                    err.message,
                )
            }
    }

    if (actorContext.adminAccountIds.isEmpty()) return

    val notifications =
        if (notifiable.size <= MEDIA_REQUEST_BURST_COALESCE_THRESHOLD) {
            notifiable.flatMap { dedup ->
                val spec = buildSingleNotificationSpec(dedup, sourceDisplayNames, actorContext)
                actorContext.adminAccountIds.map { adminId -> spec.toNotification(adminId, nowMs) }
            }
        } else {
            val spec = buildBurstNotificationSpec(notifiable)
            actorContext.adminAccountIds.map { adminId -> spec.toNotification(adminId, nowMs) }
        }

    for (notification in notifications) {
        Either
            .catch { userNotificationEmitter.emit(notification) }
            .onLeft { err ->
                mediaRequestNotificationsLogger.warn(
                    "Failed to emit MEDIA_REQUEST_RECEIVED notification for account '{}': {}",
                    notification.targetAccountId,
                    err.message,
                )
            }
    }
}

private data class RequestNotificationSpec(
    val title: String,
    val detail: String,
    val dedupeKey: String,
    val actionHref: String,
    val actionLabel: String,
) {
    fun toNotification(
        accountId: String,
        createdAtMs: Long,
    ): UserNotification =
        UserNotification(
            targetAccountId = accountId,
            kind = UserNotificationKind.MEDIA_REQUEST_RECEIVED,
            severity = UserNotificationSeverity.INFO,
            title = title,
            detail = detail,
            dedupeKey = dedupeKey,
            actionHref = actionHref,
            actionLabel = actionLabel,
            createdAtMs = createdAtMs,
        )
}

private fun buildWebhookEvent(
    dedup: DeduplicatedMediaRequest,
    sourceDisplayNames: Map<Pair<String, String>, String>,
    actorContext: MediaRequestActorContext,
    nowMs: Long,
): WebhookEvent.MediaRequestCreated {
    val primary = dedup.primary
    val merged = dedup.merged
    val normalizedSourceType = primary.sourceType.trim().lowercase(Locale.ROOT)
    val sourceDisplayName =
        sourceDisplayNames[normalizedSourceType to primary.sourceInstanceId]
            ?: fallbackSourceDisplayName(normalizedSourceType)
    val effectiveServerId = primary.serverId ?: dedup.mirroredPartners.firstNotNullOfOrNull { it.serverId }
    val rawTitle = merged.title?.trim()?.takeIf(String::isNotEmpty) ?: fallbackTitle(merged)
    val needsApproval = merged.requestStatus == CanonicalRequestStatus.PENDING
    return WebhookEvent.MediaRequestCreated(
        requestId = primary.id,
        externalRequestId = primary.externalRequestId,
        sourceType = normalizedSourceType,
        sourceDisplayName = sourceDisplayName,
        serverId = effectiveServerId,
        mediaType = merged.mediaType.wireValue,
        title = rawTitle,
        year = merged.year,
        is4k = merged.is4k,
        seasons = merged.seasons,
        requestStatus = merged.requestStatus.wireValue,
        needsApproval = needsApproval,
        requesterName = actorContext.resolveRequesterName(merged),
        userId = merged.miruUserId,
        timestampMs = nowMs,
    )
}

private fun buildSingleNotificationSpec(
    dedup: DeduplicatedMediaRequest,
    sourceDisplayNames: Map<Pair<String, String>, String>,
    actorContext: MediaRequestActorContext,
): RequestNotificationSpec {
    val primary = dedup.primary
    val merged = dedup.merged
    val needsApproval = merged.requestStatus == CanonicalRequestStatus.PENDING
    val normalizedSourceType = primary.sourceType.trim().lowercase(Locale.ROOT)
    val sourceDisplayName =
        sourceDisplayNames[normalizedSourceType to primary.sourceInstanceId]
            ?: fallbackSourceDisplayName(normalizedSourceType)
    val displayTitle = formatRequestDisplayTitle(merged)
    val requester = actorContext.resolveRequesterName(merged)
    val detail =
        buildString {
            append("Requested by ")
            append(requester)
            append(" · ")
            append(sourceDisplayName)
            if (needsApproval) {
                append(" · Needs approval")
            }
        }
    return RequestNotificationSpec(
        title = if (needsApproval) "New request: $displayTitle" else "Media requested: $displayTitle",
        detail = detail,
        dedupeKey = "media-request:${primary.id}",
        actionHref = "/requests?request=${primary.id}",
        actionLabel = if (needsApproval) "Review" else "View",
    )
}

private fun buildBurstNotificationSpec(notifiable: List<DeduplicatedMediaRequest>): RequestNotificationSpec {
    val count = notifiable.size
    val pendingCount = notifiable.count { it.merged.requestStatus == CanonicalRequestStatus.PENDING }
    val preview =
        notifiable
            .take(BURST_TITLE_PREVIEW_LIMIT)
            .joinToString(", ") { formatRequestDisplayTitle(it.merged) }
    val remainder = count - BURST_TITLE_PREVIEW_LIMIT
    val titlesSummary = if (remainder > 0) "$preview and $remainder more" else preview
    val detail =
        if (pendingCount > 0) {
            "$pendingCount awaiting approval · $titlesSummary"
        } else {
            titlesSummary
        }
    return RequestNotificationSpec(
        title = "$count new media requests",
        detail = detail,
        dedupeKey = "media-request:batch:${notifiable.first().primary.id}:$count",
        actionHref = "/requests",
        actionLabel = if (pendingCount > 0) "Review" else "View",
    )
}

private fun formatRequestDisplayTitle(record: MediaRequestCacheRecord): String {
    val base = record.title?.trim()?.takeIf(String::isNotEmpty) ?: fallbackTitle(record)
    return buildString {
        append(base)
        record.year?.let { append(" ($it)") }
        if (record.is4k) {
            append(" · 4K")
        }
    }
}

private fun fallbackSourceDisplayName(normalizedSourceType: String): String =
    when (normalizedSourceType) {
        "silo" -> "Silo"
        "seerr" -> "Seerr"
        else -> normalizedSourceType.replaceFirstChar { it.titlecase(Locale.ROOT) }
    }
