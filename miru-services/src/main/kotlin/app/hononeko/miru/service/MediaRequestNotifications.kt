package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.notification.NotificationTopic
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.notification.UserNotificationKind
import app.hononeko.miru.notification.UserNotificationSeverity
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.DeduplicatedMediaRequest
import app.hononeko.miru.persistence.model.MediaRequestCacheRecord
import app.hononeko.miru.persistence.model.MediaRequestDeduplicator
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.isNoAuth
import app.hononeko.miru.persistence.model.isUnclaimed
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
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
private const val REQUESTS_INLINE_SCOPE = "requests:queue"

private val SKIPPED_NOTIFICATION_STATUSES =
    setOf(
        CanonicalRequestStatus.DECLINED,
        CanonicalRequestStatus.CANCELLED,
    )

private val UNAVAILABLE_TERMINAL_STATUSES =
    setOf(
        CanonicalRequestStatus.DECLINED,
        CanonicalRequestStatus.CANCELLED,
        CanonicalRequestStatus.FAILED,
    )

private val FAILED_SUPPRESSING_STATUSES =
    setOf(
        CanonicalRequestStatus.DECLINED,
        CanonicalRequestStatus.CANCELLED,
        CanonicalRequestStatus.COMPLETED,
    )

internal data class SyncRequestChangeTracker(
    val preSyncRecordsById: Map<String, MediaRequestCacheRecord>,
    val baselineRecordIds: MutableSet<String> = LinkedHashSet(),
    val nonBaselineSyncedIds: MutableSet<String> = LinkedHashSet(),
    val nonBaselineNewIds: MutableSet<String> = LinkedHashSet(),
    val sourceDisplayNames: MutableMap<Pair<String, String>, String> = LinkedHashMap(),
) {
    fun registerSourceDisplayName(
        sourceType: String,
        sourceInstanceId: String,
        displayName: String,
    ) {
        sourceDisplayNames[sourceType.trim().lowercase(Locale.ROOT) to sourceInstanceId] = displayName
    }

    fun recordSyncedSource(
        sourceType: String,
        sourceInstanceId: String,
        displayName: String,
        isBaseline: Boolean,
        records: List<MediaRequestCacheRecord>,
        existingByExternalId: Map<String, MediaRequestCacheRecord>,
    ) {
        registerSourceDisplayName(sourceType, sourceInstanceId, displayName)
        for (record in records) {
            if (isBaseline) {
                baselineRecordIds += record.id
            } else {
                nonBaselineSyncedIds += record.id
                if (record.externalRequestId !in existingByExternalId) {
                    nonBaselineNewIds += record.id
                }
            }
        }
    }
}

internal data class SyncRequestNotificationPlan(
    val createdForWebhook: List<DeduplicatedMediaRequest> = emptyList(),
    val pendingForAdminInApp: List<DeduplicatedMediaRequest> = emptyList(),
    val autoApprovedForAdminInApp: List<DeduplicatedMediaRequest> = emptyList(),
    val failed: List<DeduplicatedMediaRequest> = emptyList(),
    val available: List<DeduplicatedMediaRequest> = emptyList(),
) {
    val isEmpty: Boolean
        get() =
            createdForWebhook.isEmpty() &&
                pendingForAdminInApp.isEmpty() &&
                autoApprovedForAdminInApp.isEmpty() &&
                failed.isEmpty() &&
                available.isEmpty()
}

internal class MediaRequestActorContext(
    val lookup: CanonicalActorIdentityLookup,
    val adminAccountIds: List<String>,
    val activeAccountIds: Set<String>,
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
            authMode: AuthMode = AuthMode.LOCAL,
        ): MediaRequestActorContext {
            val activeAccounts =
                accounts.filter { account ->
                    !account.disabled &&
                        !account.isUnclaimed() &&
                        (authMode == AuthMode.NONE || !account.isNoAuth())
                }
            val activeAccountIds = activeAccounts.mapTo(LinkedHashSet()) { it.id }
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
            return MediaRequestActorContext(
                lookup =
                    CanonicalActorIdentityLookup.from(
                        users = users,
                        mediaUserToAccount = mediaUserToAccount,
                        accounts = accounts,
                    ),
                adminAccountIds = adminAccountIds,
                activeAccountIds = activeAccountIds,
                accountDisplayNamesById = accountDisplayNames,
                accountUsernamesById = accountUsernames,
                userShownNamesById = userShownNames,
                userUsernamesById = userUsernames,
            )
        }
    }
}

