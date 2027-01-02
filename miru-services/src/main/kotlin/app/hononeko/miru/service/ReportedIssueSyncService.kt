package app.hononeko.miru.service

import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalExternalUrl
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueSourceRegistry
import app.hononeko.miru.issues.CanonicalIssueSourceStatus
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.issues.CanonicalMediaIssue
import app.hononeko.miru.issues.CanonicalMediaIssueDetail
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.persistence.model.ReportedIssueCacheRecord
import app.hononeko.miru.persistence.model.ReportedIssueDetailPayload
import app.hononeko.miru.persistence.model.ReportedIssueEntityMetadata
import app.hononeko.miru.persistence.model.ReportedIssueSourceSettingsRecord
import app.hononeko.miru.persistence.model.ReportedIssueSourceStatusRecord
import app.hononeko.miru.persistence.model.locallyEnabledIssueSourceKeys
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.ReportedIssueRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.webhook.WebhookEmitter
import arrow.core.Either
import arrow.core.left
import arrow.core.raise.either
import arrow.core.right
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.Locale
import java.util.UUID

private val reportedIssueSyncLogger = LoggerFactory.getLogger(ReportedIssueSyncService::class.java)
private const val DEFAULT_REPORTED_ISSUE_SYNC_MAX_PAGES = 100
private const val DEFAULT_MAX_DETAIL_FETCHES_PER_SOURCE = 100
private const val MAX_ISSUE_ERROR_LEN = 240

/**
 * Per-source outcome of one [ReportedIssueSyncService] run.
 */
data class ReportedIssueSourceSyncOutcome(
    val sourceType: String,
    val sourceInstanceId: String,
    val displayName: String,
    val accessMode: CanonicalAccessMode,
    val syncedCount: Int = 0,
    val detailsFetched: Int = 0,
    val matchedMediaCount: Int = 0,
    val matchedUserCount: Int = 0,
    val prunedCount: Int = 0,
    val pagesFetched: Int = 0,
    val skipped: Boolean = false,
    val error: String? = null,
) {
    val failed: Boolean
        get() = error != null
}

/**
 * Aggregate summary of a multi-source [ReportedIssueSyncService] run.
 */
data class ReportedIssueSyncSummary(
    val syncedCount: Int = 0,
    val detailsFetched: Int = 0,
    val matchedMediaCount: Int = 0,
    val matchedUserCount: Int = 0,
    val prunedCount: Int = 0,
    val pagesFetched: Int = 0,
    val sourcesAttempted: Int = 0,
    val sourcesSucceeded: Int = 0,
    val sourcesFailed: Int = 0,
    val skippedReason: String? = null,
    val sourceOutcomes: List<ReportedIssueSourceSyncOutcome> = emptyList(),
) {
    fun formatJobSummary(): String {
        if (skippedReason != null) return skippedReason
        val issueWord = if (syncedCount == 1) "issue" else "issues"
        val srcWord = if (sourcesSucceeded == 1) "source" else "sources"
        val base =
            "Synced $syncedCount reported $issueWord across $sourcesSucceeded $srcWord " +
                "($matchedMediaCount matched media, $matchedUserCount matched reporters)"
        val withPruned = if (prunedCount > 0) "$base, pruned $prunedCount removed" else base
        return if (sourcesFailed > 0) "$withPruned ($sourcesFailed failed)" else withPruned
    }
}

/**
 * Provider-agnostic reported media issues sync service consuming [CanonicalIssueSourceRegistry]
 * exclusively (zero vendor branching). Isolates per-source failures, degrades gracefully on
 * `COUNTS_ONLY` / `INSUFFICIENT_SCOPE`, caches unchanged issue detail payloads to avoid redundant
 * upstream calls, resolves media entities and reporters against Miru's graph/users, extracts
 * `playback_session_id`, prunes deleted upstream issues, and dispatches deduplicated admin alerts
 * and webhooks for newly discovered open issues (MRU-296).
 */
