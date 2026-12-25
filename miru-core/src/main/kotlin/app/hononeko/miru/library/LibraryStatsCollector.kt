package app.hononeko.miru.library

import app.hononeko.miru.adapter.DelegatingMediaServerAdapter
import app.hononeko.miru.adapter.LibraryCatalogCapability
import app.hononeko.miru.adapter.LibraryItemInfo
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.domain.logging.kv
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.port.withBackgroundWritePriority
import app.hononeko.miru.persistence.repository.LibraryAccessRepository
import app.hononeko.miru.persistence.repository.LibraryAnalyticsRepository
import app.hononeko.miru.persistence.repository.LibraryCatalogRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.service.LibrarySyncTrigger
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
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
    }

    private data class SectionCounts(
        val itemCount: Int,
        val childCount: Int,
        val leafCount: Int,
    )

    private data class DeepSectionOutcome(
        val itemsSynced: Int,
        val prunedItems: Int,
    )

    private data class IncrementalSectionOutcome(
        val itemsSynced: Int,
        val snapshotsCreated: Int,
    )

    private val logger = LoggerFactory.getLogger(LibraryStatsCollector::class.java)
    private val catalogSyncMutex = Mutex()
    private val accessSyncMutex = Mutex()
    private val lifecycleLock = Any()
    private val dirtyTracker = DirtySectionTracker(maxPendingSections = maxPendingDirtySections)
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
        if (!adapter.capabilities.supportsLibraries || adapter.libraryCatalog == null) {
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

    suspend fun syncFastCounts(
        sectionKeyFilter: String? = null,
        allowSkipDisabled: Boolean = false,
    ): Either<MiruError, LibrarySyncSummary> {
        var resolvedServerId: String? = null
        var shouldNotifySynced = false
        val outcome =
            catalogSyncMutex.withLock {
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
            catalogSyncMutex.withLock {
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
     * and runs a deep sync scoped to only those sections. Returns `null` when all cached items are already enriched.
     */
    suspend fun enrichMetadataIfNeeded(): Either<MiruError, LibrarySyncSummary?> {
        var resolvedServerId: String? = null
        var shouldNotifySynced = false
        val outcome: Either<MiruError, LibrarySyncSummary?> =
            catalogSyncMutex.withLock {
                if (!adapter.capabilities.supportsLibraries || adapter.libraryCatalog == null) {
                    return@withLock Either.Right(null)
                }
                withBackgroundWritePriority {
                    either {
                        val serverId = serverIdProvider().bind()
                        val pendingSections = libraryCatalogRepository.findSectionKeysNeedingMetadataEnrichment(serverId).bind()
                        if (pendingSections.isEmpty()) {
                            null
                        } else {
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

    suspend fun syncTimelineIncremental(sectionKeyFilter: String): Either<MiruError, LibrarySyncSummary> =
        catalogSyncMutex.withLock {
            withBackgroundWritePriority {
                syncTimelineIncrementalLocked(sectionKeyFilter)
            }
        }

    suspend fun compactOldSnapshots(): Either<MiruError, Int> =
        catalogSyncMutex.withLock {
            withBackgroundWritePriority {
                compactOldSnapshotsLocked()
            }
        }

    /**
     * Counts all sections. Items that were cached before Miru kept the show or artist they belong to are also scanned
     * again, which is the case once after an upgrade.
     */
    suspend fun syncInitial(): Either<MiruError, LibrarySyncSummary> {
        var resolvedServerId: String? = null
        var shouldNotifySynced = false
        val outcome: Either<MiruError, LibrarySyncSummary> =
            catalogSyncMutex.withLock {
                if (!adapter.capabilities.supportsLibraries || adapter.libraryCatalog == null) {
                    return@withLock Either.Right(emptySyncSummary(LibrarySyncMode.FAST))
                }
                withBackgroundWritePriority {
                    either {
                        val counted =
                            syncFastCountsLocked(
                                sectionKeyFilter = null,
                                onServerIdResolved = { resolvedServerId = it },
                                deferSuccessNotification = { shouldNotifySynced = true },
                            ).bind()
                        val serverId = serverIdProvider().bind()
                        resolvedServerId = serverId
                        val needsDeepBackfill =
                            libraryCatalogRepository.lacksGrandparentKeys(serverId).bind() ||
                                (
                                    !adapter.capabilities.supportsMediaChildren &&
                                        libraryCatalogRepository.lacksEpisodeIndices(serverId).bind()
                                )
                        if (needsDeepBackfill) {
                            syncDeepLocked(
                                sectionKeyFilter = null,
                                deferSuccessNotification = { shouldNotifySynced = true },
                            ).bind()
                        } else {
                            counted
                        }
                    }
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
            val nowMs = clock()
            val records =
                entries.mapNotNull { entry ->
                    val externalUserId = entry.externalUserId.trim()
                    if (externalUserId.isEmpty()) {
                        null
                    } else {
                        UserLibraryAccessRecord(
                            serverId = serverId,
                            externalUserId = externalUserId,
                            allLibraries = entry.allLibraries,
                            sectionKeys = if (entry.allLibraries) emptySet() else entry.sectionKeys,
                            updatedAtMs = nowMs,
                        )
                    }
                }
            libraryAccessRepository.replaceUserLibraryAccess(serverId, records).bind()
            onLibrarySynced?.invoke()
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
                val nowMs = clock()
                val records =
                    entries.mapNotNull { entry ->
                        val externalUserId = entry.externalUserId.trim()
                        if (externalUserId.isEmpty()) {
                            null
                        } else {
                            UserLibraryAccessRecord(
                                serverId = serverId,
                                externalUserId = externalUserId,
                                allLibraries = entry.allLibraries,
                                sectionKeys = if (entry.allLibraries) emptySet() else entry.sectionKeys,
                                updatedAtMs = nowMs,
                            )
                        }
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
        deferSuccessNotification: (() -> Unit)? = null,
    ): Either<MiruError, LibrarySyncSummary> =
        either {
            val catalog = adapter.libraryCatalog
            if (!adapter.capabilities.supportsLibraries || catalog == null) {
                return@either emptySyncSummary(LibrarySyncMode.FAST)
            }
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
                        syncedSections += 1
                    },
                )
            }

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
            val catalog = adapter.libraryCatalog
            if (!adapter.capabilities.supportsLibraries || catalog == null) {
                return@either emptySyncSummary(LibrarySyncMode.DEEP)
            }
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

    private suspend fun syncTimelineIncrementalLocked(sectionKeyFilter: String): Either<MiruError, LibrarySyncSummary> =
        either {
            val catalog = adapter.libraryCatalog
            if (!adapter.capabilities.supportsLibraries || catalog == null) {
                return@either emptySyncSummary(LibrarySyncMode.FAST)
            }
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
                    _syncEvents.tryEmit(summary)
                }
                emitSyncFailed(serverId, mode, syncedSections, failedSections, failure, nowMs)
                raise(failure)
            }

            onLibrarySynced?.invoke()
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
            val counts = fetchSectionCounts(catalog, section).bind()
            val leafItemType = leafLibraryItemType(section.type)
            val lookbackThresholdMs = (existingSection.lastSyncedAtMs ?: 0L) - TIMELINE_LOOKBACK_OVERLAP_MS
            val seenKeys = linkedSetOf<String>()
            val newlyAddedItems = mutableListOf<LibraryItemInfo>()
            var itemsSynced = 0

            var start = 0
            var pagesFetched = 0
            while (pagesFetched < incrementalMaxPages) {
                pagesFetched++
                val page =
                    catalog
                        .fetchRecentLibraryItems(
                            sectionKey = section.sectionKey,
                            start = start,
                            size = pageSize,
                            itemType = leafItemType,
                        ).bind()

                val items = page.items
                if (items.isEmpty()) break

                val itemTimestampMs = clock()
                val inheritedShowMetadata = loadInheritedShowMetadata(mediaGraphReadRepository, serverId, section.type, items)
                val uniquePageItems =
                    buildIncrementalPageItems(
                        serverId = serverId,
                        section = section,
                        items = items,
                        seenKeys = seenKeys,
                        inheritedShowMetadata = inheritedShowMetadata,
                        nowMs = itemTimestampMs,
                    )

                var allCachedAndOlderThanLookback = uniquePageItems.isNotEmpty()
                if (uniquePageItems.isNotEmpty()) {
                    val pageKeys = uniquePageItems.mapTo(linkedSetOf()) { it.first.ratingKey }
                    val existingKeys = libraryCatalogRepository.findExistingRatingKeys(serverId, section.sectionKey, pageKeys).bind()
                    for ((item, cacheRecord) in uniquePageItems) {
                        if (item.ratingKey !in existingKeys) {
                            newlyAddedItems += item
                            allCachedAndOlderThanLookback = false
                        } else if (cacheRecord.addedAtMs >= lookbackThresholdMs) {
                            allCachedAndOlderThanLookback = false
                        }
                    }
                    libraryCatalogRepository.upsertMediaItems(uniquePageItems.map { it.second }).map {}.bind()
                    itemsSynced += uniquePageItems.size
                    yield()
                }

                val nextStart = start + items.size
                if (nextStart >= page.totalSize || allCachedAndOlderThanLookback) break
                start = nextStart
            }

            val completedAtMs = clock()
            val (cachedSizeBytes, cachedDurationMs) =
                libraryAnalyticsRepository.summarizeCachedSectionMedia(serverId, section.sectionKey).bind()
            val hasItems = counts.leafCount > 0 || counts.itemCount > 0
            val totalSizeBytes =
                if (cachedSizeBytes == 0L && hasItems) existingSection.totalSizeBytes else cachedSizeBytes
            val totalDurationMs =
                if (cachedDurationMs == 0L && hasItems) existingSection.totalDurationMs else cachedDurationMs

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

            val snapshotChanged =
                counts.itemCount != latestSnapshot.itemCount ||
                    counts.childCount != latestSnapshot.childCount ||
                    counts.leafCount != latestSnapshot.leafCount ||
                    totalSizeBytes != latestSnapshot.totalSizeBytes
            val snapshotsCreated =
                if (snapshotChanged) {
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
                            aggregatesJson = latestSnapshot.aggregatesJson,
                        )
                    libraryCatalogRepository.insertSnapshot(snapshot).bind()
                    1
                } else {
                    0
                }

            emitLibraryItemAddedEvents(serverId, section, newlyAddedItems, completedAtMs)

            IncrementalSectionOutcome(
                itemsSynced = itemsSynced,
                snapshotsCreated = snapshotsCreated,
            )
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

    private suspend fun syncSectionDeep(
        catalog: LibraryCatalogCapability,
        serverId: String,
        section: LibrarySectionInfo,
    ): Either<MiruError, DeepSectionOutcome> =
        either {
            val counts = fetchSectionCounts(catalog, section).bind()
            val leafItemType = leafLibraryItemType(section.type)
            val showMetadataByKey =
                when (section.type) {
                    LibrarySectionType.SHOW ->
                        fetchSectionParentMetadata(catalog, section.sectionKey, LibraryItemType.SHOW, pageSize, logger)

                    LibrarySectionType.ARTIST ->
                        fetchSectionParentMetadata(catalog, section.sectionKey, LibraryItemType.ARTIST, pageSize, logger)

                    else -> emptyMap()
                }
            val trackNewlyAdded =
                libraryAnalyticsRepository
                    .findRecentlyAdded(serverId, section.sectionKey, limit = 1)
                    .getOrNull()
                    ?.isNotEmpty() == true
            val newlyAddedItems = mutableListOf<LibraryItemInfo>()

            val syncGenerationMs = nextSyncGenerationMs()
            val seenRatingKeys = CompactRatingKeySet(initialCapacity = maxOf(64, counts.leafCount.coerceAtMost(4_096)))
            val byResolution = linkedMapOf<String, Int>()
            val byVideoCodec = linkedMapOf<String, Int>()
            val byAudioCodec = linkedMapOf<String, Int>()
            var totalSizeBytes = 0L
            var totalDurationMs = 0L
            var itemsSynced = 0

            var start = 0
            while (true) {
                val page =
                    catalog
                        .fetchLibraryItems(
                            sectionKey = section.sectionKey,
                            start = start,
                            size = pageSize,
                            itemType = leafItemType,
                        ).bind()

                val items = page.items
                if (items.isEmpty()) break

                val pageSeenKeys = HashSet<String>(items.size)
                val uniqueRawItems = ArrayList<LibraryItemInfo>(items.size)
                for (item in items) {
                    if (item.ratingKey.isBlank() || !seenRatingKeys.add(item.ratingKey)) continue
                    pageSeenKeys.add(item.ratingKey)
                    uniqueRawItems += item
                }

                val existingPageKeys =
                    if (trackNewlyAdded && pageSeenKeys.isNotEmpty()) {
                        libraryCatalogRepository.findExistingRatingKeys(serverId, section.sectionKey, pageSeenKeys).getOrNull().orEmpty()
                    } else {
                        emptySet()
                    }

                val pageItems = ArrayList<MediaItemCacheRecord>(uniqueRawItems.size)
                for (item in uniqueRawItems) {
                    if (trackNewlyAdded && item.ratingKey !in existingPageKeys) {
                        newlyAddedItems += item
                    }
                    totalSizeBytes += (item.fileSizeBytes ?: 0L).coerceAtLeast(0L)
                    totalDurationMs += (item.durationMs ?: 0L).coerceAtLeast(0L)
                    accumulateHistograms(
                        sectionType = section.type,
                        item = item,
                        byResolution = byResolution,
                        byVideoCodec = byVideoCodec,
                        byAudioCodec = byAudioCodec,
                    )
                    val enrichedItem =
                        if (showMetadataByKey.isNotEmpty()) {
                            val gpKey = item.grandparentRatingKey?.trim()?.takeIf { it.isNotEmpty() }
                            item.mergeShowMetadata(gpKey?.let { showMetadataByKey[it] })
                        } else {
                            item
                        }
                    pageItems +=
                        enrichedItem.toCacheRecord(
                            serverId = serverId,
                            sectionKey = section.sectionKey,
                            nowMs = syncGenerationMs,
                            markMetadataSynced = true,
                        )
                }

                if (pageItems.isNotEmpty()) {
                    libraryCatalogRepository.upsertMediaItems(pageItems).map {}.bind()
                    itemsSynced += pageItems.size
                    yield()
                }

                val nextStart = start + items.size
                if (nextStart >= page.totalSize) break
                start = nextStart
            }

            val completedAtMs = clock()
            val pruned =
                libraryCatalogRepository
                    .deleteItemsUpdatedBefore(
                        serverId = serverId,
                        sectionKey = section.sectionKey,
                        updatedBeforeMs = syncGenerationMs,
                    ).bind()

            persistDeepSectionResult(
                serverId = serverId,
                section = section,
                counts = counts,
                totalSizeBytes = totalSizeBytes,
                totalDurationMs = totalDurationMs,
                completedAtMs = completedAtMs,
                aggregates =
                    LibraryAggregates(
                        byResolution = byResolution.toMap(),
                        byVideoCodec = byVideoCodec.toMap(),
                        byAudioCodec = byAudioCodec.toMap(),
                    ),
            ).bind()

            emitLibraryItemAddedEvents(serverId, section, newlyAddedItems, completedAtMs)

            DeepSectionOutcome(
                itemsSynced = itemsSynced,
                prunedItems = pruned,
            )
        }

    private suspend fun persistDeepSectionResult(
        serverId: String,
        section: LibrarySectionInfo,
        counts: SectionCounts,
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
        either {
            val normalizedFilter = sectionKeyFilter?.trim()?.takeIf { it.isNotEmpty() }
            val excludedKeys = excludedSectionsProvider(serverId)
            if (normalizedFilter != null && normalizedFilter in excludedKeys) {
                raise(MiruError.Conflict("Library section '$normalizedFilter' is excluded from syncing"))
            }
            val allSections = catalog.fetchLibrarySections().bind()
            val nonExcluded =
                if (excludedKeys.isEmpty()) {
                    allSections
                } else {
                    allSections.filterNot { it.sectionKey in excludedKeys }
                }
            when {
                normalizedFilter != null -> {
                    val matched = nonExcluded.filter { it.sectionKey == normalizedFilter }
                    ensure(matched.isNotEmpty()) {
                        MiruError.NotFound(resource = "Library section", id = normalizedFilter)
                    }
                    val enabled = matched.filter { featurePolicy.isLibrarySectionEnabled(it.type) }
                    if (enabled.isEmpty()) {
                        if (allowSkipDisabledSectionFilter) {
                            return@either emptyList()
                        }
                        raise(
                            MiruError.Conflict(
                                "Music is disabled (ENABLE_MUSIC=false); library section '$normalizedFilter' cannot be synced",
                            ),
                        )
                    }
                    enabled
                }
                sectionKeysFilter != null ->
                    nonExcluded.filter { it.sectionKey in sectionKeysFilter && featurePolicy.isLibrarySectionEnabled(it.type) }
                else -> nonExcluded.filter { featurePolicy.isLibrarySectionEnabled(it.type) }
            }
        }

    private suspend fun fetchSectionCounts(
        catalog: LibraryCatalogCapability,
        section: LibrarySectionInfo,
    ): Either<MiruError, SectionCounts> =
        either {
            when (section.type) {
                LibrarySectionType.MOVIE,
                LibrarySectionType.PHOTO,
                LibrarySectionType.OTHER,
                -> {
                    val count = catalog.fetchLibraryCount(section.sectionKey).bind()
                    SectionCounts(itemCount = count, childCount = 0, leafCount = count)
                }

                LibrarySectionType.SHOW -> {
                    val shows = catalog.fetchLibraryCount(section.sectionKey, itemType = LibraryItemType.SHOW).bind()
                    val seasons = catalog.fetchLibraryCount(section.sectionKey, itemType = LibraryItemType.SEASON).bind()
                    val episodes = catalog.fetchLibraryCount(section.sectionKey, itemType = LibraryItemType.EPISODE).bind()
                    SectionCounts(itemCount = shows, childCount = seasons, leafCount = episodes)
                }

                LibrarySectionType.ARTIST -> {
                    val artists = catalog.fetchLibraryCount(section.sectionKey, itemType = LibraryItemType.ARTIST).bind()
                    val albums = catalog.fetchLibraryCount(section.sectionKey, itemType = LibraryItemType.ALBUM).bind()
                    val tracks = catalog.fetchLibraryCount(section.sectionKey, itemType = LibraryItemType.TRACK).bind()
                    SectionCounts(itemCount = artists, childCount = albums, leafCount = tracks)
                }
            }
        }

    private suspend fun run() {
        supervisorScope {
            val dirtyEvents = Channel<Unit>(Channel.CONFLATED)
            val timelineSignals = Channel<Unit>(Channel.CONFLATED)
            val deepScanSignals = Channel<Unit>(Channel.CONFLATED)

            launch(CoroutineName("library-timeline-events")) {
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
                    // Runs independently of catalogSyncMutex so user-library access sync never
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
                                    if (!runSafeSync("timeline fast count sync") { syncFastCounts(sectionKeyFilter = null) }) {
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

    private fun computeTimelineBackoffMs(consecutiveFailures: Int): Long {
        val shift = minOf((consecutiveFailures - 1).coerceAtLeast(0), MAX_TIMELINE_BACKOFF_SHIFT)
        return minOf(MAX_TIMELINE_FAILURE_BACKOFF_MS, BASE_TIMELINE_FAILURE_BACKOFF_MS shl shift)
    }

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

    private fun isNotConfiguredError(error: MiruError): Boolean =
        error is MiruError.UpstreamUnavailable && error.reason == UpstreamFailureReason.NOT_CONFIGURED

    private fun emitLibraryItemAddedEvents(
        serverId: String,
        section: LibrarySectionInfo,
        newlyAdded: List<LibraryItemInfo>,
        timestampMs: Long,
    ) {
        if (newlyAdded.isEmpty()) return
        val grouped =
            newlyAdded.groupBy { item ->
                val groupName = item.grandparentTitle?.trim()?.takeIf { it.isNotEmpty() } ?: item.ratingKey
                item.mediaType to groupName
            }
        for ((_, items) in grouped) {
            val first = items.first()
            val distinctParents = items.mapNotNull { it.parentTitle?.trim()?.takeIf(String::isNotEmpty) }.distinct()
            val uniformParent = distinctParents.singleOrNull()
            val itemTitles = items.map { it.title }.filter { it.isNotBlank() }.take(MAX_ADDED_ITEM_TITLES)
            webhookEmitter.emit(
                WebhookEvent.LibraryItemAdded(
                    serverId = serverId,
                    sectionKey = section.sectionKey,
                    sectionTitle = section.title,
                    mediaType = first.mediaType.name.lowercase(),
                    ratingKey = first.ratingKey,
                    title = first.title,
                    grandparentTitle = first.grandparentTitle,
                    parentTitle = uniformParent,
                    year = first.year,
                    videoResolution = first.videoResolution,
                    addedCount = items.size,
                    itemTitles = itemTitles.ifEmpty { listOf(first.title) },
                    timestampMs = timestampMs,
                ),
            )
        }
    }

    private fun emptySyncSummary(mode: LibrarySyncMode): LibrarySyncSummary =
        LibrarySyncSummary(
            mode = mode,
            syncedSections = 0,
            failedSections = 0,
            totalItemsSynced = 0,
            snapshotsCreated = 0,
            prunedItems = 0,
            syncedAtMs = clock(),
        )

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
        private const val MAX_ADDED_ITEM_TITLES = 25

        private const val SYNC_EVENT_BUFFER_CAPACITY = 16
        private const val BASE_TIMELINE_FAILURE_BACKOFF_MS = 30_000L
        private const val MAX_TIMELINE_FAILURE_BACKOFF_MS = 300_000L
        private const val MAX_TIMELINE_BACKOFF_SHIFT = 4
    }
}