internal fun selectRequestNotifications(
    allRecordsAfterSync: List<MediaRequestCacheRecord>,
    tracker: SyncRequestChangeTracker,
): SyncRequestNotificationPlan {
    if (tracker.nonBaselineSyncedIds.isEmpty()) return SyncRequestNotificationPlan()

    val createdForWebhook = mutableListOf<DeduplicatedMediaRequest>()
    val pendingForAdminInApp = mutableListOf<DeduplicatedMediaRequest>()
    val autoApprovedForAdminInApp = mutableListOf<DeduplicatedMediaRequest>()
    val failed = mutableListOf<DeduplicatedMediaRequest>()
    val available = mutableListOf<DeduplicatedMediaRequest>()

    for (dedup in MediaRequestDeduplicator.deduplicate(allRecordsAfterSync)) {
        val postSyncMembers = dedup.allMembers()
        val allIds = postSyncMembers.map { it.id }
        if (allIds.any { it in tracker.baselineRecordIds } || allIds.none { it in tracker.nonBaselineSyncedIds }) {
            continue
        }

        val preSyncMembers = allIds.mapNotNull { tracker.preSyncRecordsById[it] }
        val isNewLogical = preSyncMembers.isEmpty() && allIds.any { it in tracker.nonBaselineNewIds }
        val wasAlreadyFailed = preSyncMembers.isGroupFailed()
        val wasAlreadyAvailable = preSyncMembers.isGroupAvailable()

        val newlyCreated = isNewLogical && postSyncMembers.none { it.requestStatus in SKIPPED_NOTIFICATION_STATUSES }
        val newlyFailed = postSyncMembers.isGroupFailed() && !wasAlreadyFailed
        val newlyAvailable = postSyncMembers.isGroupAvailable() && !wasAlreadyAvailable

        if (newlyCreated) {
            createdForWebhook += dedup
        }
        if (newlyCreated && !newlyFailed && !newlyAvailable) {
            if (dedup.merged.requestStatus == CanonicalRequestStatus.PENDING) {
                pendingForAdminInApp += dedup
            } else {
                autoApprovedForAdminInApp += dedup
            }
        }
        if (newlyFailed) {
            failed += dedup
        }
        if (newlyAvailable) {
            available += dedup
        }
    }

    return SyncRequestNotificationPlan(
        createdForWebhook = createdForWebhook,
        pendingForAdminInApp = pendingForAdminInApp,
        autoApprovedForAdminInApp = autoApprovedForAdminInApp,
        failed = failed,
        available = available,
    )
}

internal fun dispatchMediaRequestNotifications(
    plan: SyncRequestNotificationPlan,
    sourceDisplayNames: Map<Pair<String, String>, String>,
    actorContext: MediaRequestActorContext,
    nowMs: Long,
    userNotificationEmitter: UserNotificationEmitter,
    webhookEmitter: WebhookEmitter,
) {
    if (plan.isEmpty) return

    for (dedup in plan.createdForWebhook) {
        emitWebhookSafely(
            webhookEmitter = webhookEmitter,
            event = buildCreatedWebhookEvent(dedup, sourceDisplayNames, actorContext, nowMs),
            requestId = dedup.primary.id,
        )
    }
    for (dedup in plan.failed) {
        emitWebhookSafely(
            webhookEmitter = webhookEmitter,
            event = buildFailedWebhookEvent(dedup, sourceDisplayNames, actorContext, nowMs),
            requestId = dedup.primary.id,
        )
    }
    for (dedup in plan.available) {
        emitWebhookSafely(
            webhookEmitter = webhookEmitter,
            event = buildAvailableWebhookEvent(dedup, sourceDisplayNames, actorContext, nowMs),
            requestId = dedup.primary.id,
        )
    }

    dispatchAdminNotifications(
        items = plan.pendingForAdminInApp,
        adminAccountIds = actorContext.adminAccountIds,
        nowMs = nowMs,
        userNotificationEmitter = userNotificationEmitter,
        singleSpec = { buildCreatedNotificationSpec(it, sourceDisplayNames, actorContext) },
        burstSpec = ::buildPendingBurstNotificationSpec,
    )
    dispatchAdminNotifications(
        items = plan.autoApprovedForAdminInApp,
        adminAccountIds = actorContext.adminAccountIds,
        nowMs = nowMs,
        userNotificationEmitter = userNotificationEmitter,
        singleSpec = { buildCreatedNotificationSpec(it, sourceDisplayNames, actorContext) },
        burstSpec = ::buildAutoApprovedBurstNotificationSpec,
    )
    dispatchAdminNotifications(
        items = plan.failed,
        adminAccountIds = actorContext.adminAccountIds,
        nowMs = nowMs,
        userNotificationEmitter = userNotificationEmitter,
        singleSpec = { buildFailedNotificationSpec(it, sourceDisplayNames, actorContext) },
        burstSpec = ::buildFailedBurstNotificationSpec,
    )
    dispatchAvailableViewerNotifications(
        items = plan.available,
        sourceDisplayNames = sourceDisplayNames,
        activeAccountIds = actorContext.activeAccountIds,
        nowMs = nowMs,
        userNotificationEmitter = userNotificationEmitter,
    )
}