class ReportedIssueSyncService(
    private val sourceRegistry: CanonicalIssueSourceRegistry,
    private val reportedIssueRepository: ReportedIssueRepository,
    private val mediaGraphReadRepository: MediaGraphReadRepository,
    private val userRepository: UserRepository,
    private val authAccountRepository: AuthAccountRepository,
    private val transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    private val pageSize: Int = CanonicalIssueProvider.DEFAULT_PAGE_SIZE,
    private val maxPages: Int = DEFAULT_REPORTED_ISSUE_SYNC_MAX_PAGES,
    private val maxDetailFetchesPerSource: Int = DEFAULT_MAX_DETAIL_FETCHES_PER_SOURCE,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val userNotificationEmitter: UserNotificationEmitter = UserNotificationEmitter.Noop,
    private val webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    private val authMode: AuthMode = AuthMode.LOCAL,
) {
    private val syncMutex = Mutex()

    suspend fun runScheduledSync(): Either<MiruError, String> =
        syncAll().fold(
            ifLeft = { it.left() },
            ifRight = { summary ->
                if (summary.sourcesAttempted > 0 && summary.sourcesSucceeded == 0 && summary.sourcesFailed > 0) {
                    val firstErr =
                        summary.sourceOutcomes.firstNotNullOfOrNull { it.error }
                            ?: "All reported issue sources failed to sync"
                    MiruError
                        .UpstreamUnavailable(
                            provider = "reported_issues",
                            message = firstErr,
                        ).left()
                } else {
                    Either.Right(summary.formatJobSummary())
                }
            },
        )

    suspend fun syncAll(): Either<MiruError, ReportedIssueSyncSummary> {
        if (!syncMutex.tryLock()) {
            return MiruError.Conflict("Reported issues sync is already running").left()
        }
        return try {
            syncProvidersLocked(targetSource = null)
        } finally {
            syncMutex.unlock()
        }
    }

    /**
     * Synchronizes a single `(sourceType, sourceInstanceId)` reported issue provider while
     * preserving cross-source mirror deduplication and baseline protection across sibling providers.
     */
    suspend fun syncSource(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError, ReportedIssueSyncSummary> {
        if (!syncMutex.tryLock()) {
            return MiruError.Conflict("Reported issues sync is already running").left()
        }
        return try {
            syncProvidersLocked(targetSource = sourceType.trim().lowercase(Locale.ROOT) to sourceInstanceId.trim())
        } finally {
            syncMutex.unlock()
        }
    }

    /**
     * Runs a full reported issue sync, suspending on [syncMutex] until any currently active sync
     * finishes rather than returning [MiruError.Conflict]. Intended for inbound webhook handlers so
     * nudges arriving during an active sync are never discarded regardless of sync duration.
     *
     * Caller cancellation unblocks waiting immediately; [shouldProceedAfterWait] allows lifecycle
     * shutdown to skip launching a fresh pass if stopping began while waiting.
     */
    suspend fun syncAllAfterActive(
        shouldProceedAfterWait: () -> Boolean = { true },
    ): Either<MiruError, ReportedIssueSyncSummary> =
        syncMutex.withLock {
            if (!shouldProceedAfterWait()) {
                ReportedIssueSyncSummary(skippedReason = "Skipped follow-up reported issues sync while stopping").right()
            } else {
                syncProvidersLocked(targetSource = null)
            }
        }

    /**
     * Runs a targeted single-source reported issues sync after any active sync completes, without
     * polling unrelated connected sources.
     */
    suspend fun syncSourceAfterActive(
        sourceType: String,
        sourceInstanceId: String,
        shouldProceedAfterWait: () -> Boolean = { true },
    ): Either<MiruError, ReportedIssueSyncSummary> =
        syncMutex.withLock {
            if (!shouldProceedAfterWait()) {
                ReportedIssueSyncSummary(skippedReason = "Skipped follow-up reported issues sync while stopping").right()
            } else {
                syncProvidersLocked(targetSource = sourceType.trim().lowercase(Locale.ROOT) to sourceInstanceId.trim())
            }
        }

    private suspend fun syncProvidersLocked(
        targetSource: Pair<String, String>?,
    ): Either<MiruError, ReportedIssueSyncSummary> =
        either {
            val allProviders = sourceRegistry.listSources().bind()
            if (allProviders.isEmpty()) {
                return@either ReportedIssueSyncSummary(skippedReason = "No reported issue sources configured")
            }

            val providers =
                if (targetSource == null) {
                    allProviders
                } else {
                    val (targetType, targetInstanceId) = targetSource
                    val matched =
                        allProviders.filter { provider ->
                            provider.source.providerType.equals(targetType, ignoreCase = true) &&
                                provider.source.instanceId == targetInstanceId
                        }
                    if (matched.isEmpty()) {
                        return@either ReportedIssueSyncSummary(
                            skippedReason = "Reported issue source '$targetType:$targetInstanceId' is not configured",
                        )
                    }
                    matched
                }

            val actorContext = buildActorContext().bind()
            val allSourceSettings = reportedIssueRepository.findAllSourceSettings().bind()
            val activeSourceKeys = locallyEnabledIssueSourceKeys(allProviders, allSourceSettings)
            val initialAllRecords = reportedIssueRepository.findAll().bind()
            val existingBySource =
                initialAllRecords.groupBy { it.sourceType.trim().lowercase(Locale.ROOT) to it.sourceInstanceId }
            val preSyncRecordsById =
                initialAllRecords
                    .asSequence()
                    .filter { (it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId) in activeSourceKeys }
                    .associateBy { it.id }
            val tracker = SyncIssueChangeTracker(preSyncRecordsById = preSyncRecordsById)
            for (provider in allProviders) {
                val source = provider.source
                tracker.registerSource(
                    sourceType = source.providerType,
                    sourceInstanceId = source.instanceId,
                    displayName = source.displayName,
                    externalBaseUrl = source.validatedExternalBaseUrl,
                )
            }

            val outcomes = ArrayList<ReportedIssueSourceSyncOutcome>(providers.size)
            for (provider in providers) {
                val sourceKey = provider.source.providerType.trim().lowercase(Locale.ROOT) to provider.source.instanceId
                val outcome =
                    syncSingleSource(
                        provider = provider,
                        actorLookup = actorContext.lookup,
                        tracker = tracker,
                        existingSourceRecords = existingBySource[sourceKey].orEmpty(),
                    ).bind()
                outcomes += outcome
            }

            if (tracker.nonBaselineSyncedIds.isNotEmpty()) {
                notifyIssueChangesBestEffort(tracker, actorContext, activeSourceKeys)
            }

            val nonSkipped = outcomes.filterNot { it.skipped }
            val skippedReason =
                if (nonSkipped.isEmpty()) {
                    "All configured reported issue sources are disabled"
                } else {
                    null
                }

            ReportedIssueSyncSummary(
                syncedCount = outcomes.sumOf { it.syncedCount },
                detailsFetched = outcomes.sumOf { it.detailsFetched },
                matchedMediaCount = outcomes.sumOf { it.matchedMediaCount },
                matchedUserCount = outcomes.sumOf { it.matchedUserCount },
                prunedCount = outcomes.sumOf { it.prunedCount },
                pagesFetched = outcomes.sumOf { it.pagesFetched },
                sourcesAttempted = nonSkipped.size,
                sourcesSucceeded = nonSkipped.count { !it.failed },
                sourcesFailed = nonSkipped.count { it.failed },
                skippedReason = skippedReason,
                sourceOutcomes = outcomes,
            )
        }

    private data class FetchedIssuePages(
        val issues: List<CanonicalMediaIssue>,
        val pagesFetched: Int,
        val truncated: Boolean,
    )

    private suspend fun syncSingleSource(
        provider: CanonicalIssueProvider,
        actorLookup: CanonicalActorIdentityLookup,
        tracker: SyncIssueChangeTracker,
        existingSourceRecords: List<ReportedIssueCacheRecord>,
    ): Either<MiruError, ReportedIssueSourceSyncOutcome> =
        either {
            val source = provider.source
            val existingStatus = reportedIssueRepository.findSourceStatus(source.providerType, source.instanceId).bind()
            val sourceSettings = reportedIssueRepository.findSourceSettings(source.providerType, source.instanceId).bind()
            val locallyEnabled =
                if (source.serverId != null) {
                    provider.isEnabled && sourceSettings?.enabled != false
                } else {
                    provider.isEnabled
                }
            if (!locallyEnabled) {
                // Record baseline_required=true once a previously synced source is observed disabled
                // so re-enabling (including via env-managed SEERR_ISSUES_ENABLED) runs a quiet baseline.
                if (existingStatus?.lastSyncedAtMs != null && sourceSettings?.baselineRequired != true) {
                    reportedIssueRepository
                        .upsertSourceSettings(
                            ReportedIssueSourceSettingsRecord(
                                sourceType = source.providerType,
                                sourceInstanceId = source.instanceId,
                                serverId = sourceSettings?.serverId ?: source.serverId,
                                enabled = sourceSettings?.enabled ?: false,
                                baselineRequired = true,
                                updatedAtMs = clock(),
                            ),
                        ).map {}
                        .bind()
                }
                return@either ReportedIssueSourceSyncOutcome(
                    sourceType = source.providerType,
                    sourceInstanceId = source.instanceId,
                    displayName = source.displayName,
                    accessMode = CanonicalAccessMode.DISABLED,
                    skipped = true,
                )
            }

            val status =
                when (val statusResult = provider.fetchStatus()) {
                    is Either.Left -> {
                        val err = statusResult.value
                        if (err is MiruError.UpstreamAuthError && err.reason == UpstreamAuthReason.INSUFFICIENT_SCOPE) {
                            return@either recordCountsOnlySource(provider, existingStatus, null, redactIssueSyncError(err)).bind()
                        }
                        return@either recordUnavailableSource(provider, existingStatus, null, err).bind()
                    }
                    is Either.Right -> statusResult.value
                }

            if (!status.enabled || status.accessMode == CanonicalAccessMode.DISABLED) {
                return@either recordDisabledSource(provider, existingStatus, status).bind()
            }
            if (status.accessMode == CanonicalAccessMode.COUNTS_ONLY) {
                return@either recordCountsOnlySource(provider, existingStatus, status, null).bind()
            }
            if (status.accessMode == CanonicalAccessMode.UNAVAILABLE) {
                val unavailableError =
                    MiruError.UpstreamUnavailable(
                        provider = source.providerType,
                        message = "Reported issue source '${source.displayName}' reported unavailable status",
                    )
                return@either recordUnavailableSource(provider, existingStatus, status, unavailableError).bind()
            }

            val fetched =
                when (val fetchResult = fetchAllPages(provider)) {
                    is Either.Left -> {
                        val err = fetchResult.value
                        if (err is MiruError.UpstreamAuthError && err.reason == UpstreamAuthReason.INSUFFICIENT_SCOPE) {
                            return@either recordCountsOnlySource(provider, existingStatus, status, redactIssueSyncError(err)).bind()
                        }
                        return@either recordUnavailableSource(provider, existingStatus, status, err).bind()
                    }
                    is Either.Right -> fetchResult.value
                }

            syncFullSource(
                provider = provider,
                status = status,
                existingStatus = existingStatus,
                sourceSettings = sourceSettings,
                fetched = fetched,
                actorLookup = actorLookup,
                tracker = tracker,
                existingSourceRecords = existingSourceRecords,
            ).bind()
        }

    @Suppress("LongParameterList")
    private suspend fun syncFullSource(
        provider: CanonicalIssueProvider,
        status: CanonicalIssueSourceStatus,
        existingStatus: ReportedIssueSourceStatusRecord?,
        sourceSettings: ReportedIssueSourceSettingsRecord?,
        fetched: FetchedIssuePages,
        actorLookup: CanonicalActorIdentityLookup,
        tracker: SyncIssueChangeTracker,
        existingSourceRecords: List<ReportedIssueCacheRecord>,
    ): Either<MiruError, ReportedIssueSourceSyncOutcome> =
        either {
            val source = provider.source
            val canonicalIssues = fetched.issues
            val pagesFetched = fetched.pagesFetched
            val existingByExternalId = existingSourceRecords.associateBy { it.externalIssueId }

            val (fetchedDetails, detailsFetchedCount) =
                fetchBoundedIssueDetails(
                    provider = provider,
                    issues = canonicalIssues,
                    existingByExternalId = existingByExternalId,
                )

            val enrichedIssues =
                canonicalIssues.map { listIssue ->
                    fetchedDetails[listIssue.externalId]?.issue ?: listIssue
                }
            val mediaEntityLookup = buildIssueMediaEntityLookup(enrichedIssues, existingByExternalId).bind()
            val matchedEntityIds =
                enrichedIssues.mapNotNullTo(LinkedHashSet()) { issue ->
                    mediaEntityLookup.resolve(issue, existingByExternalId[issue.externalId])
                }
            val entityMetadata = reportedIssueRepository.resolveMediaMetadataForEntities(matchedEntityIds).bind()
            val syncedAtMs = clock()

            val records =
                canonicalIssues.map { listIssue ->
                    val existing = existingByExternalId[listIssue.externalId]
                    val fetchedDetail = fetchedDetails[listIssue.externalId]
                    val effectiveIssue = fetchedDetail?.issue ?: listIssue
                    val mediaEntityId = mediaEntityLookup.resolve(effectiveIssue, existing)
                    toReportedIssueCacheRecord(
                        provider = provider,
                        listIssue = listIssue,
                        fetchedDetail = fetchedDetail,
                        existingRecord = existing,
                        mediaEntityId = mediaEntityId,
                        entityMetadata = entityMetadata,
                        actorLookup = actorLookup,
                        syncedAtMs = syncedAtMs,
                        idGenerator = idGenerator,
                    )
                }

            val changedRecords =
                records.filter { candidate ->
                    val existing = existingByExternalId[candidate.externalIssueId]
                    existing == null || candidate.copy(syncedAtMs = existing.syncedAtMs) != existing
                }
            if (fetched.truncated) {
                reportedIssueSyncLogger.warn(
                    "Reported issue pagination was truncated after {} pages for {}:{}; skipping prune to prevent data loss",
                    pagesFetched,
                    source.providerType.trim().lowercase(Locale.ROOT),
                    source.instanceId,
                )
            }
            val prunedCount =
                persistSyncedSource(
                    provider = provider,
                    status = status,
                    allRecords = records,
                    recordsToUpsert = changedRecords,
                    syncedAtMs = syncedAtMs,
                    clearBaselineRequired = sourceSettings?.baselineRequired == true,
                    skipPrune = fetched.truncated,
                ).bind()
            val isBaseline =
                existingStatus?.lastSyncedAtMs == null ||
                    existingStatus.accessMode == CanonicalAccessMode.COUNTS_ONLY ||
                    existingStatus.accessMode == CanonicalAccessMode.DISABLED ||
                    sourceSettings?.baselineRequired == true
            tracker.recordSyncedSource(
                sourceType = source.providerType,
                sourceInstanceId = source.instanceId,
                displayName = source.displayName,
                externalBaseUrl = source.validatedExternalBaseUrl,
                isBaseline = isBaseline,
                records = records,
                existingByExternalId = existingByExternalId,
            )

            ReportedIssueSourceSyncOutcome(
                sourceType = source.providerType,
                sourceInstanceId = source.instanceId,
                displayName = source.displayName,
                accessMode = status.accessMode,
                syncedCount = records.size,
                detailsFetched = detailsFetchedCount,
                matchedMediaCount = records.count { it.mediaEntityId != null },
                matchedUserCount = records.count { it.miruUserId != null || it.miruAccountId != null },
                prunedCount = prunedCount,
                pagesFetched = pagesFetched,
            )
        }

    @Suppress("LongParameterList")
    private suspend fun persistSyncedSource(
        provider: CanonicalIssueProvider,
        status: CanonicalIssueSourceStatus,
        allRecords: List<ReportedIssueCacheRecord>,
        recordsToUpsert: List<ReportedIssueCacheRecord>,
        syncedAtMs: Long,
        clearBaselineRequired: Boolean = false,
        skipPrune: Boolean = false,
    ): Either<MiruError, Int> =
        either {
            val source = provider.source
            val activeExternalIds = allRecords.mapTo(HashSet(allRecords.size)) { it.externalIssueId }
            val statusRecord =
                ReportedIssueSourceStatusRecord(
                    sourceType = source.providerType,
                    sourceInstanceId = source.instanceId,
                    serverId = source.serverId,
                    reportingEnabled = true,
                    accessMode = status.accessMode,
                    effectiveDecisions = status.effectiveDecisions,
                    openCount = status.open ?: allRecords.count { it.status == CanonicalIssueStatus.OPEN },
                    resolvedCount = status.resolved ?: allRecords.count { it.status == CanonicalIssueStatus.RESOLVED },
                    dismissedCount = status.dismissed ?: allRecords.count { it.status == CanonicalIssueStatus.DISMISSED },
                    lastSyncedAtMs = syncedAtMs,
                    lastError = null,
                )
            transactionRunner
                .withTransaction("reported_issues_sync_source") {
                    if (recordsToUpsert.isNotEmpty()) {
                        reportedIssueRepository.upsertBatch(recordsToUpsert).map {}.bind()
                    }
                    val pruned =
                        if (skipPrune) {
                            0
                        } else {
                            reportedIssueRepository
                                .pruneNotInForSource(
                                    sourceType = source.providerType,
                                    sourceInstanceId = source.instanceId,
                                    activeExternalIds = activeExternalIds,
                                ).bind()
                        }
                    reportedIssueRepository.upsertSourceStatus(statusRecord).map {}.bind()
                    if (clearBaselineRequired) {
                        reportedIssueRepository.clearBaselineRequired(source.providerType, source.instanceId).map {}.bind()
                    }
                    pruned
                }.bind()
        }

    private suspend fun fetchBoundedIssueDetails(
        provider: CanonicalIssueProvider,
        issues: List<CanonicalMediaIssue>,
        existingByExternalId: Map<String, ReportedIssueCacheRecord>,
    ): Pair<Map<String, CanonicalMediaIssueDetail>, Int> {
        if (!provider.capabilities.supportsDetail || maxDetailFetchesPerSource <= 0) {
            return emptyMap<String, CanonicalMediaIssueDetail>() to 0
        }
        val candidates =
            issues
                .filter { issue -> shouldFetchDetail(issue, existingByExternalId[issue.externalId]) }
                .sortedWith(
                    compareBy<CanonicalMediaIssue>(
                        { if (it.status == CanonicalIssueStatus.OPEN) 0 else 1 },
                        { if (it.externalId !in existingByExternalId) 0 else 1 },
                        { -it.updatedAtMs },
                        { it.externalId },
                    ),
                ).take(maxDetailFetchesPerSource)

        val fetched = LinkedHashMap<String, CanonicalMediaIssueDetail>(candidates.size)
        for (issue in candidates) {
            provider.fetchIssueDetail(issue.externalId).fold(
                ifLeft = { err ->
                    reportedIssueSyncLogger.warn(
                        "Failed to fetch issue detail from {} ({}) for issue '{}': {}",
                        provider.source.providerType,
                        provider.source.instanceId,
                        issue.externalId,
                        redactIssueSyncError(err),
                    )
                },
                ifRight = { detail ->
                    fetched[issue.externalId] = detail
                },
            )
        }
        return fetched to fetched.size
    }

    private fun shouldFetchDetail(
        issue: CanonicalMediaIssue,
        existing: ReportedIssueCacheRecord?,
    ): Boolean {
        if (existing == null || !existing.hasCachedDetail) return true
        val incomingRevision = issue.revision?.trim()?.takeIf(String::isNotEmpty)
        val existingRevision = existing.revision?.trim()?.takeIf(String::isNotEmpty)
        return if (incomingRevision != null || existingRevision != null) {
            incomingRevision != existingRevision || existing.updatedAtMs != issue.updatedAtMs
        } else {
            existing.status != issue.status ||
                existing.updatedAtMs != issue.updatedAtMs ||
                existing.reportCount != issue.reportCount ||
                existing.summaryText != issue.summaryText
        }
    }

    private suspend fun fetchAllPages(
        provider: CanonicalIssueProvider,
    ): Either<MiruError, FetchedIssuePages> =
        either {
            val byId = LinkedHashMap<String, CanonicalMediaIssue>()
            val seenCursors = HashSet<String>()
            var cursor: String? = null
            var pagesFetched = 0
            var truncated = false

            while (pagesFetched < maxPages) {
                val page = provider.fetchIssuesPage(cursor = cursor, pageSize = pageSize).bind()
                pagesFetched += 1
                for (item in page.items) {
                    byId[item.externalId] = item
                }
                val next = page.nextCursor?.trim()?.takeIf(String::isNotEmpty) ?: break
                if (!seenCursors.add(next)) {
                    truncated = true
                    break
                }
                if (pagesFetched >= maxPages) {
                    truncated = true
                    break
                }
                cursor = next
            }

            FetchedIssuePages(
                issues = byId.values.toList(),
                pagesFetched = pagesFetched,
                truncated = truncated,
            )
        }

    private suspend fun buildIssueMediaEntityLookup(
        issues: List<CanonicalMediaIssue>,
        existingByExternalId: Map<String, ReportedIssueCacheRecord>,
    ): Either<MiruError, CanonicalIssueMediaEntityLookup> =
        either {
            if (issues.isEmpty()) {
                return@either CanonicalIssueMediaEntityLookup(emptyMap(), emptyMap())
            }
            val guidsByGraphType = HashMap<String, Map<String, Long>>()
            val keysByGraphType = HashMap<String, Map<String, Long>>()

            val grouped = issues.groupBy { it.target.mediaType.toGraphMediaType() }
            for ((graphMediaType, group) in grouped) {
                val candidateGuids = LinkedHashSet<String>()
                for (issue in group) {
                    val existing = existingByExternalId[issue.externalId]
                    val tmdbId = issue.target.externalIds.tmdbId ?: existing?.tmdbId
                    val tvdbId = issue.target.externalIds.tvdbId ?: existing?.tvdbId
                    val imdbId = (issue.target.externalIds.imdbId ?: existing?.imdbId)?.trim()?.takeIf(String::isNotEmpty)
                    tmdbId?.let { candidateGuids += "tmdb://$it" }
                    tvdbId?.let { candidateGuids += "tvdb://$it" }
                    imdbId?.let { candidateGuids += "imdb://${it.lowercase(Locale.ROOT)}" }
                }
                val guidMatches =
                    if (candidateGuids.isEmpty()) {
                        emptyMap()
                    } else {
                        mediaGraphReadRepository
                            .resolveMediaEntityIdsByExternalGuids(graphMediaType, candidateGuids)
                            .bind()
                    }
                guidsByGraphType[graphMediaType] = guidMatches

                val candidateKeys = LinkedHashSet<String>()
                for (issue in group) {
                    val existing = existingByExternalId[issue.externalId]
                    val tmdbId = issue.target.externalIds.tmdbId ?: existing?.tmdbId
                    val tvdbId = issue.target.externalIds.tvdbId ?: existing?.tvdbId
                    val imdbId = (issue.target.externalIds.imdbId ?: existing?.imdbId)?.trim()?.lowercase(Locale.ROOT)
                    val matchedByGuid =
                        tmdbId?.let { guidMatches["tmdb://$it"] }
                            ?: tvdbId?.let { guidMatches["tvdb://$it"] }
                            ?: imdbId?.let { guidMatches["imdb://$it"] }
                    if (matchedByGuid == null) {
                        issue.candidateMediaKeys(existing).forEach { candidateKeys += it }
                    }
                }
                keysByGraphType[graphMediaType] =
                    if (candidateKeys.isEmpty()) {
                        emptyMap()
                    } else {
                        mediaGraphReadRepository
                            .resolveMediaEntityIdsByRatingKeys(graphMediaType, candidateKeys)
                            .bind()
                    }
            }

            CanonicalIssueMediaEntityLookup(guidsByGraphType = guidsByGraphType, keysByGraphType = keysByGraphType)
        }

    private suspend fun recordUnavailableSource(
        provider: CanonicalIssueProvider,
        existingStatus: ReportedIssueSourceStatusRecord?,
        status: CanonicalIssueSourceStatus?,
        error: MiruError,
    ): Either<MiruError, ReportedIssueSourceSyncOutcome> =
        either {
            val source = provider.source
            val errMsg = redactIssueSyncError(error)
            reportedIssueRepository
                .upsertSourceStatus(
                    ReportedIssueSourceStatusRecord(
                        sourceType = source.providerType,
                        sourceInstanceId = source.instanceId,
                        serverId = source.serverId,
                        reportingEnabled = status?.enabled ?: existingStatus?.reportingEnabled ?: true,
                        accessMode = CanonicalAccessMode.UNAVAILABLE,
                        openCount = status?.open ?: existingStatus?.openCount,
                        resolvedCount = status?.resolved ?: existingStatus?.resolvedCount,
                        dismissedCount = status?.dismissed ?: existingStatus?.dismissedCount,
                        lastSyncedAtMs = existingStatus?.lastSyncedAtMs,
                        lastError = errMsg,
                    ),
                ).map {}
                .bind()
            ReportedIssueSourceSyncOutcome(
                sourceType = source.providerType,
                sourceInstanceId = source.instanceId,
                displayName = source.displayName,
                accessMode = CanonicalAccessMode.UNAVAILABLE,
                error = errMsg,
            )
        }

    private suspend fun recordDisabledSource(
        provider: CanonicalIssueProvider,
        existingStatus: ReportedIssueSourceStatusRecord?,
        status: CanonicalIssueSourceStatus,
    ): Either<MiruError, ReportedIssueSourceSyncOutcome> =
        either {
            val source = provider.source
            reportedIssueRepository
                .upsertSourceStatus(
                    ReportedIssueSourceStatusRecord(
                        sourceType = source.providerType,
                        sourceInstanceId = source.instanceId,
                        serverId = source.serverId,
                        reportingEnabled = false,
                        accessMode = CanonicalAccessMode.DISABLED,
                        openCount = status.open,
                        resolvedCount = status.resolved,
                        dismissedCount = status.dismissed,
                        lastSyncedAtMs = existingStatus?.lastSyncedAtMs,
                        lastError = null,
                    ),
                ).map {}
                .bind()
            ReportedIssueSourceSyncOutcome(
                sourceType = source.providerType,
                sourceInstanceId = source.instanceId,
                displayName = source.displayName,
                accessMode = CanonicalAccessMode.DISABLED,
                skipped = true,
            )
        }

    private suspend fun recordCountsOnlySource(
        provider: CanonicalIssueProvider,
        existingStatus: ReportedIssueSourceStatusRecord?,
        status: CanonicalIssueSourceStatus?,
        lastError: String?,
    ): Either<MiruError, ReportedIssueSourceSyncOutcome> =
        either {
            val source = provider.source
            val syncedAtMs = clock()
            reportedIssueRepository
                .upsertSourceStatus(
                    ReportedIssueSourceStatusRecord(
                        sourceType = source.providerType,
                        sourceInstanceId = source.instanceId,
                        serverId = source.serverId,
                        reportingEnabled = true,
                        accessMode = CanonicalAccessMode.COUNTS_ONLY,
                        openCount = status?.open ?: existingStatus?.openCount,
                        resolvedCount = status?.resolved ?: existingStatus?.resolvedCount,
                        dismissedCount = status?.dismissed ?: existingStatus?.dismissedCount,
                        lastSyncedAtMs = syncedAtMs,
                        lastError = lastError,
                    ),
                ).map {}
                .bind()
            ReportedIssueSourceSyncOutcome(
                sourceType = source.providerType,
                sourceInstanceId = source.instanceId,
                displayName = source.displayName,
                accessMode = CanonicalAccessMode.COUNTS_ONLY,
            )
        }

    private suspend fun notifyIssueChangesBestEffort(
        tracker: SyncIssueChangeTracker,
        actorContext: ReportedIssueActorContext,
        activeSourceKeys: Set<Pair<String, String>>,
    ) {
        val afterRecords =
            Either
                .catch { reportedIssueRepository.findAll() }
                .fold(
                    ifLeft = { err ->
                        reportedIssueSyncLogger.warn("Failed to load synced reported issues for notifications: {}", err.message)
                        return
                    },
                    ifRight = { result ->
                        result.fold(
                            ifLeft = { err ->
                                reportedIssueSyncLogger.warn("Failed to load synced reported issues for notifications: {}", err.message)
                                return
                            },
                            ifRight = { records ->
                                records.filter { (it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId) in activeSourceKeys }
                            },
                        )
                    },
                )
        val newlyReported = selectReportedIssueNotifications(afterRecords, tracker)
        dispatchReportedIssueNotifications(
            newlyReported = newlyReported,
            sourceDisplayNames = tracker.sourceDisplayNames,
            actorContext = actorContext,
            nowMs = clock(),
            userNotificationEmitter = userNotificationEmitter,
            webhookEmitter = webhookEmitter,
        )
    }

    private suspend fun buildActorContext(): Either<MiruError, ReportedIssueActorContext> =
        either {
            val users = userRepository.findAll().bind()
            val mediaUserToAccount = authAccountRepository.findAllMediaUserLinks().bind()
            val accounts = authAccountRepository.findAll().bind()
            ReportedIssueActorContext.from(
                users = users,
                mediaUserToAccount = mediaUserToAccount,
                accounts = accounts,
                authMode = authMode,
            )
        }
}

@Suppress("LongParameterList")
internal fun toReportedIssueCacheRecord(
    provider: CanonicalIssueProvider,
    listIssue: CanonicalMediaIssue,
    fetchedDetail: CanonicalMediaIssueDetail?,
    existingRecord: ReportedIssueCacheRecord?,
    mediaEntityId: Long?,
    entityMetadata: Map<Long, ReportedIssueEntityMetadata>,
    actorLookup: CanonicalActorIdentityLookup,
    syncedAtMs: Long,
    idGenerator: () -> String,
): ReportedIssueCacheRecord {
    val source = provider.source
    val issue = fetchedDetail?.issue ?: listIssue
    val meta = mediaEntityId?.let { entityMetadata[it] }
    val reporterActor =
        issue.reporter
            ?: fetchedDetail?.reports?.firstOrNull { !it.reporter.isEmpty }?.reporter
    val (resolvedUserId, resolvedAccountId) = actorLookup.resolve(reporterActor, source.serverId)
    val mirrorRef = issue.mirrorRef ?: listIssue.mirrorRef
    val extractedPlaybackSessionId = extractPlaybackSessionId(fetchedDetail, existingRecord)
    val effectiveDetail = buildEffectiveIssueDetail(issue, fetchedDetail, existingRecord, mirrorRef, reporterActor)
    val target = issue.target
    val ext = target.externalIds
    val lifecycle = resolveSyncedIssueLifecycle(issue, existingRecord)
    return ReportedIssueCacheRecord(
        id = existingRecord?.id ?: idGenerator(),
        sourceType = source.providerType.trim().lowercase(Locale.ROOT),
        sourceInstanceId = source.instanceId,
        serverId = source.serverId,
        externalIssueId = issue.externalId,
        revision = issue.revision.nonBlankOrNull(),
        status = lifecycle.status,
        category = issue.category,
        mediaType = target.mediaType,
        title = target.title.nonBlankOrNull() ?: meta?.title ?: existingRecord?.title,
        episodeTitle = target.episodeTitle.nonBlankOrNull() ?: existingRecord?.episodeTitle,
        year = target.year ?: meta?.year ?: existingRecord?.year,
        seasonNumber = target.seasonNumber ?: existingRecord?.seasonNumber,
        episodeNumber = target.episodeNumber ?: existingRecord?.episodeNumber,
        tmdbId = ext.tmdbId ?: existingRecord?.tmdbId,
        tvdbId = ext.tvdbId ?: existingRecord?.tvdbId,
        imdbId = ext.imdbId.nonBlankOrNull() ?: existingRecord?.imdbId,
        sourceContentId = ext.contentId.nonBlankOrNull() ?: existingRecord?.sourceContentId,
        sourceSeriesId = ext.seriesId.nonBlankOrNull() ?: existingRecord?.sourceSeriesId,
        mediaEntityId = mediaEntityId ?: existingRecord?.mediaEntityId,
        miruUserId = resolvedUserId ?: existingRecord?.miruUserId,
        miruAccountId = resolvedAccountId ?: existingRecord?.miruAccountId,
        reporterDisplayName = reporterActor?.displayName.nonBlankOrNull() ?: existingRecord?.reporterDisplayName,
        reportCount = issue.reportCount.coerceAtLeast(1),
        summaryText = issue.summaryText.nonBlankOrNull() ?: existingRecord?.summaryText,
        resolutionNote = lifecycle.resolutionNote,
        mirroredProviderHint =
            (mirrorRef?.providerHint ?: existingRecord?.mirroredProviderHint)
                ?.trim()
                ?.lowercase(Locale.ROOT)
                ?.takeIf(String::isNotEmpty),
        mirroredExternalId =
            (mirrorRef?.externalId ?: existingRecord?.mirroredExternalId)
                ?.trim()
                ?.takeIf(String::isNotEmpty),
        mirroredExternalUrl =
            CanonicalExternalUrl.normalizeDeepLinkUrl(mirrorRef?.externalUrl ?: existingRecord?.mirroredExternalUrl),
        playbackSessionId = extractedPlaybackSessionId,
        detail = effectiveDetail,
        reportedAtMs = issue.createdAtMs,
        updatedAtMs = maxOf(issue.updatedAtMs, existingRecord?.updatedAtMs ?: 0L),
        resolvedAtMs = lifecycle.resolvedAtMs,
        firstSeenAtMs = existingRecord?.firstSeenAtMs ?: syncedAtMs,
        syncedAtMs = syncedAtMs,
        filingRef = existingRecord?.filingRef.nonBlankOrNull(),
        statusGeneration = existingRecord?.statusGeneration ?: 0L,
        trackerManaged = lifecycle.trackerManaged,
    )
}

private data class SyncedIssueLifecycle(
    val status: CanonicalIssueStatus,
    val resolutionNote: String?,
    val resolvedAtMs: Long?,
    val trackerManaged: Boolean,
)

private fun resolveSyncedIssueLifecycle(
    issue: CanonicalMediaIssue,
    existingRecord: ReportedIssueCacheRecord?,
): SyncedIssueLifecycle =
    if (existingRecord?.trackerManaged == true) {
        SyncedIssueLifecycle(
            status = existingRecord.status,
            resolutionNote = existingRecord.resolutionNote,
            resolvedAtMs = existingRecord.resolvedAtMs,
            trackerManaged = true,
        )
    } else {
        SyncedIssueLifecycle(
            status = issue.status,
            resolutionNote = resolveIssueResolutionNote(issue, existingRecord),
            resolvedAtMs = issue.resolvedAtMs,
            trackerManaged = false,
        )
    }

private fun extractPlaybackSessionId(
    fetchedDetail: CanonicalMediaIssueDetail?,
    existingRecord: ReportedIssueCacheRecord?,
): String? =
    fetchedDetail
        ?.reports
        ?.sortedByDescending { it.createdAtMs }
        ?.firstNotNullOfOrNull { it.playbackContext?.playbackSessionId?.trim()?.takeIf(String::isNotEmpty) }
        ?: existingRecord?.playbackSessionId

private fun resolveIssueResolutionNote(
    issue: CanonicalMediaIssue,
    existingRecord: ReportedIssueCacheRecord?,
): String? =
    if (issue.status == CanonicalIssueStatus.OPEN) {
        issue.resolutionNote.nonBlankOrNull()
    } else {
        issue.resolutionNote.nonBlankOrNull() ?: existingRecord?.resolutionNote
    }

private fun buildEffectiveIssueDetail(
    issue: CanonicalMediaIssue,
    fetchedDetail: CanonicalMediaIssueDetail?,
    existingRecord: ReportedIssueCacheRecord?,
    mirrorRef: app.hononeko.miru.canonical.CanonicalMirrorRef?,
    reporterActor: app.hononeko.miru.canonical.CanonicalActorRef?,
): ReportedIssueDetailPayload {
    if (fetchedDetail == null) {
        val prev = existingRecord?.detail ?: ReportedIssueDetailPayload.EMPTY
        return prev.copy(
            version = issue.version ?: prev.version,
            mirrorRefs = if (mirrorRef != null) listOf(mirrorRef) else prev.mirrorRefs,
        )
    }
    val existingLocalTrackerActivity =
        existingRecord
            ?.detail
            ?.activity
            ?.filter { it.id.startsWith("tracker-status-") }
            .orEmpty()
    val fetchedIds = fetchedDetail.activity.mapTo(HashSet(fetchedDetail.activity.size)) { it.id }
    val preservedActivity =
        fetchedDetail.activity + existingLocalTrackerActivity.filter { it.id !in fetchedIds }
    return ReportedIssueDetailPayload(
        detailFetched = true,
        version = issue.version ?: existingRecord?.detail?.version,
        reports = fetchedDetail.reports,
        activity = preservedActivity,
        files = fetchedDetail.files,
        folderPaths = fetchedDetail.folderPaths,
        mirrorRefs = listOfNotNull(mirrorRef),
        externalReporterId =
            reporterActor?.externalUserId
                ?: reporterActor?.externalProfileId
                ?: reporterActor?.plexId
                ?: reporterActor?.jellyfinUserId
                ?: existingRecord?.detail?.externalReporterId,
    )
}

private fun String?.nonBlankOrNull(): String? = this?.trim()?.takeIf(String::isNotEmpty)

internal fun redactIssueSyncError(error: MiruError): String =
    when (error) {
        is MiruError.UpstreamAuthError ->
            (error.detail ?: error.message).trim().take(MAX_ISSUE_ERROR_LEN)
        is MiruError.UpstreamUnavailable ->
            "Upstream provider '${error.provider}' is currently unavailable"
        is MiruError.Conflict -> error.message.trim().take(MAX_ISSUE_ERROR_LEN)
        is MiruError.ValidationError -> error.message.trim().take(MAX_ISSUE_ERROR_LEN)
        else -> "Sync failed due to an internal error"
    }

internal class CanonicalIssueMediaEntityLookup(
    private val guidsByGraphType: Map<String, Map<String, Long>>,
    private val keysByGraphType: Map<String, Map<String, Long>>,
) {
    fun resolve(
        issue: CanonicalMediaIssue,
        existing: ReportedIssueCacheRecord?,
    ): Long? {
        val graphType = issue.target.mediaType.toGraphMediaType()
        val guids = guidsByGraphType[graphType].orEmpty()
        val tmdbId = issue.target.externalIds.tmdbId ?: existing?.tmdbId
        val tvdbId = issue.target.externalIds.tvdbId ?: existing?.tvdbId
        val imdbId = (issue.target.externalIds.imdbId ?: existing?.imdbId)?.trim()?.lowercase(Locale.ROOT)
        val byGuid =
            tmdbId?.let { guids["tmdb://$it"] }
                ?: tvdbId?.let { guids["tvdb://$it"] }
                ?: imdbId?.let { guids["imdb://$it"] }
        if (byGuid != null) return byGuid

        val keys = keysByGraphType[graphType].orEmpty()
        return issue.candidateMediaKeys(existing).firstNotNullOfOrNull { keys[it] }
    }
}

private fun CanonicalMediaIssue.candidateMediaKeys(existing: ReportedIssueCacheRecord?): List<String> {
    val ext = target.externalIds
    return listOf(
        ext.ratingKey,
        ext.jellyfinMediaId,
        ext.contentId,
        ext.seriesId,
        ext.ratingKey4k,
        ext.jellyfinMediaId4k,
        existing?.sourceContentId,
        existing?.sourceSeriesId,
    ).mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }.distinct()
}

internal fun CanonicalMediaType.toGraphMediaType(): String =
    when (this) {
        CanonicalMediaType.MOVIE -> "movie"
        CanonicalMediaType.SHOW,
        CanonicalMediaType.SEASON,
        CanonicalMediaType.EPISODE,
        -> "show"
        CanonicalMediaType.OTHER -> "movie"
    }
