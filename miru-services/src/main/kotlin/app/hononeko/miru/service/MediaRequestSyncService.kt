package app.hononeko.miru.service

import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.normalizeTmdbPosterPath
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.persistence.model.MediaRequestCacheRecord
import app.hononeko.miru.persistence.model.MediaRequestEntityMetadata
import app.hononeko.miru.persistence.model.MediaRequestSourceSettingsRecord
import app.hononeko.miru.persistence.model.MediaRequestSourceStatusRecord
import app.hononeko.miru.persistence.model.activeRequestSourceKeys
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.requests.CanonicalMediaRequest
import app.hononeko.miru.requests.CanonicalMediaTitleInfo
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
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

private val mediaRequestSyncLogger = LoggerFactory.getLogger(MediaRequestSyncService::class.java)
private const val DEFAULT_MEDIA_REQUEST_SYNC_MAX_PAGES = 200
private const val MAX_TITLE_FALLBACK_LOOKUPS_PER_SYNC = 100
private const val METADATA_LOOKUP_COOLDOWN_MS = 6L * 60L * 60L * 1_000L
private const val MAX_METADATA_COOLDOWN_ENTRIES = 2_000

private data class MetadataLookupKey(
    val sourceType: String,
    val sourceInstanceId: String,
    val mediaType: CanonicalRequestMediaType,
    val tmdbId: Long,
)

private data class CrossSourceMediaMetadata(
    val title: String? = null,
    val year: Int? = null,
    val posterPath: String? = null,
)

/**
 * Per-source outcome of one [MediaRequestSyncService] run.
 */