private fun dispatchAdminNotifications(
    items: List<DeduplicatedMediaRequest>,
    adminAccountIds: List<String>,
    nowMs: Long,
    userNotificationEmitter: UserNotificationEmitter,
    singleSpec: (DeduplicatedMediaRequest) -> RequestNotificationSpec,
    burstSpec: (List<DeduplicatedMediaRequest>) -> RequestNotificationSpec,
) {
    if (items.isEmpty() || adminAccountIds.isEmpty()) return
    val specs =
        if (items.size <= MEDIA_REQUEST_BURST_COALESCE_THRESHOLD) {
            items.map(singleSpec)
        } else {
            listOf(burstSpec(items))
        }
    for (spec in specs) {
        for (adminId in adminAccountIds) {
            emitNotificationSafely(userNotificationEmitter, spec.toNotification(adminId, nowMs))
        }
    }
}

private fun dispatchAvailableViewerNotifications(
    items: List<DeduplicatedMediaRequest>,
    sourceDisplayNames: Map<Pair<String, String>, String>,
    activeAccountIds: Set<String>,
    nowMs: Long,
    userNotificationEmitter: UserNotificationEmitter,
) {
    if (items.isEmpty() || activeAccountIds.isEmpty()) return
    val byAccount =
        items.mapNotNull { dedup ->
            val targetAccountId = dedup.merged.miruAccountId?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
            if (targetAccountId !in activeAccountIds) return@mapNotNull null
            targetAccountId to dedup
        }.groupBy(keySelector = { it.first }, valueTransform = { it.second })

    for ((accountId, accountItems) in byAccount) {
        val specs =
            if (accountItems.size <= MEDIA_REQUEST_BURST_COALESCE_THRESHOLD) {
                accountItems.map { buildAvailableNotificationSpec(it, sourceDisplayNames) }
            } else {
                listOf(buildAvailableBurstNotificationSpec(accountItems))
            }
        for (spec in specs) {
            emitNotificationSafely(userNotificationEmitter, spec.toNotification(accountId, nowMs))
        }
    }
}

private fun emitWebhookSafely(
    webhookEmitter: WebhookEmitter,
    event: WebhookEvent,
    requestId: String,
) {
    Either
        .catch { webhookEmitter.emit(event) }
        .onLeft { err ->
            mediaRequestNotificationsLogger.warn(
                "Failed to emit {} webhook for request '{}': {}",
                event.eventType.eventKey,
                requestId,
                err.message,
            )
        }
}

private fun emitNotificationSafely(
    userNotificationEmitter: UserNotificationEmitter,
    notification: UserNotification,
) {
    Either
        .catch { userNotificationEmitter.emit(notification) }
        .onLeft { err ->
            mediaRequestNotificationsLogger.warn(
                "Failed to emit {} notification for account '{}': {}",
                notification.kind,
                notification.targetAccountId,
                err.message,
            )
        }
}

private data class RequestNotificationSpec(
    val kind: UserNotificationKind,
    val topic: NotificationTopic,
    val severity: UserNotificationSeverity,
    val title: String,
    val detail: String,
    val dedupeKey: String,
    val inlineScope: String? = null,
    val actionHref: String,
    val actionLabel: String,
) {
    fun toNotification(
        accountId: String,
        createdAtMs: Long,
    ): UserNotification =
        UserNotification(
            targetAccountId = accountId,
            kind = kind,
            topic = topic,
            severity = severity,
            title = title,
            detail = detail,
            dedupeKey = dedupeKey,
            inlineScope = inlineScope,
            actionHref = actionHref,
            actionLabel = actionLabel,
            createdAtMs = createdAtMs,
        )
}

