package app.hononeko.miru.library.collector

import app.hononeko.miru.adapter.DelegatingMediaServerAdapter
import app.hononeko.miru.adapter.LibraryCatalogCapability
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibrarySectionCounts
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.logging.kv
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.port.withBackgroundWritePriority
import app.hononeko.miru.persistence.repository.LibraryAccessRepository
import app.hononeko.miru.persistence.repository.LibraryAnalyticsRepository
import app.hononeko.miru.persistence.repository.LibraryCatalogRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.library.LibrarySyncTrigger
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import app.hononeko.miru.library.LibraryAggregates
import app.hononeko.miru.library.LibrarySyncMode
import app.hononeko.miru.library.LibrarySyncSummary

@Suppress("LongParameterList", "TooManyFunctions")
class LibraryStatsCollector(
    private val adapter: MediaServerAdapter,
    private val serverIdProvider: suspend () -> Either<MiruError, String>,
    private val libraryCatalogRepository: LibraryCatalogRepository,
    private val libraryAccessRepository: LibraryAccessRepository,
    private val libraryAnalyticsRepository: LibraryAnalyticsRepository,
    private val mediaGraphReadRepository: MediaGraphReadRepository,
    private val scope: CoroutineScope,
    private val deepScanInterval: Duration = DEFAULT_DEEP_SCAN_INTERVAL,
    private val accessSyncInterval: Duration = DEFAULT_ACCESS_SYNC_INTERVAL,
    private val pageSize: Int = DEFAULT_PAGE_SIZE,
    private val timelineDebounceWindow: Duration = DEFAULT_TIMELINE_DEBOUNCE_WINDOW,
    private val timelineMaxWait: Duration = DEFAULT_TIMELINE_MAX_WAIT,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    private val incrementalMaxPages: Int = DEFAULT_INCREMENTAL_MAX_PAGES,
    private val snapshotRetentionDays: Int = DEFAULT_SNAPSHOT_RETENTION_DAYS,
    private val compactionInterval: Duration = DEFAULT_COMPACTION_INTERVAL,
    private val enablePeriodicLoop: Boolean = true,
    private val onLibrarySynced: (suspend () -> Unit)? = null,
    private val onDeepSyncCompleted: (suspend () -> Unit)? = null,
    private val excludedSectionsProvider: suspend (String) -> Set<String> = { emptySet() },
    private val featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
    maxPendingDirtySections: Int = DirtySectionTracker.DEFAULT_MAX_PENDING_SECTIONS,
    private val maxNewlyAddedGroups: Int = BoundedNewlyAddedAggregator.DEFAULT_MAX_GROUPS,
) : RealtimeLifecycle,
    LibrarySyncTrigger {
    constructor(
        adapter: MediaServerAdapter,
        serverIdProvider: suspend () -> Either<MiruError, String>,
        libraryRepository: LibraryRepository,
        scope: CoroutineScope,
        deepScanInterval: Duration = DEFAULT_DEEP_SCAN_INTERVAL,
        accessSyncInterval: Duration = DEFAULT_ACCESS_SYNC_INTERVAL,
        pageSize: Int = DEFAULT_PAGE_SIZE,
        timelineDebounceWindow: Duration = DEFAULT_TIMELINE_DEBOUNCE_WINDOW,
        timelineMaxWait: Duration = DEFAULT_TIMELINE_MAX_WAIT,
        clock: () -> Long = System::currentTimeMillis,
        idGenerator: () -> String = { UUID.randomUUID().toString() },
        webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
        incrementalMaxPages: Int = DEFAULT_INCREMENTAL_MAX_PAGES,
        snapshotRetentionDays: Int = DEFAULT_SNAPSHOT_RETENTION_DAYS,
        compactionInterval: Duration = DEFAULT_COMPACTION_INTERVAL,
        enablePeriodicLoop: Boolean = true,
        onLibrarySynced: (suspend () -> Unit)? = null,
        onDeepSyncCompleted: (suspend () -> Unit)? = null,
        excludedSectionsProvider: suspend (String) -> Set<String> = { emptySet() },
        featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
        maxPendingDirtySections: Int = DirtySectionTracker.DEFAULT_MAX_PENDING_SECTIONS,
        maxNewlyAddedGroups: Int = BoundedNewlyAddedAggregator.DEFAULT_MAX_GROUPS,
    ) : this(
        adapter = adapter,
        serverIdProvider = serverIdProvider,
        libraryCatalogRepository = libraryRepository,
        libraryAccessRepository = libraryRepository,
        libraryAnalyticsRepository = libraryRepository,
        mediaGraphReadRepository = libraryRepository,
        scope = scope,
        deepScanInterval = deepScanInterval,
        accessSyncInterval = accessSyncInterval,
        pageSize = pageSize,
        timelineDebounceWindow = timelineDebounceWindow,
        timelineMaxWait = timelineMaxWait,
        clock = clock,
        idGenerator = idGenerator,
        webhookEmitter = webhookEmitter,
        incrementalMaxPages = incrementalMaxPages,
        snapshotRetentionDays = snapshotRetentionDays,
        compactionInterval = compactionInterval,
        enablePeriodicLoop = enablePeriodicLoop,
        onLibrarySynced = onLibrarySynced,
        onDeepSyncCompleted = onDeepSyncCompleted,
        excludedSectionsProvider = excludedSectionsProvider,
        featurePolicy = featurePolicy,
        maxPendingDirtySections = maxPendingDirtySections,
        maxNewlyAddedGroups = maxNewlyAddedGroups,
    )
    init {
        require(deepScanInterval.isPositive()) { "deepScanInterval must be positive" }
        require(accessSyncInterval.isPositive()) { "accessSyncInterval must be positive" }
        require(pageSize > 0) { "pageSize must be positive" }
        require(timelineDebounceWindow.isPositive()) { "timelineDebounceWindow must be positive" }
        require(timelineMaxWait >= timelineDebounceWindow) { "timelineMaxWait must be >= timelineDebounceWindow" }
        require(incrementalMaxPages > 0) { "incrementalMaxPages must be positive" }
        require(snapshotRetentionDays > 0) { "snapshotRetentionDays must be positive" }
        require(compactionInterval.isPositive()) { "compactionInterval must be positive" }
        require(maxNewlyAddedGroups > 0) { "maxNewlyAddedGroups must be positive" }
    }

    private data class DeepSectionOutcome(
        val itemsSynced: Int,
        val prunedItems: Int,
    )

    private data class IncrementalSectionOutcome(
        val itemsSynced: Int,
        val snapshotsCreated: Int,
    )

    private val logger = LoggerFactory.getLogger(LibraryStatsCollector::class.java)
    private val accessSyncMutex = Mutex()
    private val lifecycleLock = Any()
    private val dirtyTracker = DirtySectionTracker(maxPendingSections = maxPendingDirtySections)
    private val catalogSync = CatalogSyncCoordinator(dirtyTracker)
    private val emptyParentTracker = EmptyParentTracker()
    private val lastSyncGenerationMs = AtomicLong(0L)
    private var job: Job? = null
    private var lastCompactionAtMs: Long? = null

    private val _syncEvents =
        MutableSharedFlow<LibrarySyncSummary>(
            extraBufferCapacity = SYNC_EVENT_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val syncEvents: SharedFlow<LibrarySyncSummary> = _syncEvents.asSharedFlow()

    override fun start() {
        if (adapter.libraryCatalog == null) {
            logger.debug("Skipping LibraryStatsCollector start for {}: libraries not supported", adapter.serverType)
            return
        }
        synchronized(lifecycleLock) {
            if (job?.isActive == true) return
            job = scope.launch(CoroutineName("library-stats-collector")) { run() }
        }
    }

    override suspend fun stop() {
        val current = synchronized(lifecycleLock) { job.also { job = null } }
        current?.cancelAndJoin()
    }

    override suspend fun triggerSync(
        deep: Boolean,
        sectionKey: String?,
    ): Either<MiruError, LibrarySyncSummary> =
        triggerSync(deep = deep, sectionKey = sectionKey, allowSkipDisabled = false)

    suspend fun triggerSync(
        deep: Boolean,
        sectionKey: String?,
        allowSkipDisabled: Boolean,
    ): Either<MiruError, LibrarySyncSummary> =
        if (deep) {
            syncDeep(sectionKeyFilter = sectionKey, allowSkipDisabled = allowSkipDisabled)
        } else {
            syncFastCounts(sectionKeyFilter = sectionKey, allowSkipDisabled = allowSkipDisabled)
        }

    private fun deepSyncInProgressConflict(): MiruError.Conflict =
        MiruError.Conflict("A deep library sync is already in progress for this server")

    suspend fun syncFastCounts(
        sectionKeyFilter: String? = null,
        allowSkipDisabled: Boolean = false,
    ): Either<MiruError, LibrarySyncSummary> {
        var resolvedServerId: String? = null
        var shouldNotifySynced = false
        val outcome =
            catalogSync.withLock(
                initialMode = ActiveCatalogSync.FAST,
                onDeepActive = { Either.Left(deepSyncInProgressConflict()) },
            ) {
                withBackgroundWritePriority {
                    syncFastCountsLocked(
                        sectionKeyFilter = sectionKeyFilter,
                        allowSkipDisabledSectionFilter = allowSkipDisabled,
                        onServerIdResolved = { resolvedServerId = it },
                        deferSuccessNotification = { shouldNotifySynced = true },
                    )
                }
            }
        if (outcome.isRight()) {
            resolvedServerId?.let { syncLibraryAccessBestEffort(it) }
            if (shouldNotifySynced) {
                onLibrarySynced?.invoke()
            }
        }
        return outcome
    }

    suspend fun syncDeep(
        sectionKeyFilter: String? = null,
        allowSkipDisabled: Boolean = false,
    ): Either<MiruError, LibrarySyncSummary> {
        var resolvedServerId: String? = null
        var shouldNotifySynced = false
        val outcome =
            catalogSync.withLock(
                initialMode = ActiveCatalogSync.DEEP,
                onDeepActive = { Either.Left(deepSyncInProgressConflict()) },
            ) {
                withBackgroundWritePriority {
                    syncDeepLocked(
                        sectionKeyFilter = sectionKeyFilter,
                        allowSkipDisabledSectionFilter = allowSkipDisabled,
                        onServerIdResolved = { resolvedServerId = it },
                        deferSuccessNotification = { shouldNotifySynced = true },
                    )
                }
            }
        if (outcome.isRight()) {
            resolvedServerId?.let { syncLibraryAccessBestEffort(it) }
            if (shouldNotifySynced) {
                onLibrarySynced?.invoke()
            }
        }
        return outcome
    }

    /**
     * Checks whether this server has cached media items with unsynced metadata (`metadata_synced_at_ms IS NULL`)
     * and runs a deep sync scoped to only those sections. Returns `null` when all cached items are already enriched
     * or when a deep sync is already active on this server.
     */
    suspend fun enrichMetadataIfNeeded(): Either<MiruError, LibrarySyncSummary?> {
        var resolvedServerId: String? = null
        var shouldNotifySynced = false
        val outcome: Either<MiruError, LibrarySyncSummary?> =
            catalogSync.withLock(
                initialMode = ActiveCatalogSync.FAST,
                onDeepActive = { Either.Right(null) },
            ) {
                if (adapter.libraryCatalog == null) {
                    return@withLock Either.Right(null)
                }
                withBackgroundWritePriority {
                    either {
                        val serverId = serverIdProvider().bind()
                        val pendingSections = libraryCatalogRepository.findSectionKeysNeedingMetadataEnrichment(serverId).bind()
                        if (pendingSections.isEmpty()) {
                            null
                        } else {
                            catalogSync.promoteToDeep()
                            syncDeepLocked(
                                sectionKeyFilter = null,
                                sectionKeysFilter = pendingSections,
                                onServerIdResolved = { resolvedServerId = it },
                                deferSuccessNotification = { shouldNotifySynced = true },
                            ).bind()
                        }
                    }
                }
            }
        if (outcome.getOrNull() != null) {
            resolvedServerId?.let { syncLibraryAccessBestEffort(it) }
            if (shouldNotifySynced) {
                onLibrarySynced?.invoke()
            }
        }
        return outcome
    }

    suspend fun syncTimelineIncremental(sectionKeyFilter: String? = null): Either<MiruError, LibrarySyncSummary> =
        catalogSync.withLock(
            initialMode = ActiveCatalogSync.FAST,
            onDeepActive = {
                catalogSync.deferTimelineDuringDeepSync(sectionKeyFilter)
                Either.Right(emptySyncSummary(LibrarySyncMode.FAST))
            },
        ) {
            withBackgroundWritePriority {
                syncTimelineIncrementalLocked(sectionKeyFilter)
            }
        }

    suspend fun compactOldSnapshots(): Either<MiruError, Int> =
        catalogSync.withLock(initialMode = ActiveCatalogSync.FAST) {
            withBackgroundWritePriority {
                compactOldSnapshotsLocked()
            }
        }

    /**
     * Persists initial section counts immediately, then runs a one-time deep scan for:
     * - legacy upgrade backfills (cached episodes/tracks missing grandparent keys or episode indices), or
     * - non-excluded, non-empty sections that have never had a snapshot yet (new server/section bootstrap).
     *
     * Subsequent restarts of already-snapshotted servers remain fast-only.
     */
    suspend fun syncInitial(): Either<MiruError, LibrarySyncSummary> {
        var resolvedServerId: String? = null
        var fastSyncedNonEmptyKeys = emptySet<String>()
        var shouldNotifyFastSynced = false
        val fastOutcome: Either<MiruError, LibrarySyncSummary> =
            catalogSync.withLock(initialMode = ActiveCatalogSync.FAST) {
                if (adapter.libraryCatalog == null) {
                    return@withLock Either.Right(emptySyncSummary(LibrarySyncMode.FAST))
                }
                withBackgroundWritePriority {
                    syncFastCountsLocked(
                        sectionKeyFilter = null,
                        onServerIdResolved = { resolvedServerId = it },
                        onNonEmptySectionsSynced = { fastSyncedNonEmptyKeys = it },
                        deferSuccessNotification = { shouldNotifyFastSynced = true },
                    )
                }
            }
        val counted =
            fastOutcome.fold(
                ifLeft = { return fastOutcome },
                ifRight = { it },
            )
        val serverId = resolvedServerId
        if (serverId != null) {
            syncLibraryAccessBestEffort(serverId)
        }
        if (shouldNotifyFastSynced) {
            onLibrarySynced?.invoke()
        }
        if (serverId == null) {
            return Either.Right(counted)
        }
        return runInitialDeepBootstrapIfNeeded(
            serverId = serverId,
            fastSyncedNonEmptyKeys = fastSyncedNonEmptyKeys,
            fastSummary = counted,
        )
    }

    private suspend fun runInitialDeepBootstrapIfNeeded(
        serverId: String,
        fastSyncedNonEmptyKeys: Set<String>,
        fastSummary: LibrarySyncSummary,
    ): Either<MiruError, LibrarySyncSummary> {
        var shouldNotifyDeepSynced = false
        val deepOutcome: Either<MiruError, LibrarySyncSummary> =
            catalogSync.withLock(initialMode = ActiveCatalogSync.FAST) {
                if (adapter.libraryCatalog == null) {
                    return@withLock Either.Right(fastSummary)
                }
                withBackgroundWritePriority {
                    either {
                        if (serverIdProvider().getOrNull() != serverId) {
                            return@either fastSummary
                        }
                        val needsUpgradeBackfill =
                            libraryCatalogRepository.lacksGrandparentKeys(serverId).bind() ||
                                (
                                    !adapter.capabilities.supportsMediaChildren &&
                                        libraryCatalogRepository.lacksEpisodeIndices(serverId).bind()
                                )
                        if (needsUpgradeBackfill) {
                            catalogSync.promoteToDeep()
                            syncDeepLocked(
                                sectionKeyFilter = null,
                                deferSuccessNotification = { shouldNotifyDeepSynced = true },
                            ).bind()
                        } else if (fastSyncedNonEmptyKeys.isNotEmpty()) {
                            val unsnapshottedSections =
                                libraryCatalogRepository
                                    .findUnsnapshottedNonEmptySectionKeys(serverId)
                                    .bind()
                                    .intersect(fastSyncedNonEmptyKeys)
                            if (unsnapshottedSections.isNotEmpty()) {
                                logger.info(
                                    "Starting initial background deep library scan for {} unsnapshotted section(s) {}",
                                    unsnapshottedSections.size,
                                    kv("serverId", serverId),
                                )
                                catalogSync.promoteToDeep()
                                syncDeepLocked(
                                    sectionKeyFilter = null,
                                    sectionKeysFilter = unsnapshottedSections,
                                    deferSuccessNotification = { shouldNotifyDeepSynced = true },
                                ).bind()
                            } else {
                                fastSummary
                            }
                        } else {
                            fastSummary
                        }
                    }
                }
            }
        if (deepOutcome.isRight() && shouldNotifyDeepSynced) {
            onLibrarySynced?.invoke()
        }
        return deepOutcome
    }

    suspend fun syncLibraryAccess(): Either<MiruError, Int> =
        accessSyncMutex.withLock {
            withBackgroundWritePriority {
                syncLibraryAccessLocked()
            }
        }

    private suspend fun syncLibraryAccessLocked(): Either<MiruError, Int> =
        either {
            val catalog = adapter.libraryCatalog
            if (!adapter.capabilities.supportsLibraryAccess || catalog == null) {
                return@either 0
            }
            val serverId = serverIdProvider().bind()
            val entries = catalog.fetchUserLibraryAccess().bind()
            val records = buildUserLibraryAccessRecords(serverId, entries, clock())
            val existing = libraryAccessRepository.findUserLibraryAccessByServer(serverId).getOrNull()
            if (existing == null || !haveSameUserLibraryAccess(existing, records)) {
                libraryAccessRepository.replaceUserLibraryAccess(serverId, records).bind()
                onLibrarySynced?.invoke()
            }
            records.size
        }

    private suspend fun syncLibraryAccessBestEffort(serverId: String) {
        val catalog = adapter.libraryCatalog
        if (!adapter.capabilities.supportsLibraryAccess || catalog == null) return
        accessSyncMutex.withLock {
            try {
                val entries =
                    catalog.fetchUserLibraryAccess().fold(
                        ifLeft = { error ->
                            logger.warn("Shared library access sync failed: {}", error.message)
                            return@withLock
                        },
                        ifRight = { it },
                    )
                val records = buildUserLibraryAccessRecords(serverId, entries, clock())
                val existing = libraryAccessRepository.findUserLibraryAccessByServer(serverId).getOrNull()
                if (existing != null && haveSameUserLibraryAccess(existing, records)) {
                    return@withLock
                }
                withBackgroundWritePriority {
                    libraryAccessRepository.replaceUserLibraryAccess(serverId, records)
                }.onLeft { error ->
                    logger.warn("Failed to persist shared library access: {}", error.message)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Unexpected error during shared library access sync: {}", e.message)
            }
        }
    }

    private suspend fun syncFastCountsLocked(
        sectionKeyFilter: String?,
        allowSkipDisabledSectionFilter: Boolean = false,
        onServerIdResolved: (String) -> Unit = {},
        onNonEmptySectionsSynced: (Set<String>) -> Unit = {},
        deferSuccessNotification: (() -> Unit)? = null,
    ): Either<MiruError, LibrarySyncSummary> =
        either {
            val catalog =
                adapter.libraryCatalog ?: return@either emptySyncSummary(LibrarySyncMode.FAST)
            val serverId = serverIdProvider().bind()
            onServerIdResolved(serverId)
            val nowMs = clock()
            val targetSections =
                resolveTargetSections(
                    catalog = catalog,
                    serverId = serverId,
                    sectionKeyFilter = sectionKeyFilter,
                    allowSkipDisabledSectionFilter = allowSkipDisabledSectionFilter,
                ).fold(
                    ifLeft = { error ->
                        emitSyncFailed(serverId, LibrarySyncMode.FAST, syncedSections = 0, failedSections = 1, error, nowMs)
                        raise(error)
                    },
                    ifRight = { it },
                )
            if (allowSkipDisabledSectionFilter && sectionKeyFilter != null && targetSections.isEmpty()) {
                return@either emptySyncSummary(LibrarySyncMode.FAST)
            }
            val existingByKey =
                libraryCatalogRepository.findSectionsByServerIncludingExcluded(serverId).bind().associateBy { it.sectionKey }

            var syncedSections = 0
            var failedSections = 0
            var firstError: MiruError? = null
            val nonEmptySyncedKeys = linkedSetOf<String>()

            for (section in targetSections) {
                fetchSectionCounts(catalog, section).fold(
                    ifLeft = { error ->
                        failedSections++
                        if (firstError == null) firstError = error
                        logger.warn(
                            "Fast count sync failed for section {} ({})",
                            kv("sectionKey", section.sectionKey),
                            error.message,
                        )
                    },
                    ifRight = { counts ->
                        val existing = existingByKey[section.sectionKey]
                        val record =
                            LibrarySectionRecord(
                                serverId = serverId,
                                sectionKey = section.sectionKey,
                                title = section.title,
                                sectionType = section.type.name.lowercase(),
                                itemCount = counts.itemCount,
                                childCount = counts.childCount,
                                leafCount = counts.leafCount,
                                totalSizeBytes = existing?.totalSizeBytes ?: 0L,
                                totalDurationMs = existing?.totalDurationMs ?: 0L,
                                lastSyncedAtMs = nowMs,
                                updatedAtMs = nowMs,
                            )
                        libraryCatalogRepository.upsertSection(record).bind()
                        emptyParentTracker.invalidate(serverId, section.sectionKey)
                        if (counts.isNonEmpty) {
                            nonEmptySyncedKeys += section.sectionKey
                        }
                        syncedSections += 1
                    },
                )
            }
            onNonEmptySectionsSynced(nonEmptySyncedKeys)

            val summary =
                LibrarySyncSummary(
                    mode = LibrarySyncMode.FAST,
                    syncedSections = syncedSections,
                    failedSections = failedSections,
                    totalItemsSynced = 0,
                    snapshotsCreated = 0,
                    prunedItems = 0,
                    syncedAtMs = nowMs,
                )
            if (firstError != null) {
                if (syncedSections > 0) {
                    onLibrarySynced?.invoke()
                    _syncEvents.tryEmit(summary)
                }
                emitSyncFailed(serverId, LibrarySyncMode.FAST, syncedSections, failedSections, firstError, nowMs)
                raise(firstError)
            }

            if (deferSuccessNotification != null) {
                deferSuccessNotification()
            } else {
                onLibrarySynced?.invoke()
            }
            _syncEvents.tryEmit(summary)
            emitSyncCompleted(serverId, summary)
            summary
        }

    private suspend fun syncDeepLocked(
        sectionKeyFilter: String?,
        sectionKeysFilter: Set<String>? = null,
        allowSkipDisabledSectionFilter: Boolean = false,
        onServerIdResolved: (String) -> Unit = {},
        deferSuccessNotification: (() -> Unit)? = null,
    ): Either<MiruError, LibrarySyncSummary> =
        either {
            val catalog =
                adapter.libraryCatalog ?: return@either emptySyncSummary(LibrarySyncMode.DEEP)
            val serverId = serverIdProvider().bind()
            onServerIdResolved(serverId)
            val nowMs = clock()
            val targetSections =
                resolveTargetSections(
                    catalog = catalog,
                    serverId = serverId,
                    sectionKeyFilter = sectionKeyFilter,
                    sectionKeysFilter = sectionKeysFilter,
                    allowSkipDisabledSectionFilter = allowSkipDisabledSectionFilter,
                ).fold(
                    ifLeft = { error ->
                        emitSyncFailed(serverId, LibrarySyncMode.DEEP, syncedSections = 0, failedSections = 1, error, nowMs)
                        raise(error)
                    },
                    ifRight = { it },
                )
            if (allowSkipDisabledSectionFilter && sectionKeyFilter != null && targetSections.isEmpty()) {
                return@either emptySyncSummary(LibrarySyncMode.DEEP)
            }

            var syncedSections = 0
            var failedSections = 0
            var totalItemsSynced = 0
            var snapshotsCreated = 0
            var prunedItems = 0
            var firstError: MiruError? = null

            for (section in targetSections) {
                syncSectionDeep(catalog = catalog, serverId = serverId, section = section).fold(
                    ifLeft = { error ->
                        failedSections++
                        if (firstError == null) firstError = error
                        logger.warn(
                            "Deep library scan aborted for section {} ({}): preserving existing cached items and snapshots",
                            kv("sectionKey", section.sectionKey),
                            error.message,
                        )
                    },
                    ifRight = { outcome ->
                        syncedSections += 1
                        totalItemsSynced += outcome.itemsSynced
                        snapshotsCreated++
                        prunedItems += outcome.prunedItems
                    },
                )
            }

            val summary =
                LibrarySyncSummary(
                    mode = LibrarySyncMode.DEEP,
                    syncedSections = syncedSections,
                    failedSections = failedSections,
                    totalItemsSynced = totalItemsSynced,
                    snapshotsCreated = snapshotsCreated,
                    prunedItems = prunedItems,
                    syncedAtMs = nowMs,
                )
            if (firstError != null) {
                if (syncedSections > 0) {
                    onLibrarySynced?.invoke()
                    onDeepSyncCompleted?.invoke()
                    _syncEvents.tryEmit(summary)
                }
                emitSyncFailed(serverId, LibrarySyncMode.DEEP, syncedSections, failedSections, firstError, nowMs)
                raise(firstError)
            }

            if (sectionKeyFilter == null && sectionKeysFilter == null) {
                compactOldSnapshotsIfDue()
            }
            if (deferSuccessNotification != null) {
                deferSuccessNotification()
            } else {
                onLibrarySynced?.invoke()
            }
            if (syncedSections > 0) {
                onDeepSyncCompleted?.invoke()
            }
            _syncEvents.tryEmit(summary)
            emitSyncCompleted(serverId, summary)
            summary
        }

    private suspend fun syncTimelineIncrementalLocked(sectionKeyFilter: String? = null): Either<MiruError, LibrarySyncSummary> =
        either {
            val catalog =
                adapter.libraryCatalog ?: return@either emptySyncSummary(LibrarySyncMode.FAST)
            val serverId = serverIdProvider().bind()
            val nowMs = clock()
            val targetSections =
                resolveTargetSections(
                    catalog = catalog,
                    serverId = serverId,
                    sectionKeyFilter = sectionKeyFilter,
                    allowSkipDisabledSectionFilter = true,
                ).fold(
                    ifLeft = { error ->
                        emitSyncFailed(serverId, LibrarySyncMode.FAST, syncedSections = 0, failedSections = 1, error, nowMs)
                        raise(error)
                    },
                    ifRight = { it },
                )
            if (targetSections.isEmpty()) {
                return@either emptySyncSummary(LibrarySyncMode.FAST)
            }

            var syncedSections = 0
            var failedSections = 0
            var totalItemsSynced = 0
            var snapshotsCreated = 0
            var prunedItems = 0
            var usedDeepFallback = false
            var firstError: MiruError? = null

            for (section in targetSections) {
                val existingSection = libraryCatalogRepository.findSection(serverId, section.sectionKey).bind()
                val latestSnapshot =
                    libraryCatalogRepository.findSnapshots(serverId, section.sectionKey, limit = 1).bind().firstOrNull()

                if (existingSection == null || latestSnapshot == null) {
                    syncSectionDeep(catalog = catalog, serverId = serverId, section = section).fold(
                        ifLeft = { error ->
                            failedSections++
                            if (firstError == null) firstError = error
                            logger.warn(
                                "Timeline deep fallback aborted for section {} ({}): preserving existing cached items and snapshots",
                                kv("sectionKey", section.sectionKey),
                                error.message,
                            )
                        },
                        ifRight = { outcome ->
                            syncedSections += 1
                            totalItemsSynced += outcome.itemsSynced
                            snapshotsCreated++
                            prunedItems += outcome.prunedItems
                            usedDeepFallback = true
                        },
                    )
                } else {
                    syncSectionIncremental(
                        catalog = catalog,
                        serverId = serverId,
                        section = section,
                        existingSection = existingSection,
                        latestSnapshot = latestSnapshot,
                    ).fold(
                        ifLeft = { error ->
                            failedSections++
                            if (firstError == null) firstError = error
                            logger.warn(
                                "Incremental timeline sync aborted for section {} ({})",
                                kv("sectionKey", section.sectionKey),
                                error.message,
                            )
                        },
                        ifRight = { outcome ->
                            syncedSections += 1
                            totalItemsSynced += outcome.itemsSynced
                            snapshotsCreated += outcome.snapshotsCreated
                        },
                    )
                }
            }

            val mode = if (usedDeepFallback) LibrarySyncMode.DEEP else LibrarySyncMode.FAST
            val summary =
                LibrarySyncSummary(
                    mode = mode,
                    syncedSections = syncedSections,
                    failedSections = failedSections,
                    totalItemsSynced = totalItemsSynced,
                    snapshotsCreated = snapshotsCreated,
                    prunedItems = prunedItems,
                    syncedAtMs = nowMs,
                )
            val failure = firstError
            if (failure != null) {
                if (syncedSections > 0) {
                    onLibrarySynced?.invoke()
                    if (usedDeepFallback) {
                        onDeepSyncCompleted?.invoke()
                    }
                    _syncEvents.tryEmit(summary)
                }
                emitSyncFailed(serverId, mode, syncedSections, failedSections, failure, nowMs)
                raise(failure)
            }

            onLibrarySynced?.invoke()
            if (usedDeepFallback && syncedSections > 0) {
                onDeepSyncCompleted?.invoke()
            }
            _syncEvents.tryEmit(summary)
            emitSyncCompleted(serverId, summary)
            summary
        }

    private suspend fun syncSectionIncremental(
        catalog: LibraryCatalogCapability,
        serverId: String,
        section: LibrarySectionInfo,
        existingSection: LibrarySectionRecord,
        latestSnapshot: LibrarySnapshotRecord,
    ): Either<MiruError, IncrementalSectionOutcome> =
        either {
            val remoteCounts = if (adapter.capabilities.hasFastSectionCounts) fetchSectionCounts(catalog, section).bind() else null
            val isHierarchical = section.type == LibrarySectionType.SHOW || section.type == LibrarySectionType.ARTIST
            val sectionTypeName = section.type.name.lowercase()
            val beforeCachedItemCount =
                if (remoteCounts == null && isHierarchical && !emptyParentTracker.hasSection(serverId, section.sectionKey)) {
                    libraryAnalyticsRepository.summarizeCachedSectionStats(serverId, section.sectionKey, sectionTypeName).bind().itemCount
                } else {
                    null
                }
            val leafItemType = leafLibraryItemType(section.type)
            val lookbackThresholdMs = (existingSection.lastSyncedAtMs ?: 0L) - TIMELINE_LOOKBACK_OVERLAP_MS
            val seenKeys = linkedSetOf<String>()
            val populatedParentKeys = linkedSetOf<String>()
            val cursorTracker = LibraryCursorTracker(provider = adapter.serverType)
            val newlyAdded = BoundedNewlyAddedAggregator(maxGroups = maxNewlyAddedGroups)
            var itemsSynced = 0

            var cursor: String? = null
            var pagesFetched = 0
            while (pagesFetched < incrementalMaxPages) {
                pagesFetched++
                val page = catalog.fetchRecentLibraryItemsPage(section.sectionKey, cursor, pageSize, leafItemType).bind()
                val items = page.items
                var allCachedAndOlderThanLookback = false
                if (items.isNotEmpty()) {
                    val inheritedShowMetadata = loadInheritedShowMetadata(mediaGraphReadRepository, serverId, section.type, items)
                    val uniquePageItems =
                        buildIncrementalPageItems(serverId, section, items, seenKeys, inheritedShowMetadata, clock())
                    allCachedAndOlderThanLookback = uniquePageItems.isNotEmpty()
                    if (uniquePageItems.isNotEmpty()) {
                        val pageKeys = uniquePageItems.mapTo(linkedSetOf()) { it.first.ratingKey }
                        val existingKeys = libraryCatalogRepository.findExistingRatingKeys(serverId, section.sectionKey, pageKeys).bind()
                        for ((item, cacheRecord) in uniquePageItems) {
                            item.grandparentRatingKey?.trim()?.takeIf { it.isNotEmpty() }?.let { populatedParentKeys += it }
                            if (item.ratingKey !in existingKeys) {
                                newlyAdded.record(item)
                                allCachedAndOlderThanLookback = false
                            } else if (cacheRecord.addedAtMs >= lookbackThresholdMs) {
                                allCachedAndOlderThanLookback = false
                            }
                        }
                        libraryCatalogRepository.upsertMediaItems(uniquePageItems.map { it.second }).map {}.bind()
                        itemsSynced += uniquePageItems.size
                        yield()
                    }
                }

                if (allCachedAndOlderThanLookback) break
                cursor = cursorTracker.nextCursor(page.nextCursor, pageWasEmpty = items.isEmpty()).bind() ?: break
            }

            val completedAtMs = clock()
            val parentType = if (section.type == LibrarySectionType.SHOW) LibraryItemType.SHOW else LibraryItemType.ARTIST
            val (counts, cachedSizeBytes, cachedDurationMs) =
                resolveIncrementalSectionStatsHelper(
                    serverId, section, existingSection, remoteCounts, populatedParentKeys, beforeCachedItemCount, emptyParentTracker,
                    fetchParentCount = { catalog.fetchLibraryCount(section.sectionKey, itemType = parentType) },
                    summarizeMedia = { libraryAnalyticsRepository.summarizeCachedSectionMedia(serverId, section.sectionKey) },
                    summarizeStats = {
                        libraryAnalyticsRepository.summarizeCachedSectionStats(serverId, section.sectionKey, sectionTypeName)
                    },
                ).bind()
            val hasItems = counts.leafCount > 0 || counts.itemCount > 0
            val totalSizeBytes = if (cachedSizeBytes == 0L && hasItems) existingSection.totalSizeBytes else cachedSizeBytes
            val totalDurationMs = if (cachedDurationMs == 0L && hasItems) existingSection.totalDurationMs else cachedDurationMs
            val snapshotsCreated =
                persistIncrementalSectionResult(serverId, section, counts, totalSizeBytes, totalDurationMs, completedAtMs, latestSnapshot)
                    .bind()
            emitLibraryItemAddedEvents(serverId, section, newlyAdded, completedAtMs)
            IncrementalSectionOutcome(itemsSynced = itemsSynced, snapshotsCreated = snapshotsCreated)
        }

    private suspend fun persistIncrementalSectionResult(
        serverId: String,
        section: LibrarySectionInfo,
        counts: LibrarySectionCounts,
        totalSizeBytes: Long,
        totalDurationMs: Long,
        completedAtMs: Long,
        latestSnapshot: LibrarySnapshotRecord,
    ): Either<MiruError, Int> =
        either {
            libraryCatalogRepository
                .upsertSection(
                    LibrarySectionRecord(
                        serverId = serverId,
                        sectionKey = section.sectionKey,
                        title = section.title,
                        sectionType = section.type.name.lowercase(),
                        itemCount = counts.itemCount,
                        childCount = counts.childCount,
                        leafCount = counts.leafCount,
                        totalSizeBytes = totalSizeBytes,
                        totalDurationMs = totalDurationMs,
                        lastSyncedAtMs = completedAtMs,
                        updatedAtMs = completedAtMs,
                    ),
                ).bind()
            val snapshotChanged =
                counts.itemCount != latestSnapshot.itemCount ||
                    counts.childCount != latestSnapshot.childCount ||
                    counts.leafCount != latestSnapshot.leafCount ||
                    totalSizeBytes != latestSnapshot.totalSizeBytes
            if (snapshotChanged) {
                libraryCatalogRepository
                    .insertSnapshot(
                        LibrarySnapshotRecord(
                            id = idGenerator(),
                            serverId = serverId,
                            sectionKey = section.sectionKey,
                            capturedAtMs = completedAtMs,
                            itemCount = counts.itemCount,
                            childCount = counts.childCount,
                            leafCount = counts.leafCount,
                            totalSizeBytes = totalSizeBytes,
                            totalDurationMs = totalDurationMs,
                            aggregatesJson = latestSnapshot.aggregatesJson,
                        ),
                    ).bind()
                1
            } else {
                0
            }
        }

    private suspend fun compactOldSnapshotsLocked(): Either<MiruError, Int> {
        val nowMs = clock()
        val olderThanMs = nowMs - snapshotRetentionDays.toLong() * MILLIS_PER_DAY
        return libraryCatalogRepository.compactSnapshots(olderThanMs).onRight { deleted ->
            lastCompactionAtMs = nowMs
            if (deleted > 0) {
                logger.info(
                    "Compacted old library snapshots {} {}",
                    kv("deleted", deleted),
                    kv("retentionDays", snapshotRetentionDays),
                )
            }
        }
    }

    private suspend fun compactOldSnapshotsIfDue() {
        val nowMs = clock()
        val lastRun = lastCompactionAtMs
        if (lastRun != null && nowMs - lastRun < compactionInterval.inWholeMilliseconds) {
            return
        }
        try {
            compactOldSnapshotsLocked().onLeft { error ->
                logger.warn("Library snapshot compaction failed: {}", error.message)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Unexpected error during library snapshot compaction: {}", e.message)
        }
    }

    private fun nextSyncGenerationMs(): Long =
        lastSyncGenerationMs.updateAndGet { prev -> maxOf(clock(), prev + 1L) }

    private suspend fun fetchDeepParentMetadata(
        catalog: LibraryCatalogCapability,
        section: LibrarySectionInfo,
    ): ParentMetadataResult {
        val parentItemType =
            when (section.type) {
                LibrarySectionType.SHOW -> LibraryItemType.SHOW
                LibrarySectionType.ARTIST -> LibraryItemType.ARTIST
                else -> return ParentMetadataResult.EMPTY
            }
        return fetchSectionParentMetadata(
            catalog = catalog,
            sectionKey = section.sectionKey,
            parentItemType = parentItemType,
            pageSize = pageSize,
            logger = logger,
            provider = adapter.serverType,
        )
    }

    private suspend fun syncSectionDeep(
        catalog: LibraryCatalogCapability,
        serverId: String,
        section: LibrarySectionInfo,
    ): Either<MiruError, DeepSectionOutcome> =
        either {
            val isHierarchical =
                section.type == LibrarySectionType.SHOW || section.type == LibrarySectionType.ARTIST
            val fastHierarchyCounts =
                if (isHierarchical && adapter.capabilities.hasFastSectionCounts) {
                    fetchSectionCounts(catalog, section).bind()
                } else {
                    null
                }
            val leafItemType = leafLibraryItemType(section.type)
            val parentMetadata = fetchDeepParentMetadata(catalog, section)
            val showMetadataByKey = parentMetadata.metadataByKey
            val trackNewlyAdded =
                libraryAnalyticsRepository
                    .findRecentlyAdded(serverId, section.sectionKey, limit = 1)
                    .getOrNull()
                    ?.isNotEmpty() == true
            val newlyAdded = BoundedNewlyAddedAggregator(maxGroups = maxNewlyAddedGroups)

            val syncGenerationMs = nextSyncGenerationMs()
            val initialCapacity = maxOf(64, (fastHierarchyCounts?.leafCount ?: pageSize).coerceAtMost(4_096))
            val seenRatingKeys = CompactRatingKeySet(initialCapacity = initialCapacity)
            val cursorTracker = LibraryCursorTracker(provider = adapter.serverType)
            val countAccumulator =
                createDeepCountAccumulator(serverId, section, parentMetadata, emptyParentTracker, isHierarchical, fastHierarchyCounts)
            val byResolution = linkedMapOf<String, Int>()
            val byVideoCodec = linkedMapOf<String, Int>()
            val byAudioCodec = linkedMapOf<String, Int>()
            var totalSizeBytes = 0L
            var totalDurationMs = 0L
            var itemsSynced = 0

            var cursor: String? = null
            while (true) {
                val page =
                    catalog.fetchLibraryItemsPage(section.sectionKey, cursor, pageSize, leafItemType).bind()
                val items = page.items
                if (items.isNotEmpty()) {
                    val pageSeenKeys = HashSet<String>(items.size)
                    val uniqueRawItems =
                        items.filter { item ->
                            item.ratingKey.isNotBlank() && seenRatingKeys.add(item.ratingKey).also { added ->
                                if (added) pageSeenKeys.add(item.ratingKey)
                            }
                        }
                    val existingPageKeys =
                        if (trackNewlyAdded && pageSeenKeys.isNotEmpty()) {
                            libraryCatalogRepository.findExistingRatingKeys(
                                serverId,
                                section.sectionKey,
                                pageSeenKeys,
                            ).getOrNull().orEmpty()
                        } else {
                            emptySet()
                        }
                    val pageItems =
                        uniqueRawItems.map { item ->
                            if (trackNewlyAdded && item.ratingKey !in existingPageKeys) {
                                newlyAdded.record(item)
                            }
                            countAccumulator.record(item)
                            totalSizeBytes += (item.fileSizeBytes ?: 0L).coerceAtLeast(0L)
                            totalDurationMs += (item.durationMs ?: 0L).coerceAtLeast(0L)
                            accumulateHistograms(section.type, item, byResolution, byVideoCodec, byAudioCodec)
                            val enrichedItem =
                                if (showMetadataByKey.isNotEmpty()) {
                                    val gpKey = item.grandparentRatingKey?.trim()?.takeIf { it.isNotEmpty() }
                                    item.mergeShowMetadata(gpKey?.let { showMetadataByKey[it] })
                                } else {
                                    item
                                }
                            enrichedItem.toCacheRecord(serverId, section.sectionKey, syncGenerationMs, markMetadataSynced = true)
                        }
                    if (pageItems.isNotEmpty()) {
                        libraryCatalogRepository.upsertMediaItems(pageItems).map {}.bind()
                        itemsSynced += pageItems.size
                        yield()
                    }
                }

                cursor = cursorTracker.nextCursor(page.nextCursor, pageWasEmpty = items.isEmpty()).bind() ?: break
            }

            val resolution =
                finalizeDeepSectionCounts(
                    fastHierarchyCounts, section, itemsSynced, parentMetadata, countAccumulator,
                ) { libraryCatalogRepository.findSection(serverId, section.sectionKey) }.bind()
            val completedAtMs = clock()
            val pruned =
                libraryCatalogRepository.deleteItemsUpdatedBefore(serverId, section.sectionKey, syncGenerationMs).bind()
            val aggregates = LibraryAggregates(byResolution.toMap(), byVideoCodec.toMap(), byAudioCodec.toMap())
            persistDeepSectionResult(serverId, section, resolution.counts, totalSizeBytes, totalDurationMs, completedAtMs, aggregates)
                .bind()
            if (resolution.shouldUpdateEmptyParents) {
                emptyParentTracker.replace(serverId, section.sectionKey, resolution.nextEmptyParentKeys)
            }
            emitLibraryItemAddedEvents(serverId, section, newlyAdded, completedAtMs)
            DeepSectionOutcome(itemsSynced = itemsSynced, prunedItems = pruned)
        }

    private suspend fun persistDeepSectionResult(
        serverId: String,
        section: LibrarySectionInfo,
        counts: LibrarySectionCounts,
        totalSizeBytes: Long,
        totalDurationMs: Long,
        completedAtMs: Long,
        aggregates: LibraryAggregates,
    ): Either<MiruError, Unit> =
        either {
            val sectionRecord =
                LibrarySectionRecord(
                    serverId = serverId,
                    sectionKey = section.sectionKey,
                    title = section.title,
                    sectionType = section.type.name.lowercase(),
                    itemCount = counts.itemCount,
                    childCount = counts.childCount,
                    leafCount = counts.leafCount,
                    totalSizeBytes = totalSizeBytes,
                    totalDurationMs = totalDurationMs,
                    lastSyncedAtMs = completedAtMs,
                    updatedAtMs = completedAtMs,
                )
            libraryCatalogRepository.upsertSection(sectionRecord).bind()

            val snapshot =
                LibrarySnapshotRecord(
                    id = idGenerator(),
                    serverId = serverId,
                    sectionKey = section.sectionKey,
                    capturedAtMs = completedAtMs,
                    itemCount = counts.itemCount,
                    childCount = counts.childCount,
                    leafCount = counts.leafCount,
                    totalSizeBytes = totalSizeBytes,
                    totalDurationMs = totalDurationMs,
                    aggregatesJson = MiruJson.encodeToString(aggregates),
                )
            libraryCatalogRepository.insertSnapshot(snapshot).bind()
        }

    private suspend fun resolveTargetSections(
        catalog: LibraryCatalogCapability,
        serverId: String,
        sectionKeyFilter: String?,
        sectionKeysFilter: Set<String>? = null,
        allowSkipDisabledSectionFilter: Boolean = false,
    ): Either<MiruError, List<LibrarySectionInfo>> =
        resolveTargetLibrarySections(
            catalog = catalog,
            serverId = serverId,
            sectionKeyFilter = sectionKeyFilter,
            sectionKeysFilter = sectionKeysFilter,
            allowSkipDisabledSectionFilter = allowSkipDisabledSectionFilter,
            excludedSectionsProvider = excludedSectionsProvider,
            featurePolicy = featurePolicy,
        )

    private suspend fun run() {
        val dirtyEvents = Channel<Unit>(Channel.CONFLATED)
        val timelineSignals = Channel<Unit>(Channel.CONFLATED)
        val deepScanSignals = Channel<Unit>(Channel.CONFLATED)
        catalogSync.timelineWakeupCallback = { timelineSignals.trySend(Unit) }
        try {
            supervisorScope {
                launch(CoroutineName("library-timeline-events")) {
                    collectTimelineEvents(dirtyEvents)
                }

                launch(CoroutineName("library-timeline-debounce")) {
                    debounceTimeline(dirtyEvents, timelineSignals)
                }

                if (enablePeriodicLoop) {
                    launch(CoroutineName("library-periodic-deep-scan")) {
                        while (true) {
                            delay(deepScanInterval)
                            deepScanSignals.send(Unit)
                        }
                    }

                    if (adapter.capabilities.supportsLibraryAccess) {
                        // Runs independently of catalog sync so user-library access sync never
                        // stalls behind long deep catalog scans.
                        launch(CoroutineName("library-periodic-access-sync")) {
                            while (true) {
                                delay(accessSyncInterval)
                                runSafeAccessSync("periodic library access sync") { syncLibraryAccess() }
                            }
                        }
                    }
                }

                launch(CoroutineName("library-sync-actor")) {
                    runSyncActor(deepScanSignals = deepScanSignals, timelineSignals = timelineSignals)
                }
            }
        } finally {
            catalogSync.timelineWakeupCallback = null
        }
    }

    private suspend fun collectTimelineEvents(dirtyEvents: Channel<Unit>) {
        val events =
            (adapter as? DelegatingMediaServerAdapter)?.stableEvents()
                ?: adapter.realtimeEvents?.events()
                ?: emptyFlow()
        events
            .filterIsInstance<MediaServerEvent.TimelineEvent>()
            .catch { e -> logger.warn("Timeline event stream failed: {}", e.message) }
            .collect { event ->
                val sectionId = event.sectionId?.trim()?.takeIf { it.isNotEmpty() }
                if (sectionId != null) {
                    val serverId = serverIdProvider().getOrNull()
                    if (serverId != null && sectionId in excludedSectionsProvider(serverId)) {
                        return@collect
                    }
                }
                dirtyTracker.record(sectionId)
                dirtyEvents.trySend(Unit)
            }
    }

    private suspend fun CoroutineScope.runSyncActor(
        deepScanSignals: ReceiveChannel<Unit>,
        timelineSignals: Channel<Unit>,
    ) {
        var consecutiveTimelineFailures = 0
        var timelineBackoffUntilMs = 0L
        var retryWakeupJob: Job? = null

        fun scheduleBackoffRetry(delayMs: Long) {
            if (retryWakeupJob?.isActive == true) return
            retryWakeupJob =
                launch(CoroutineName("library-timeline-backoff-retry")) {
                    delay(delayMs.coerceAtLeast(1L))
                    if (dirtyTracker.hasPending()) {
                        timelineSignals.trySend(Unit)
                    }
                }
        }

        if (runSafeSync("initial sync") { syncInitial() }) {
            consecutiveTimelineFailures = 0
            timelineBackoffUntilMs = 0L
        }
        while (true) {
            select {
                deepScanSignals.onReceive {
                    if (runSafeSync("periodic deep scan") { syncDeep(sectionKeyFilter = null) }) {
                        consecutiveTimelineFailures = 0
                        timelineBackoffUntilMs = 0L
                        retryWakeupJob?.cancel()
                        retryWakeupJob = null
                    }
                }
                timelineSignals.onReceive {
                    if (catalogSync.isDeepSyncActive()) {
                        catalogSync.markDeferredTimelineAfterDeepSync()
                        return@onReceive
                    }
                    val nowMs = clock()
                    if (nowMs < timelineBackoffUntilMs) {
                        val remainingMs = timelineBackoffUntilMs - nowMs
                        logger.debug(
                            "Deferring library timeline sync during failure backoff (remainingMs={})",
                            remainingMs,
                        )
                        scheduleBackoffRetry(remainingMs)
                    } else {
                        val batch = dirtyTracker.drain()
                        if (batch.isEmpty) return@onReceive
                        val failedSections = linkedSetOf<String>()
                        var failedAll = false
                        if (batch.allSections) {
                            if (
                                !runSafeSync("timeline incremental sync (all sections)") {
                                    syncTimelineIncremental(sectionKeyFilter = null)
                                }
                            ) {
                                failedAll = true
                            }
                        } else {
                            for (sectionKey in batch.sectionKeys) {
                                val ok =
                                    runSafeSync("timeline incremental sync ($sectionKey)") {
                                        syncTimelineIncremental(sectionKeyFilter = sectionKey)
                                    }
                                if (!ok) {
                                    failedSections += sectionKey
                                }
                            }
                        }
                        if (!failedAll && failedSections.isEmpty()) {
                            consecutiveTimelineFailures = 0
                            timelineBackoffUntilMs = 0L
                        } else {
                            // Preserve failed sections across backoff so they are never silently dropped.
                            dirtyTracker.requeue(allSections = failedAll, sectionKeys = failedSections)
                            consecutiveTimelineFailures++
                            val backoffMs = computeTimelineBackoffMs(consecutiveTimelineFailures)
                            timelineBackoffUntilMs = clock() + backoffMs
                            scheduleBackoffRetry(backoffMs)
                        }
                    }
                }
            }
        }
    }

    private suspend fun debounceTimeline(
        dirtyEvents: ReceiveChannel<Unit>,
        timelineSignals: Channel<Unit>,
    ) {
        while (true) {
            dirtyEvents.receive()
            withTimeoutOrNull(timelineMaxWait) {
                while (true) {
                    withTimeoutOrNull(timelineDebounceWindow) { dirtyEvents.receive() } ?: break
                }
            }
            timelineSignals.send(Unit)
        }
    }

    private fun computeTimelineBackoffMs(consecutiveFailures: Int): Long =
        computeTimelineFailureBackoffMs(consecutiveFailures)

    private suspend fun runSafeSync(
        label: String,
        block: suspend () -> Either<MiruError, LibrarySyncSummary>,
    ): Boolean {
        return try {
            block().fold(
                ifLeft = { error ->
                    if (isNotConfiguredError(error)) {
                        logger.debug("Library {} skipped: {}", label, error.message)
                    } else {
                        logger.warn("Library {} failed: {}", label, error.message)
                    }
                    false
                },
                ifRight = { summary ->
                    logger.debug(
                        "Library {} completed {} {}",
                        label,
                        kv("sections", summary.syncedSections),
                        kv("items", summary.totalItemsSynced),
                    )
                    true
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Unexpected error during library {}", label, e)
            false
        }
    }

    private suspend fun runSafeAccessSync(
        label: String,
        block: suspend () -> Either<MiruError, Int>,
    ) {
        try {
            block().fold(
                ifLeft = { error ->
                    if (isNotConfiguredError(error)) {
                        logger.debug("Library {} skipped: {}", label, error.message)
                    } else {
                        logger.warn("Library {} failed: {}", label, error.message)
                    }
                },
                ifRight = { count ->
                    logger.debug("Library {} completed {}", label, kv("users", count))
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Unexpected error during {}", label, e)
        }
    }

    private fun emitSyncCompleted(
        serverId: String,
        summary: LibrarySyncSummary,
    ) {
        webhookEmitter.emit(
            WebhookEvent.LibrarySyncCompleted(
                serverId = serverId,
                mode = summary.mode.name,
                syncedSections = summary.syncedSections,
                totalItemsSynced = summary.totalItemsSynced,
                snapshotsCreated = summary.snapshotsCreated,
                prunedItems = summary.prunedItems,
                timestampMs = summary.syncedAtMs,
            ),
        )
    }

    private fun emitSyncFailed(
        serverId: String,
        mode: LibrarySyncMode,
        syncedSections: Int,
        failedSections: Int,
        error: MiruError,
        timestampMs: Long,
    ) {
        if (error is MiruError.Conflict || isNotConfiguredError(error)) {
            return
        }
        webhookEmitter.emit(
            WebhookEvent.LibrarySyncFailed(
                serverId = serverId,
                mode = mode.name,
                syncedSections = syncedSections,
                failedSections = failedSections,
                reason = error.message,
                timestampMs = timestampMs,
            ),
        )
    }

    private fun isNotConfiguredError(error: MiruError): Boolean = isNotConfiguredSyncError(error)

    private fun emitLibraryItemAddedEvents(
        serverId: String,
        section: LibrarySectionInfo,
        newlyAdded: BoundedNewlyAddedAggregator,
        timestampMs: Long,
    ) {
        if (newlyAdded.omittedItemCount > 0) {
            logger.debug(
                "Capped newly-added webhook aggregation {} {} {}",
                kv("sectionKey", section.sectionKey),
                kv("maxGroups", newlyAdded.maxGroups),
                kv("omittedItems", newlyAdded.omittedItemCount),
            )
        }
        newlyAdded.buildEvents(serverId, section, timestampMs).forEach(webhookEmitter::emit)
    }

    private fun emptySyncSummary(mode: LibrarySyncMode): LibrarySyncSummary =
        emptyLibrarySyncSummary(mode = mode, syncedAtMs = clock())

    companion object {
        val DEFAULT_DEEP_SCAN_INTERVAL: Duration = 6.hours
        val DEFAULT_ACCESS_SYNC_INTERVAL: Duration = 15.minutes
        const val DEFAULT_PAGE_SIZE = 200
        const val DEFAULT_INCREMENTAL_MAX_PAGES = 2
        const val DEFAULT_SNAPSHOT_RETENTION_DAYS = 30
        val DEFAULT_COMPACTION_INTERVAL: Duration = 24.hours
        val DEFAULT_TIMELINE_DEBOUNCE_WINDOW: Duration = 10.seconds
        val DEFAULT_TIMELINE_MAX_WAIT: Duration = 60.seconds

        private const val TIMELINE_LOOKBACK_OVERLAP_MS = 5L * 60L * 1_000L
        private const val MILLIS_PER_DAY = 86_400_000L

        private const val SYNC_EVENT_BUFFER_CAPACITY = 16
    }
}