data class MediaRequestSourceSyncOutcome(
    val sourceType: String,
    val sourceInstanceId: String,
    val displayName: String,
    val accessMode: CanonicalAccessMode,
    val syncedCount: Int = 0,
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
 * Aggregate summary of a multi-source [MediaRequestSyncService] run.
 */
data class MediaRequestSyncSummary(
    val syncedCount: Int = 0,
    val matchedMediaCount: Int = 0,
    val matchedUserCount: Int = 0,
    val prunedCount: Int = 0,
    val pagesFetched: Int = 0,
    val sourcesAttempted: Int = 0,
    val sourcesSucceeded: Int = 0,
    val sourcesFailed: Int = 0,
    val skippedReason: String? = null,
    val sourceOutcomes: List<MediaRequestSourceSyncOutcome> = emptyList(),
) {
    fun formatJobSummary(): String {
        if (skippedReason != null) return skippedReason
        val reqWord = if (syncedCount == 1) "request" else "requests"
        val srcWord = if (sourcesSucceeded == 1) "source" else "sources"
        val base =
            "Synced $syncedCount media $reqWord across $sourcesSucceeded $srcWord " +
                "($matchedMediaCount matched media, $matchedUserCount matched users)"
        val withPruned = if (prunedCount > 0) "$base, pruned $prunedCount removed" else base
        return if (sourcesFailed > 0) "$withPruned ($sourcesFailed failed)" else withPruned
    }
}

/**
 * Provider-agnostic media request synchronization service consuming [CanonicalRequestSourceRegistry]
 * exclusively (zero vendor branching). Isolates per-source failures so one broken provider never
 * aborts healthy peers, backfills nullable title/year directly from `media_entities` with zero N+1
 * upstream calls, resolves requesters against Miru users/accounts, prunes deleted upstream requests
 * per source, updates `media_request_source_status`, and invalidates analytics caches (MRU-324).
 */
@Suppress("LongParameterList")
class MediaRequestSyncService(
    private val sourceRegistry: CanonicalRequestSourceRegistry,
    private val mediaRequestRepository: MediaRequestRepository,
    private val mediaGraphReadRepository: MediaGraphReadRepository,
    private val userRepository: UserRepository,
    private val authAccountRepository: AuthAccountRepository,
    private val transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    private val onSyncCompleted: () -> Unit = {},
    private val pageSize: Int = CanonicalRequestProvider.DEFAULT_PAGE_SIZE,
    private val maxPages: Int = DEFAULT_MEDIA_REQUEST_SYNC_MAX_PAGES,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val maxTitleFallbackLookups: Int = MAX_TITLE_FALLBACK_LOOKUPS_PER_SYNC,
    private val metadataCooldownMs: Long = METADATA_LOOKUP_COOLDOWN_MS,
    private val userNotificationEmitter: UserNotificationEmitter = UserNotificationEmitter.Noop,
    private val webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    private val authMode: AuthMode = AuthMode.LOCAL,
) {
    private val syncMutex = Mutex()
    private val metadataCooldowns = LinkedHashMap<MetadataLookupKey, Long>()

    suspend fun runScheduledSync(): Either<MiruError, String> =
        syncAll().fold(
            ifLeft = { it.left() },
            ifRight = { summary ->
                if (summary.sourcesAttempted > 0 && summary.sourcesSucceeded == 0 && summary.sourcesFailed > 0) {
                    val firstErr = summary.sourceOutcomes.firstNotNullOfOrNull { it.error } ?: "All request sources failed to sync"
                    MiruError
                        .UpstreamUnavailable(
                            provider = "media_requests",
                            message = firstErr,
                        ).left()
                } else {
                    Either.Right(summary.formatJobSummary())
                }
            },
        )

    suspend fun syncAll(): Either<MiruError, MediaRequestSyncSummary> {
        if (!syncMutex.tryLock()) {
            return MiruError.Conflict("Media request sync is already running").left()
        }
        return try {
            syncProvidersLocked(targetSource = null)
        } finally {
            syncMutex.unlock()
        }
    }

    /**
     * Synchronizes a single `(sourceType, sourceInstanceId)` request provider while preserving
     * cross-source mirror deduplication and baseline protection across sibling providers.
     */
    suspend fun syncSource(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError, MediaRequestSyncSummary> {
        if (!syncMutex.tryLock()) {
            return MiruError.Conflict("Media request sync is already running").left()
        }
        return try {
            syncProvidersLocked(targetSource = sourceType.trim().lowercase(Locale.ROOT) to sourceInstanceId.trim())
        } finally {
            syncMutex.unlock()
        }
    }

    /**
     * Runs a full media request sync, suspending on [syncMutex] until any currently active sync
     * finishes rather than returning [MiruError.Conflict]. Intended for inbound webhook handlers so
     * nudges arriving during an active sync are never discarded regardless of sync duration.
     *
     * Caller cancellation unblocks waiting immediately; [shouldProceedAfterWait] allows lifecycle
     * shutdown to skip launching a fresh pass if stopping began while waiting.
     */
    suspend fun syncAllAfterActive(
        shouldProceedAfterWait: () -> Boolean = { true },
    ): Either<MiruError, MediaRequestSyncSummary> =
        syncMutex.withLock {
            if (!shouldProceedAfterWait()) {
                MediaRequestSyncSummary(skippedReason = "Skipped follow-up media request sync while stopping").right()
            } else {
                syncProvidersLocked(targetSource = null)
            }
        }

    /**
     * Runs a targeted single-source media request sync after any active sync completes, without
     * polling unrelated connected sources.
     */
    suspend fun syncSourceAfterActive(
        sourceType: String,
        sourceInstanceId: String,
        shouldProceedAfterWait: () -> Boolean = { true },
    ): Either<MiruError, MediaRequestSyncSummary> =
        syncMutex.withLock {
            if (!shouldProceedAfterWait()) {
                MediaRequestSyncSummary(skippedReason = "Skipped follow-up media request sync while stopping").right()
            } else {
                syncProvidersLocked(targetSource = sourceType.trim().lowercase(Locale.ROOT) to sourceInstanceId.trim())
            }
        }

    private suspend fun syncProvidersLocked(
        targetSource: Pair<String, String>?,
    ): Either<MiruError, MediaRequestSyncSummary> =
        either {
            val allProviders = sourceRegistry.listSources().bind()
            if (allProviders.isEmpty()) {
                return@either MediaRequestSyncSummary(skippedReason = "No media request sources configured")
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
                        return@either MediaRequestSyncSummary(
                            skippedReason = "Media request source '$targetType:$targetInstanceId' is not configured",
                        )
                    }
                    matched
                }

            val actorContext = buildActorContext().bind()
            val allSourceSettings = mediaRequestRepository.findAllSourceSettings().bind()
            val activeSourceKeys = activeRequestSourceKeys(allProviders, allSourceSettings)
            val initialCachedRecords = mediaRequestRepository.findAll().bind()
            val cachedRecordsByKey =
                LinkedHashMap<Triple<String, String, String>, MediaRequestCacheRecord>(initialCachedRecords.size).apply {
                    for (record in initialCachedRecords) {
                        put(
                            Triple(
                                record.sourceType.trim().lowercase(Locale.ROOT),
                                record.sourceInstanceId,
                                record.externalRequestId,
                            ),
                            record,
                        )
                    }
                }
            val preSyncRecordsById =
                initialCachedRecords
                    .asSequence()
                    .filter { (it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId) in activeSourceKeys }
                    .associateBy { it.id }
            val requestChangeTracker = SyncRequestChangeTracker(preSyncRecordsById = preSyncRecordsById)
            for (provider in allProviders) {
                val source = provider.source
                requestChangeTracker.registerSourceDisplayName(source.providerType, source.instanceId, source.displayName)
            }
            val outcomes = ArrayList<MediaRequestSourceSyncOutcome>(providers.size)
            var anyMutation = false

            for (provider in providers) {
                val result = syncSingleSource(provider, actorContext.lookup, requestChangeTracker, cachedRecordsByKey).bind()
                outcomes += result.outcome
                if (result.mutated) {
                    anyMutation = true
                }
            }

            if (anyMutation) {
                onSyncCompleted()
            }
            if (requestChangeTracker.nonBaselineSyncedIds.isNotEmpty()) {
                val afterRecords =
                    cachedRecordsByKey.values
                        .asSequence()
                        .filter { (it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId) in activeSourceKeys }
                        .sortedWith(compareByDescending<MediaRequestCacheRecord> { it.requestedAtMs }.thenByDescending { it.id })
                        .toList()
                notifyRequestChangesBestEffort(afterRecords, requestChangeTracker, actorContext)
            }

            val nonSkipped = outcomes.filterNot { it.skipped }
            val skippedReason =
                if (nonSkipped.isEmpty()) {
                    "All configured media request sources are disabled"
                } else {
                    null
                }

            MediaRequestSyncSummary(
                syncedCount = outcomes.sumOf { it.syncedCount },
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

    private data class SourceSyncResult(
        val outcome: MediaRequestSourceSyncOutcome,
        val mutated: Boolean,
    )

    private data class FetchedRequestPages(
        val requests: List<CanonicalMediaRequest>,
        val pagesFetched: Int,
        val truncated: Boolean,
    )

    private suspend fun syncSingleSource(
        provider: CanonicalRequestProvider,
        actorLookup: CanonicalActorIdentityLookup,
        requestChangeTracker: SyncRequestChangeTracker,
        cachedRecordsByKey: MutableMap<Triple<String, String, String>, MediaRequestCacheRecord>,
    ): Either<MiruError, SourceSyncResult> =
        either {
            val source = provider.source
            val existingStatus = mediaRequestRepository.findSourceStatus(source.providerType, source.instanceId).bind()
            val sourceSettings = mediaRequestRepository.findSourceSettings(source.providerType, source.instanceId).bind()
            val locallyEnabled =
                if (source.serverId != null) {
                    provider.isEnabled && sourceSettings?.syncEnabled != false
                } else {
                    provider.isEnabled
                }
            if (!locallyEnabled) {
                markDisabledSourceBaselineRequired(provider, existingStatus, sourceSettings).bind()
                return@either SourceSyncResult(
                    outcome =
                        MediaRequestSourceSyncOutcome(
                            sourceType = source.providerType,
                            sourceInstanceId = source.instanceId,
                            displayName = source.displayName,
                            accessMode = CanonicalAccessMode.DISABLED,
                            skipped = true,
                        ),
                    mutated = false,
                )
            }

            val status =
                when (val statusResult = provider.fetchStatus()) {
                    is Either.Left ->
                        return@either SourceSyncResult(
                            outcome = recordUnavailableSource(provider, existingStatus, null, statusResult.value).bind(),
                            mutated = false,
                        )
                    is Either.Right -> statusResult.value
                }

            if (!status.enabled || status.accessMode == CanonicalAccessMode.DISABLED) {
                return@either SourceSyncResult(
                    outcome = recordDisabledSource(provider, existingStatus, status).bind(),
                    mutated = existingStatus?.accessMode != CanonicalAccessMode.DISABLED,
                )
            }
            if (status.accessMode == CanonicalAccessMode.COUNTS_ONLY) {
                return@either SourceSyncResult(
                    outcome = recordCountsOnlySource(provider, existingStatus, status).bind(),
                    mutated = existingStatus?.accessMode != CanonicalAccessMode.COUNTS_ONLY,
                )
            }
            if (status.accessMode == CanonicalAccessMode.UNAVAILABLE) {
                val unavailableError =
                    MiruError.UpstreamUnavailable(
                        provider = source.providerType,
                        message = "Request source '${source.displayName}' reported unavailable status",
                    )
                return@either SourceSyncResult(
                    outcome = recordUnavailableSource(provider, existingStatus, status, unavailableError).bind(),
                    mutated = false,
                )
            }

            val fetched =
                when (val fetchResult = fetchAllPages(provider)) {
                    is Either.Left ->
                        return@either SourceSyncResult(
                            outcome = recordUnavailableSource(provider, existingStatus, status, fetchResult.value).bind(),
                            mutated = false,
                        )
                    is Either.Right -> fetchResult.value
                }

            syncFetchedRequests(
                provider = provider,
                status = status,
                existingStatus = existingStatus,
                sourceSettings = sourceSettings,
                fetched = fetched,
                actorLookup = actorLookup,
                requestChangeTracker = requestChangeTracker,
                cachedRecordsByKey = cachedRecordsByKey,
            ).bind()
        }

    @Suppress("LongParameterList")
    private suspend fun syncFetchedRequests(
        provider: CanonicalRequestProvider,
        status: app.hononeko.miru.requests.CanonicalRequestSourceStatus,
        existingStatus: MediaRequestSourceStatusRecord?,
        sourceSettings: MediaRequestSourceSettingsRecord?,
        fetched: FetchedRequestPages,
        actorLookup: CanonicalActorIdentityLookup,
        requestChangeTracker: SyncRequestChangeTracker,
        cachedRecordsByKey: MutableMap<Triple<String, String, String>, MediaRequestCacheRecord>,
    ): Either<MiruError, SourceSyncResult> =
        either {
            val source = provider.source
            val canonicalRequests = fetched.requests
            val pagesFetched = fetched.pagesFetched

            val mediaEntityLookup = buildMediaEntityLookup(canonicalRequests).bind()
            val matchedEntityIds = canonicalRequests.mapNotNullTo(LinkedHashSet()) { mediaEntityLookup.resolve(it) }
            val entityMetadata = mediaRequestRepository.resolveMediaMetadataForEntities(matchedEntityIds).bind()
            val allCachedRecords = cachedRecordsByKey.values.toList()
            val normalizedSourceType = source.providerType.trim().lowercase(Locale.ROOT)
            val existingByExternalId =
                allCachedRecords
                    .asSequence()
                    .filter {
                        it.sourceType.equals(normalizedSourceType, ignoreCase = true) &&
                            it.sourceInstanceId == source.instanceId
                    }.associateBy { it.externalRequestId }
            val crossSourceMetadata = buildCrossSourceMetadataIndex(allCachedRecords)
            val fallbackMetadata =
                resolveMissingProviderMetadata(
                    provider = provider,
                    requests = canonicalRequests,
                    mediaEntityLookup = mediaEntityLookup,
                    entityMetadata = entityMetadata,
                    existingByExternalId = existingByExternalId,
                    crossSourceMetadata = crossSourceMetadata,
                )
            val syncedAtMs = clock()

            val records =
                canonicalRequests.map { req ->
                    val tmdbKey = req.externalIds.tmdbId?.let { req.mediaType to it }
                    val fallbackTitleInfo =
                        tmdbKey?.let { key ->
                            mergeFallbackMetadata(
                                cross = crossSourceMetadata[key],
                                fetched = fallbackMetadata[key],
                            )
                        }
                    toCacheRecord(
                        provider = provider,
                        req = req,
                        mediaEntityId = mediaEntityLookup.resolve(req),
                        entityMetadata = entityMetadata,
                        actorLookup = actorLookup,
                        syncedAtMs = syncedAtMs,
                        idGenerator = idGenerator,
                        existingRecord = existingByExternalId[req.externalId],
                        fallbackTitleInfo = fallbackTitleInfo,
                    )
                }

            val changedRecords =
                records.filter { candidate ->
                    val existing = existingByExternalId[candidate.externalRequestId]
                    existing == null || !candidate.hasSameContentIgnoringSyncedAt(existing)
                }
            val activeExternalIds = records.mapTo(HashSet(records.size)) { it.externalRequestId }
            val statusRecord = buildSyncedStatusRecord(provider, status, syncedAtMs)
            if (fetched.truncated) {
                mediaRequestSyncLogger.warn(
                    "Media request pagination reached cap ({} pages) for {}:{}; skipping prune to prevent data loss",
                    pagesFetched,
                    normalizedSourceType,
                    source.instanceId,
                )
            }
            val prunedCount =
                persistSyncedRequests(
                    provider = provider,
                    recordsToUpsert = changedRecords,
                    activeExternalIds = activeExternalIds,
                    statusRecord = statusRecord,
                    clearBaselineRequired = sourceSettings?.baselineRequired == true,
                    skipPrune = fetched.truncated,
                ).bind()

            for (record in changedRecords) {
                cachedRecordsByKey[Triple(normalizedSourceType, source.instanceId, record.externalRequestId)] = record
            }
            if (!fetched.truncated && prunedCount > 0) {
                cachedRecordsByKey.keys.removeAll { (srcType, srcInst, extId) ->
                    srcType == normalizedSourceType && srcInst == source.instanceId && extId !in activeExternalIds
                }
            }

            val isBaseline =
                existingStatus?.lastSyncedAtMs == null ||
                    existingStatus.accessMode == CanonicalAccessMode.COUNTS_ONLY ||
                    existingStatus.accessMode == CanonicalAccessMode.DISABLED ||
                    sourceSettings?.baselineRequired == true
            requestChangeTracker.recordSyncedSource(
                source.providerType, source.instanceId, source.displayName, isBaseline, records, existingByExternalId,
            )

            val statusAccessChanged =
                existingStatus == null ||
                    existingStatus.accessMode != status.accessMode ||
                    existingStatus.requestsEnabled != statusRecord.requestsEnabled
            val mutated = changedRecords.isNotEmpty() || prunedCount > 0 || statusAccessChanged
            SourceSyncResult(
                outcome =
                    MediaRequestSourceSyncOutcome(
                        sourceType = source.providerType,
                        sourceInstanceId = source.instanceId,
                        displayName = source.displayName,
                        accessMode = status.accessMode,
                        syncedCount = records.size,
                        matchedMediaCount = records.count { it.mediaEntityId != null },
                        matchedUserCount = records.count { it.miruUserId != null || it.miruAccountId != null },
                        prunedCount = prunedCount,
                        pagesFetched = pagesFetched,
                    ),
                mutated = mutated,
            )
        }

    private fun MediaRequestCacheRecord.hasSameContentIgnoringSyncedAt(existing: MediaRequestCacheRecord): Boolean =
        copy(syncedAtMs = existing.syncedAtMs) == existing

    @Suppress("LongParameterList")
    private suspend fun persistSyncedRequests(
        provider: CanonicalRequestProvider,
        recordsToUpsert: List<MediaRequestCacheRecord>,
        activeExternalIds: Set<String>,
        statusRecord: MediaRequestSourceStatusRecord,
        clearBaselineRequired: Boolean,
        skipPrune: Boolean,
    ): Either<MiruError, Int> =
        transactionRunner.withTransaction("media_requests_sync_source") {
            val source = provider.source
            if (recordsToUpsert.isNotEmpty()) {
                mediaRequestRepository.upsertBatch(recordsToUpsert).map {}.bind()
            }
            val pruned =
                if (skipPrune) {
                    0
                } else {
                    mediaRequestRepository
                        .pruneNotInForSource(
                            sourceType = source.providerType,
                            sourceInstanceId = source.instanceId,
                            activeExternalIds = activeExternalIds,
                        ).bind()
                }
            mediaRequestRepository.upsertSourceStatus(statusRecord).map {}.bind()
            if (clearBaselineRequired) {
                mediaRequestRepository.clearBaselineRequired(source.providerType, source.instanceId).map {}.bind()
            }
            pruned
        }

    private suspend fun markDisabledSourceBaselineRequired(
        provider: CanonicalRequestProvider,
        existingStatus: MediaRequestSourceStatusRecord?,
        sourceSettings: MediaRequestSourceSettingsRecord?,
    ): Either<MiruError, Unit> =
        either {
            if (existingStatus?.lastSyncedAtMs != null && sourceSettings?.baselineRequired != true) {
                val source = provider.source
                mediaRequestRepository
                    .upsertSourceSettings(
                        MediaRequestSourceSettingsRecord(
                            sourceType = source.providerType,
                            sourceInstanceId = source.instanceId,
                            serverId = sourceSettings?.serverId ?: source.serverId,
                            syncEnabled = sourceSettings?.syncEnabled ?: false,
                            allowTriage = sourceSettings?.allowTriage ?: true,
                            showExternalUrlToViewers = sourceSettings?.showExternalUrlToViewers ?: false,
                            baselineRequired = true,
                            updatedAtMs = clock(),
                        ),
                    ).map {}
                    .bind()
            }
        }

    private fun buildSyncedStatusRecord(
        provider: CanonicalRequestProvider,
        status: app.hononeko.miru.requests.CanonicalRequestSourceStatus,
        syncedAtMs: Long,
    ): MediaRequestSourceStatusRecord {
        val source = provider.source
        return MediaRequestSourceStatusRecord(
            sourceType = source.providerType,
            sourceInstanceId = source.instanceId,
            serverId = source.serverId,
            requestsEnabled = status.enabled,
            accessMode = status.accessMode,
            effectiveDecisions = status.effectiveDecisions,
            needsApprovalCount = status.needsApproval,
            inProgressCount = status.inProgress,
            failedCount = status.failed,
            doneCount = status.done,
            lastSyncedAtMs = syncedAtMs,
            lastError = null,
        )
    }

    private suspend fun recordUnavailableSource(
        provider: CanonicalRequestProvider,
        existingStatus: MediaRequestSourceStatusRecord?,
        status: app.hononeko.miru.requests.CanonicalRequestSourceStatus?,
        error: MiruError,
    ): Either<MiruError, MediaRequestSourceSyncOutcome> =
        either {
            val source = provider.source
            val errMsg = redactRequestSyncError(error)
            mediaRequestRepository
                .upsertSourceStatus(
                    MediaRequestSourceStatusRecord(
                        sourceType = source.providerType,
                        sourceInstanceId = source.instanceId,
                        serverId = source.serverId,
                        requestsEnabled = status?.enabled ?: existingStatus?.requestsEnabled ?: true,
                        accessMode = CanonicalAccessMode.UNAVAILABLE,
                        effectiveDecisions = emptySet(),
                        needsApprovalCount = status?.needsApproval ?: existingStatus?.needsApprovalCount,
                        inProgressCount = status?.inProgress ?: existingStatus?.inProgressCount,
                        failedCount = status?.failed ?: existingStatus?.failedCount,
                        doneCount = status?.done ?: existingStatus?.doneCount,
                        lastSyncedAtMs = existingStatus?.lastSyncedAtMs,
                        lastError = errMsg,
                    ),
                ).map {}
                .bind()
            MediaRequestSourceSyncOutcome(
                sourceType = source.providerType,
                sourceInstanceId = source.instanceId,
                displayName = source.displayName,
                accessMode = CanonicalAccessMode.UNAVAILABLE,
                error = errMsg,
            )
        }

    private suspend fun recordDisabledSource(
        provider: CanonicalRequestProvider,
        existingStatus: MediaRequestSourceStatusRecord?,
        status: app.hononeko.miru.requests.CanonicalRequestSourceStatus,
    ): Either<MiruError, MediaRequestSourceSyncOutcome> =
        either {
            val source = provider.source
            mediaRequestRepository
                .upsertSourceStatus(
                    MediaRequestSourceStatusRecord(
                        sourceType = source.providerType,
                        sourceInstanceId = source.instanceId,
                        serverId = source.serverId,
                        requestsEnabled = false,
                        accessMode = CanonicalAccessMode.DISABLED,
                        effectiveDecisions = emptySet(),
                        needsApprovalCount = status.needsApproval,
                        inProgressCount = status.inProgress,
                        failedCount = status.failed,
                        doneCount = status.done,
                        lastSyncedAtMs = existingStatus?.lastSyncedAtMs,
                        lastError = null,
                    ),
                ).map {}
                .bind()
            MediaRequestSourceSyncOutcome(
                sourceType = source.providerType,
                sourceInstanceId = source.instanceId,
                displayName = source.displayName,
                accessMode = CanonicalAccessMode.DISABLED,
                skipped = true,
            )
        }

    private suspend fun recordCountsOnlySource(
        provider: CanonicalRequestProvider,
        existingStatus: MediaRequestSourceStatusRecord?,
        status: app.hononeko.miru.requests.CanonicalRequestSourceStatus,
    ): Either<MiruError, MediaRequestSourceSyncOutcome> =
        either {
            val source = provider.source
            val syncedAtMs = clock()
            mediaRequestRepository
                .upsertSourceStatus(
                    MediaRequestSourceStatusRecord(
                        sourceType = source.providerType,
                        sourceInstanceId = source.instanceId,
                        serverId = source.serverId,
                        requestsEnabled = true,
                        accessMode = CanonicalAccessMode.COUNTS_ONLY,
                        effectiveDecisions = emptySet(),
                        needsApprovalCount = status.needsApproval ?: existingStatus?.needsApprovalCount,
                        inProgressCount = status.inProgress ?: existingStatus?.inProgressCount,
                        failedCount = status.failed ?: existingStatus?.failedCount,
                        doneCount = status.done ?: existingStatus?.doneCount,
                        lastSyncedAtMs = syncedAtMs,
                        lastError = null,
                    ),
                ).map {}
                .bind()
            MediaRequestSourceSyncOutcome(
                sourceType = source.providerType,
                sourceInstanceId = source.instanceId,
                displayName = source.displayName,
                accessMode = CanonicalAccessMode.COUNTS_ONLY,
            )
        }

    private suspend fun fetchAllPages(
        provider: CanonicalRequestProvider,
    ): Either<MiruError, FetchedRequestPages> =
        either {
            val byId = LinkedHashMap<String, CanonicalMediaRequest>()
            val seenCursors = HashSet<String>()
            var cursor: String? = null
            var pagesFetched = 0
            var truncated = false

            while (pagesFetched < maxPages) {
                val page = provider.fetchRequestsPage(cursor = cursor, pageSize = pageSize).bind()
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

            FetchedRequestPages(
                requests = byId.values.toList(),
                pagesFetched = pagesFetched,
                truncated = truncated,
            )
        }

    private suspend fun buildMediaEntityLookup(
        requests: List<CanonicalMediaRequest>,
    ): Either<MiruError, CanonicalMediaEntityLookup> =
        either {
            if (requests.isEmpty()) {
                return@either CanonicalMediaEntityLookup(emptyMap(), emptyMap())
            }
            val guidsByType = HashMap<CanonicalRequestMediaType, Map<String, Long>>()
            val keysByType = HashMap<CanonicalRequestMediaType, Map<String, Long>>()

            for ((mediaType, group) in requests.groupBy { it.mediaType }) {
                val candidateGuids = LinkedHashSet<String>()
                for (req in group) {
                    req.externalIds.tmdbId?.let { candidateGuids += "tmdb://$it" }
                    req.externalIds.tvdbId?.let { candidateGuids += "tvdb://$it" }
                    req.externalIds.imdbId?.trim()?.takeIf(String::isNotEmpty)?.let { candidateGuids += "imdb://$it" }
                }
                val guidMatches =
                    if (candidateGuids.isEmpty()) {
                        emptyMap()
                    } else {
                        mediaGraphReadRepository
                            .resolveMediaEntityIdsByExternalGuids(mediaType.miruMediaType, candidateGuids)
                            .bind()
                    }
                guidsByType[mediaType] = guidMatches

                val candidateKeys = LinkedHashSet<String>()
                for (req in group) {
                    val matchedByGuid =
                        req.externalIds.tmdbId?.let { guidMatches["tmdb://$it"] }
                            ?: req.externalIds.tvdbId?.let { guidMatches["tvdb://$it"] }
                            ?: req.externalIds.imdbId?.trim()?.let { guidMatches["imdb://$it"] }
                    if (matchedByGuid == null) {
                        req.candidateMediaKeys().forEach { candidateKeys += it }
                    }
                }
                keysByType[mediaType] =
                    if (candidateKeys.isEmpty()) {
                        emptyMap()
                    } else {
                        mediaGraphReadRepository
                            .resolveMediaEntityIdsByRatingKeys(mediaType.miruMediaType, candidateKeys)
                            .bind()
                    }
            }

            CanonicalMediaEntityLookup(guidsByType = guidsByType, keysByType = keysByType)
        }

    private fun buildCrossSourceMetadataIndex(
        cachedRecords: List<MediaRequestCacheRecord>,
    ): Map<Pair<CanonicalRequestMediaType, Long>, CrossSourceMediaMetadata> {
        val index = HashMap<Pair<CanonicalRequestMediaType, Long>, CrossSourceMediaMetadata>()
        for (record in cachedRecords) {
            val tmdbId = record.tmdbId ?: continue
            val title = record.title?.trim()?.takeIf(String::isNotEmpty)
            val posterPath = normalizeTmdbPosterPath(record.detail.posterPath)
            if (title == null && posterPath == null) continue
            val key = record.mediaType to tmdbId
            val existing = index[key]
            index[key] =
                if (existing == null) {
                    CrossSourceMediaMetadata(title = title, year = record.year, posterPath = posterPath)
                } else {
                    CrossSourceMediaMetadata(
                        title = existing.title ?: title,
                        year = existing.year ?: record.year,
                        posterPath = existing.posterPath ?: posterPath,
                    )
                }
        }
        return index
    }

    private suspend fun resolveMissingProviderMetadata(
        provider: CanonicalRequestProvider,
        requests: List<CanonicalMediaRequest>,
        mediaEntityLookup: CanonicalMediaEntityLookup,
        entityMetadata: Map<Long, MediaRequestEntityMetadata>,
        existingByExternalId: Map<String, MediaRequestCacheRecord>,
        crossSourceMetadata: Map<Pair<CanonicalRequestMediaType, Long>, CrossSourceMediaMetadata>,
    ): Map<Pair<CanonicalRequestMediaType, Long>, CanonicalMediaTitleInfo> {
        val nowMs = clock()
        pruneExpiredMetadataCooldowns(nowMs)
        val missingKeys =
            selectMetadataLookupKeys(
                provider = provider,
                requests = requests,
                mediaEntityLookup = mediaEntityLookup,
                entityMetadata = entityMetadata,
                existingByExternalId = existingByExternalId,
                crossSourceMetadata = crossSourceMetadata,
                nowMs = nowMs,
            )
        if (missingKeys.isEmpty()) return emptyMap()

        val batchResults = provider.fetchMediaTitleInfoBatch(missingKeys)
        val resolved = HashMap<Pair<CanonicalRequestMediaType, Long>, CanonicalMediaTitleInfo>(missingKeys.size)
        for (item in missingKeys) {
            val (mediaType, tmdbId) = item
            val cooldownKey =
                MetadataLookupKey(
                    sourceType = provider.source.providerType.trim().lowercase(Locale.ROOT),
                    sourceInstanceId = provider.source.instanceId,
                    mediaType = mediaType,
                    tmdbId = tmdbId,
                )
            val outcome = batchResults[item] ?: Either.Right(null)
            when (outcome) {
                is Either.Left -> {
                    val err = outcome.value
                    mediaRequestSyncLogger.warn(
                        "Failed to fetch request metadata from {} ({}) for {} tmdbId={}: {}",
                        provider.source.providerType,
                        provider.source.instanceId,
                        mediaType.wireValue,
                        tmdbId,
                        redactRequestSyncError(err),
                    )
                    if (err is MiruError.NotFound) {
                        recordMetadataCooldown(cooldownKey, nowMs)
                    }
                }
                is Either.Right -> {
                    val info = outcome.value
                    val cleanTitle = info?.title?.trim()?.takeIf(String::isNotEmpty)
                    val cleanPoster = normalizeTmdbPosterPath(info?.posterPath)
                    if (cleanTitle == null) {
                        recordMetadataCooldown(cooldownKey, nowMs)
                    } else {
                        resolved[item] =
                            CanonicalMediaTitleInfo(
                                title = cleanTitle,
                                year = info.year,
                                posterPath = cleanPoster,
                            )
                        if (cleanPoster == null) {
                            recordMetadataCooldown(cooldownKey, nowMs)
                        } else {
                            metadataCooldowns.remove(cooldownKey)
                        }
                    }
                }
            }
        }
        return resolved
    }

    private fun selectMetadataLookupKeys(
        provider: CanonicalRequestProvider,
        requests: List<CanonicalMediaRequest>,
        mediaEntityLookup: CanonicalMediaEntityLookup,
        entityMetadata: Map<Long, MediaRequestEntityMetadata>,
        existingByExternalId: Map<String, MediaRequestCacheRecord>,
        crossSourceMetadata: Map<Pair<CanonicalRequestMediaType, Long>, CrossSourceMediaMetadata>,
        nowMs: Long,
    ): List<Pair<CanonicalRequestMediaType, Long>> {
        if (maxTitleFallbackLookups <= 0) return emptyList()
        val normalizedSourceType = provider.source.providerType.trim().lowercase(Locale.ROOT)
        val instanceId = provider.source.instanceId
        val missingTitleKeys = LinkedHashSet<Pair<CanonicalRequestMediaType, Long>>()
        val missingPosterOnlyKeys = LinkedHashSet<Pair<CanonicalRequestMediaType, Long>>()
        for (req in requests) {
            val tmdbId = req.externalIds.tmdbId ?: continue
            val entityId = mediaEntityLookup.resolve(req)
            val meta = entityId?.let { entityMetadata[it] }
            val existing = existingByExternalId[req.externalId]
            val key = req.mediaType to tmdbId
            val cross = crossSourceMetadata[key]
            val hasTitle =
                !req.title.isNullOrBlank() ||
                    !meta?.title.isNullOrBlank() ||
                    !existing?.title.isNullOrBlank() ||
                    !cross?.title.isNullOrBlank()
            val hasLiveEntityPoster = meta?.liveRatingKey != null && !meta.thumbPath.isNullOrBlank()
            val hasPoster =
                hasLiveEntityPoster ||
                    normalizeTmdbPosterPath(existing?.detail?.posterPath) != null ||
                    cross?.posterPath != null
            if (hasTitle && hasPoster) continue
            val cooldownKey = MetadataLookupKey(normalizedSourceType, instanceId, req.mediaType, tmdbId)
            if (isInMetadataCooldown(cooldownKey, nowMs)) continue
            if (!hasTitle) {
                missingTitleKeys += key
                if (missingTitleKeys.size >= maxTitleFallbackLookups) break
            } else {
                missingPosterOnlyKeys += key
            }
        }
        val selected = LinkedHashSet<Pair<CanonicalRequestMediaType, Long>>(maxTitleFallbackLookups)
        for (key in missingTitleKeys) {
            selected += key
            if (selected.size >= maxTitleFallbackLookups) return selected.toList()
        }
        for (key in missingPosterOnlyKeys) {
            selected += key
            if (selected.size >= maxTitleFallbackLookups) return selected.toList()
        }
        return selected.toList()
    }

    private fun isInMetadataCooldown(
        key: MetadataLookupKey,
        nowMs: Long,
    ): Boolean {
        val attemptedAtMs = metadataCooldowns[key] ?: return false
        return if (nowMs - attemptedAtMs < metadataCooldownMs) {
            true
        } else {
            metadataCooldowns.remove(key)
            false
        }
    }

    private fun recordMetadataCooldown(
        key: MetadataLookupKey,
        nowMs: Long,
    ) {
        metadataCooldowns.remove(key)
        metadataCooldowns[key] = nowMs
        while (metadataCooldowns.size > MAX_METADATA_COOLDOWN_ENTRIES) {
            val oldestKey = metadataCooldowns.keys.firstOrNull() ?: break
            metadataCooldowns.remove(oldestKey)
        }
    }

    private fun pruneExpiredMetadataCooldowns(nowMs: Long) {
        val iterator = metadataCooldowns.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowMs - entry.value >= metadataCooldownMs) {
                iterator.remove()
            }
        }
    }

    private fun mergeFallbackMetadata(
        cross: CrossSourceMediaMetadata?,
        fetched: CanonicalMediaTitleInfo?,
    ): CanonicalMediaTitleInfo? {
        if (cross == null && fetched == null) return null
        val title = cross?.title ?: fetched?.title?.trim()?.takeIf(String::isNotEmpty)
        val year = cross?.year ?: fetched?.year
        val posterPath = cross?.posterPath ?: normalizeTmdbPosterPath(fetched?.posterPath)
        if (title == null && posterPath == null) return null
        return CanonicalMediaTitleInfo(title = title.orEmpty(), year = year, posterPath = posterPath)
    }

    private fun notifyRequestChangesBestEffort(
        afterRecords: List<MediaRequestCacheRecord>,
        tracker: SyncRequestChangeTracker,
        actorContext: MediaRequestActorContext,
    ) {
        val plan = selectRequestNotifications(afterRecords, tracker)
        dispatchMediaRequestNotifications(
            plan = plan,
            sourceDisplayNames = tracker.sourceDisplayNames,
            actorContext = actorContext,
            nowMs = clock(),
            userNotificationEmitter = userNotificationEmitter,
            webhookEmitter = webhookEmitter,
        )
    }

    private suspend fun buildActorContext(): Either<MiruError, MediaRequestActorContext> =
        either {
            val users = userRepository.findAll().bind()
            val mediaUserToAccount = authAccountRepository.findAllMediaUserLinks().bind()
            val accounts = authAccountRepository.findAll().bind()
            MediaRequestActorContext.from(
                users = users,
                mediaUserToAccount = mediaUserToAccount,
                accounts = accounts,
                authMode = authMode,
            )
        }
}