private fun buildCreatedWebhookEvent(
    dedup: DeduplicatedMediaRequest,
    sourceDisplayNames: Map<Pair<String, String>, String>,
    actorContext: MediaRequestActorContext,
    nowMs: Long,
): WebhookEvent.MediaRequestCreated {
    val primary = dedup.primary
    val merged = dedup.merged
    val normalizedSourceType = primary.sourceType.trim().lowercase(Locale.ROOT)
    return WebhookEvent.MediaRequestCreated(
        requestId = primary.id,
        externalRequestId = primary.externalRequestId,
        sourceType = normalizedSourceType,
        sourceDisplayName = resolveSourceDisplayName(primary, sourceDisplayNames),
        serverId = resolveServerId(dedup),
        mediaType = merged.mediaType.wireValue,
        title = resolveRawTitle(merged),
        year = merged.year,
        is4k = merged.is4k,
        seasons = merged.seasons,
        requestStatus = merged.requestStatus.wireValue,
        needsApproval = merged.requestStatus == CanonicalRequestStatus.PENDING,
        requesterName = actorContext.resolveRequesterName(merged),
        userId = merged.miruUserId,
        timestampMs = nowMs,
    )
}

private fun buildFailedWebhookEvent(
    dedup: DeduplicatedMediaRequest,
    sourceDisplayNames: Map<Pair<String, String>, String>,
    actorContext: MediaRequestActorContext,
    nowMs: Long,
): WebhookEvent.MediaRequestFailed {
    val primary = dedup.primary
    val merged = dedup.merged
    val normalizedSourceType = primary.sourceType.trim().lowercase(Locale.ROOT)
    return WebhookEvent.MediaRequestFailed(
        requestId = primary.id,
        externalRequestId = primary.externalRequestId,
        sourceType = normalizedSourceType,
        sourceDisplayName = resolveSourceDisplayName(primary, sourceDisplayNames),
        serverId = resolveServerId(dedup),
        mediaType = merged.mediaType.wireValue,
        title = resolveRawTitle(merged),
        year = merged.year,
        is4k = merged.is4k,
        seasons = merged.seasons,
        requestStatus = CanonicalRequestStatus.FAILED.wireValue,
        requesterName = actorContext.resolveRequesterName(merged),
        outcomeReason = resolveOutcomeReason(dedup),
        userId = merged.miruUserId,
        timestampMs = nowMs,
    )
}

private fun buildAvailableWebhookEvent(
    dedup: DeduplicatedMediaRequest,
    sourceDisplayNames: Map<Pair<String, String>, String>,
    actorContext: MediaRequestActorContext,
    nowMs: Long,
): WebhookEvent.MediaRequestAvailable {
    val primary = dedup.primary
    val merged = dedup.merged
    val normalizedSourceType = primary.sourceType.trim().lowercase(Locale.ROOT)
    val requestStatus =
        if (dedup.allMembers().any { it.requestStatus == CanonicalRequestStatus.COMPLETED }) {
            CanonicalRequestStatus.COMPLETED.wireValue
        } else {
            merged.requestStatus.wireValue
        }
    return WebhookEvent.MediaRequestAvailable(
        requestId = primary.id,
        externalRequestId = primary.externalRequestId,
        sourceType = normalizedSourceType,
        sourceDisplayName = resolveSourceDisplayName(primary, sourceDisplayNames),
        serverId = resolveServerId(dedup),
        mediaType = merged.mediaType.wireValue,
        title = resolveRawTitle(merged),
        year = merged.year,
        is4k = merged.is4k,
        seasons = merged.seasons,
        requestStatus = requestStatus,
        requesterName = actorContext.resolveRequesterName(merged),
        userId = merged.miruUserId,
        timestampMs = nowMs,
    )
}

private fun buildCreatedNotificationSpec(
    dedup: DeduplicatedMediaRequest,
    sourceDisplayNames: Map<Pair<String, String>, String>,
    actorContext: MediaRequestActorContext,
): RequestNotificationSpec {
    val primary = dedup.primary
    val merged = dedup.merged
    val needsApproval = merged.requestStatus == CanonicalRequestStatus.PENDING
    val sourceDisplayName = resolveSourceDisplayName(primary, sourceDisplayNames)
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
        kind = UserNotificationKind.MEDIA_REQUEST_RECEIVED,
        topic =
            if (needsApproval) {
                NotificationTopic.MEDIA_REQUESTS_PENDING
            } else {
                NotificationTopic.MEDIA_REQUESTS_AUTO_APPROVED
            },
        severity = UserNotificationSeverity.INFO,
        title = if (needsApproval) "New request: $displayTitle" else "Media requested: $displayTitle",
        detail = detail,
        dedupeKey = "media-request:${primary.id}",
        inlineScope = REQUESTS_INLINE_SCOPE,
        actionHref = "/requests?request=${primary.id}",
        actionLabel = if (needsApproval) "Review" else "View",
    )
}

private fun buildPendingBurstNotificationSpec(notifiable: List<DeduplicatedMediaRequest>): RequestNotificationSpec {
    val count = notifiable.size
    return RequestNotificationSpec(
        kind = UserNotificationKind.MEDIA_REQUEST_RECEIVED,
        topic = NotificationTopic.MEDIA_REQUESTS_PENDING,
        severity = UserNotificationSeverity.INFO,
        title = "$count new media requests awaiting approval",
        detail = "$count awaiting approval · ${formatTitlesSummary(notifiable)}",
        dedupeKey = "media-request-pending:batch:${notifiable.first().primary.id}:$count",
        inlineScope = REQUESTS_INLINE_SCOPE,
        actionHref = "/requests",
        actionLabel = "Review",
    )
}

private fun buildAutoApprovedBurstNotificationSpec(notifiable: List<DeduplicatedMediaRequest>): RequestNotificationSpec {
    val count = notifiable.size
    return RequestNotificationSpec(
        kind = UserNotificationKind.MEDIA_REQUEST_RECEIVED,
        topic = NotificationTopic.MEDIA_REQUESTS_AUTO_APPROVED,
        severity = UserNotificationSeverity.INFO,
        title = "$count new media requests",
        detail = formatTitlesSummary(notifiable),
        dedupeKey = "media-request-auto:batch:${notifiable.first().primary.id}:$count",
        inlineScope = REQUESTS_INLINE_SCOPE,
        actionHref = "/requests",
        actionLabel = "View",
    )
}

private fun buildFailedNotificationSpec(
    dedup: DeduplicatedMediaRequest,
    sourceDisplayNames: Map<Pair<String, String>, String>,
    actorContext: MediaRequestActorContext,
): RequestNotificationSpec {
    val primary = dedup.primary
    val merged = dedup.merged
    val sourceDisplayName = resolveSourceDisplayName(primary, sourceDisplayNames)
    val displayTitle = formatRequestDisplayTitle(merged)
    val requester = actorContext.resolveRequesterName(merged)
    val reason = resolveOutcomeReason(dedup)
    val detail =
        buildString {
            append("Requested by ")
            append(requester)
            append(" · ")
            append(sourceDisplayName)
            if (reason != null) {
                append(" · ")
                append(reason)
            }
        }
    return RequestNotificationSpec(
        kind = UserNotificationKind.MEDIA_REQUEST_FAILED,
        topic = NotificationTopic.MEDIA_REQUESTS_FAILED,
        severity = UserNotificationSeverity.WARNING,
        title = "Request failed: $displayTitle",
        detail = detail,
        dedupeKey = "media-request-failed:${primary.id}",
        inlineScope = REQUESTS_INLINE_SCOPE,
        actionHref = "/requests?request=${primary.id}",
        actionLabel = "Review",
    )
}

private fun buildFailedBurstNotificationSpec(failed: List<DeduplicatedMediaRequest>): RequestNotificationSpec {
    val count = failed.size
    return RequestNotificationSpec(
        kind = UserNotificationKind.MEDIA_REQUEST_FAILED,
        topic = NotificationTopic.MEDIA_REQUESTS_FAILED,
        severity = UserNotificationSeverity.WARNING,
        title = "$count media requests failed",
        detail = formatTitlesSummary(failed),
        dedupeKey = "media-request-failed:batch:${failed.first().primary.id}:$count",
        inlineScope = REQUESTS_INLINE_SCOPE,
        actionHref = "/requests",
        actionLabel = "Review",
    )
}

private fun buildAvailableNotificationSpec(
    dedup: DeduplicatedMediaRequest,
    sourceDisplayNames: Map<Pair<String, String>, String>,
): RequestNotificationSpec {
    val primary = dedup.primary
    val merged = dedup.merged
    val sourceDisplayName = resolveSourceDisplayName(primary, sourceDisplayNames)
    val displayTitle = formatRequestDisplayTitle(merged)
    return RequestNotificationSpec(
        kind = UserNotificationKind.MEDIA_REQUEST_AVAILABLE,
        topic = NotificationTopic.MEDIA_REQUESTS_AVAILABLE,
        severity = UserNotificationSeverity.SUCCESS,
        title = "Now available: $displayTitle",
        detail = "Ready to watch · $sourceDisplayName",
        dedupeKey = "media-request-available:${primary.id}",
        inlineScope = null,
        actionHref = "/profile",
        actionLabel = "View",
    )
}

private fun buildAvailableBurstNotificationSpec(available: List<DeduplicatedMediaRequest>): RequestNotificationSpec {
    val count = available.size
    return RequestNotificationSpec(
        kind = UserNotificationKind.MEDIA_REQUEST_AVAILABLE,
        topic = NotificationTopic.MEDIA_REQUESTS_AVAILABLE,
        severity = UserNotificationSeverity.SUCCESS,
        title = "$count requested titles are ready to watch",
        detail = formatTitlesSummary(available),
        dedupeKey = "media-request-available:batch:${available.first().primary.id}:$count",
        inlineScope = null,
        actionHref = "/profile",
        actionLabel = "View",
    )
}

private fun DeduplicatedMediaRequest.allMembers(): List<MediaRequestCacheRecord> =
    buildList(1 + mirroredPartners.size) {
        add(primary)
        addAll(mirroredPartners)
    }

private fun List<MediaRequestCacheRecord>.isGroupFailed(): Boolean =
    any { it.requestStatus == CanonicalRequestStatus.FAILED } &&
        none { it.requestStatus in FAILED_SUPPRESSING_STATUSES }

private fun List<MediaRequestCacheRecord>.isGroupAvailable(): Boolean =
    isNotEmpty() &&
        none { it.requestStatus in UNAVAILABLE_TERMINAL_STATUSES } &&
        any { it.isAvailableState() }

private fun MediaRequestCacheRecord.isAvailableState(): Boolean =
    requestStatus !in UNAVAILABLE_TERMINAL_STATUSES &&
        (requestStatus == CanonicalRequestStatus.COMPLETED || mediaStatus == CanonicalMediaAvailabilityStatus.AVAILABLE)

private fun resolveSourceDisplayName(
    primary: MediaRequestCacheRecord,
    sourceDisplayNames: Map<Pair<String, String>, String>,
): String {
    val normalizedSourceType = primary.sourceType.trim().lowercase(Locale.ROOT)
    return sourceDisplayNames[normalizedSourceType to primary.sourceInstanceId]
        ?: fallbackSourceDisplayName(normalizedSourceType)
}

private fun resolveServerId(dedup: DeduplicatedMediaRequest): String? =
    dedup.primary.serverId ?: dedup.mirroredPartners.firstNotNullOfOrNull { it.serverId }

private fun resolveRawTitle(merged: MediaRequestCacheRecord): String =
    merged.title?.trim()?.takeIf(String::isNotEmpty) ?: fallbackTitle(merged)

private fun resolveOutcomeReason(dedup: DeduplicatedMediaRequest): String? =
    dedup.primary.detail.outcomeReason?.trim()?.takeIf(String::isNotEmpty)
        ?: dedup.mirroredPartners.firstNotNullOfOrNull { it.detail.outcomeReason?.trim()?.takeIf(String::isNotEmpty) }

private fun formatTitlesSummary(items: List<DeduplicatedMediaRequest>): String {
    val preview =
        items
            .take(BURST_TITLE_PREVIEW_LIMIT)
            .joinToString(", ") { formatRequestDisplayTitle(it.merged) }
    val remainder = items.size - BURST_TITLE_PREVIEW_LIMIT
    return if (remainder > 0) "$preview and $remainder more" else preview
}

private fun formatRequestDisplayTitle(record: MediaRequestCacheRecord): String {
    val base = resolveRawTitle(record)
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
