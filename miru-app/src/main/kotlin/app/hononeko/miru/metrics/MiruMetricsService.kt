package app.hononeko.miru.metrics

import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.adapter.runtime.ServerWebsocketReconnectEvent
import app.hononeko.miru.adapter.runtime.ServerWebsocketStateEvent
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.analytics.cache.StatsCacheEvictionReason
import app.hononeko.miru.analytics.cache.StatsCacheInvalidationScope
import app.hononeko.miru.artwork.ArtworkCacheLookupResult
import app.hononeko.miru.artwork.ArtworkCacheTier
import app.hononeko.miru.artwork.ArtworkCacheTierStats
import app.hononeko.miru.backup.BackupMetricsListener
import app.hononeko.miru.backup.BackupTrigger
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.MetricsScraper
import app.hononeko.miru.library.LibrarySyncSummary
import app.hononeko.miru.persistence.CoreWriteOperation
import app.hononeko.miru.persistence.DatabaseTelemetryListener
import app.hononeko.miru.persistence.WritePriority
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.domain.EffectiveStreamDecision
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.domain.classifyStreamDecision
import app.hononeko.miru.session.ReconcileTrigger
import app.hononeko.miru.session.SessionEvent
import arrow.core.Either
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MultiGauge
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.Timer
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory

/**
 * Exposes bounded-cardinality Prometheus telemetry for Miru sessions, libraries, playback completions,
 * and media server real-time WebSocket health using Micrometer's [PrometheusMeterRegistry].
 */
@Suppress("LongParameterList", "TooManyFunctions")
class MiruMetricsService(
    private val registry: PrometheusMeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT),
    private val sessionEvents: Flow<SessionEvent> = emptyFlow(),
    private val activeSessionsProvider: suspend () -> List<ActiveSessionRecord> = { emptyList() },
    private val librarySectionsProvider: suspend () -> Either<MiruError, List<LibrarySectionRecord>> = { Either.Right(emptyList()) },
    private val librarySyncEvents: Flow<LibrarySyncSummary> = emptyFlow(),
    private val websocketConnected: StateFlow<Boolean> = MutableStateFlow(false),
    private val websocketReconnected: Flow<Unit> = emptyFlow(),
    private val serverNameByIdProvider: suspend (String) -> String? = { null },
    private val activeWebsocketServerLabelProvider: suspend () -> String? = { null },
    private val allServerNamesProvider: (suspend () -> Map<String, String>)? = null,
    private val websocketStateEvents: Flow<ServerWebsocketStateEvent>? = null,
    private val websocketReconnectEvents: Flow<ServerWebsocketReconnectEvent>? = null,
    private val currentWebsocketStatesProvider: (suspend () -> List<ServerWebsocketStateEvent>)? = null,
    private val artworkCacheStatsProvider: ((ArtworkCacheTier) -> ArtworkCacheTierStats)? = null,
    private val statsCacheBytesProvider: (() -> Long)? = null,
    private val statsCacheEntriesProvider: (() -> Int)? = null,
    private val scope: CoroutineScope? = null,
) : RealtimeLifecycle,
    MetricsScraper,
    AutoCloseable {
    private data class ActiveStreamSeriesKey(
        val server: String,
        val decision: String,
        val location: String,
        val mediaType: String,
        val hwTranscode: String,
    )

    private data class BandwidthSeriesKey(
        val server: String,
        val location: String,
    )

    private data class LibrarySeriesKey(
        val server: String,
        val library: String,
        val mediaType: String,
    )

    private data class LibraryTotals(
        val items: Long,
        val sizeBytes: Long,
    )

    private val logger = LoggerFactory.getLogger(MiruMetricsService::class.java)
    private val lifecycleLock = Any()
    private val gaugePublishLock = Any()
    private val stateMutex = Mutex()
    private val trackedSessions = linkedMapOf<ActiveSessionKey, ActiveSessionRecord>()
    private val serverNameCache = linkedMapOf<String, String>()
    private val trackedWebsocketStates = linkedMapOf<String, ServerWebsocketStateEvent>()
    private val statsCacheGaugesRegistered = AtomicBoolean(false)
    private val rollupDriftPending = AtomicInteger(0)
    private val backupLastSuccessTimestampSeconds = AtomicLong(0L)
    private val backupLastSizeBytes = AtomicLong(0L)
    private val backupStoredCount = AtomicInteger(0)
    private val backupStoredBytes = AtomicLong(0L)
    private val busyRetriesCounter: Counter =
        Counter
            .builder(METRIC_DB_BUSY_RETRIES_TOTAL)
            .description("Total SQLite busy/lock retry attempts on write transactions")
            .register(registry)
    private val backupPrunedCounter: Counter =
        Counter
            .builder(METRIC_BACKUP_PRUNED_TOTAL)
            .description("Total expired scheduled database backups deleted by retention pruning")
            .register(registry)
    private val backupS3PrunedCounter: Counter =
        Counter
            .builder(METRIC_BACKUP_S3_PRUNED_TOTAL)
            .description("Total expired scheduled database backups deleted from S3 by retention pruning")
            .register(registry)
    private var collectorJob: Job? = null
    private var lastWebsocketConnected: Boolean = websocketConnected.value
    private val useMultiServerWebsocket: Boolean =
        websocketStateEvents != null || currentWebsocketStatesProvider != null || websocketReconnectEvents != null

    private val activeStreamsGauge: MultiGauge =
        MultiGauge
            .builder(METRIC_ACTIVE_STREAMS)
            .description("Current number of active media playback streams")
            .register(registry)

    private val activeBandwidthGauge: MultiGauge =
        MultiGauge
            .builder(METRIC_ACTIVE_BANDWIDTH_KBPS)
            .description("Current aggregate bandwidth of active streams in kbps")
            .register(registry)

    private val libraryItemsGauge: MultiGauge =
        MultiGauge
            .builder(METRIC_LIBRARY_ITEMS)
            .description("Total items tracked in each media library section")
            .register(registry)

    private val librarySizeBytesGauge: MultiGauge =
        MultiGauge
            .builder(METRIC_LIBRARY_SIZE_BYTES)
            .description("Total storage size in bytes for each media library section")
            .register(registry)

    private val websocketConnectedGauge: MultiGauge =
        MultiGauge
            .builder(METRIC_WEBSOCKET_CONNECTED)
            .description("Media server real-time WebSocket connection status (1=connected, 0=disconnected)")
            .register(registry)

    init {
        artworkCacheStatsProvider?.let { provider ->
            ArtworkCacheTier.entries.forEach { tier ->
                Gauge
                    .builder(METRIC_ARTWORK_CACHE_BYTES) { provider(tier).bytes.toDouble() }
                    .description("Current stored size in bytes for each artwork cache tier")
                    .tag(TAG_TIER, tier.label)
                    .register(registry)
                Gauge
                    .builder(METRIC_ARTWORK_CACHE_ENTRIES) { provider(tier).entries.toDouble() }
                    .description("Current stored entry count for each artwork cache tier")
                    .tag(TAG_TIER, tier.label)
                    .register(registry)
            }
        }
        Gauge
            .builder(METRIC_ROLLUP_DRIFT_PENDING) { rollupDriftPending.get().toDouble() }
            .description("Whether playback stats rollup reconciliation drift is pending (1=pending, 0=in sync)")
            .register(registry)
        Gauge
            .builder(METRIC_BACKUP_LAST_SUCCESS_TIMESTAMP_SECONDS) { backupLastSuccessTimestampSeconds.get().toDouble() }
            .description("Unix epoch timestamp in seconds of the most recent successful database backup")
            .register(registry)
        Gauge
            .builder(METRIC_BACKUP_LAST_SIZE_BYTES) { backupLastSizeBytes.get().toDouble() }
            .description("Compressed size in bytes of the most recent successful database backup")
            .register(registry)
        Gauge
            .builder(METRIC_BACKUP_STORED_COUNT) { backupStoredCount.get().toDouble() }
            .description("Number of database backup archives currently stored on disk")
            .register(registry)
        Gauge
            .builder(METRIC_BACKUP_STORED_BYTES) { backupStoredBytes.get().toDouble() }
            .description("Total compressed size in bytes of database backups currently stored on disk")
            .register(registry)
        if (statsCacheBytesProvider != null && statsCacheEntriesProvider != null) {
            registerStatsCacheGauges(statsCacheBytesProvider, statsCacheEntriesProvider)
        }
    }

    /** Registers live stats cache bytes/entries gauges once (safe to call from runtime wiring). */
    fun registerStatsCacheGauges(
        bytesProvider: () -> Long,
        entriesProvider: () -> Int,
    ) {
        if (!statsCacheGaugesRegistered.compareAndSet(false, true)) return
        Gauge
            .builder(METRIC_STATS_CACHE_BYTES) { bytesProvider().toDouble() }
            .description("Current retained byte size of cached pre-serialized stats payloads")
            .register(registry)
        Gauge
            .builder(METRIC_STATS_CACHE_ENTRIES) { entriesProvider().toDouble() }
            .description("Current number of entries stored in StatsResultCache")
            .register(registry)
    }

    /** Returns a [DatabaseTelemetryListener] wired directly to this registry's core write & rollup metrics. */
    fun databaseTelemetryListener(): DatabaseTelemetryListener =
        object : DatabaseTelemetryListener {
            override fun onCoreWrite(
                operation: CoreWriteOperation,
                durationNanos: Long,
            ) {
                recordCoreWriteDuration(operation.label, durationNanos)
            }

            override fun onWriteWait(
                priority: WritePriority,
                durationNanos: Long,
            ) {
                recordDbWriteWaitDuration(priority.name.lowercase(), durationNanos)
            }

            override fun onBusyRetry() {
                recordDbBusyRetry()
            }

            override fun onRollupMaintenance(
                durationNanos: Long,
                rebuilt: Boolean,
            ) {
                recordRollupMaintenanceDuration(durationNanos, rebuilt)
            }

            override fun onRollupDriftState(pending: Boolean) {
                setRollupDriftPending(pending)
            }

            override fun onSessionReconcile(
                trigger: String,
                durationNanos: Long,
            ) {
                recordSessionReconcileDuration(trigger, durationNanos)
            }
        }

    /** Returns a [BackupMetricsListener] wired directly to this registry's backup metrics. */
    fun backupMetricsListener(): BackupMetricsListener =
        object : BackupMetricsListener {
            override fun onBackupCompleted(
                trigger: BackupTrigger,
                durationNanos: Long,
                compressedSizeBytes: Long,
                completedAtEpochSeconds: Long,
            ) {
                recordBackupRun(
                    trigger = trigger.wireValue,
                    success = true,
                    durationNanos = durationNanos,
                    compressedSizeBytes = compressedSizeBytes,
                    completedAtEpochSeconds = completedAtEpochSeconds,
                )
            }

            override fun onBackupFailed(
                trigger: BackupTrigger,
                durationNanos: Long,
            ) {
                recordBackupRun(
                    trigger = trigger.wireValue,
                    success = false,
                    durationNanos = durationNanos,
                )
            }

            override fun onStoredInventoryUpdated(
                storedCount: Int,
                storedBytes: Long,
            ) {
                updateBackupStoredInventory(storedCount = storedCount, storedBytes = storedBytes)
            }

            override fun onBackupsPruned(count: Int) {
                recordBackupsPruned(count)
            }

            override fun onS3UploadCompleted(
                trigger: BackupTrigger,
                durationNanos: Long,
            ) {
                recordBackupS3Upload(trigger = trigger.wireValue, success = true, durationNanos = durationNanos)
            }

            override fun onS3UploadFailed(
                trigger: BackupTrigger,
                durationNanos: Long,
            ) {
                recordBackupS3Upload(trigger = trigger.wireValue, success = false, durationNanos = durationNanos)
            }

            override fun onS3BackupsPruned(count: Int) {
                recordBackupS3Pruned(count)
            }
        }

    override fun scrape(): String = synchronized(gaugePublishLock) { registry.scrape() }

    override fun start() {
        val targetScope = scope ?: return
        synchronized(lifecycleLock) {
            if (collectorJob?.isActive == true) return
            collectorJob =
                targetScope.launch(CoroutineName("miru-metrics-collectors")) {
                    runCollectors()
                }
        }
    }

    override suspend fun stop() {
        val current = synchronized(lifecycleLock) { collectorJob.also { collectorJob = null } }
        current?.cancelAndJoin()
    }

    override fun close() {
        registry.close()
    }

    private suspend fun runCollectors() {
        coroutineScope {
            launch(CoroutineName("miru-metrics-sessions")) {
                val stream =
                    if (sessionEvents is SharedFlow<SessionEvent>) {
                        sessionEvents.onSubscription { safeRun("refreshActiveSessions") { refreshActiveSessions() } }
                    } else {
                        safeRun("refreshActiveSessions") { refreshActiveSessions() }
                        sessionEvents
                    }
                stream
                    .catch { e -> logger.warn("Metrics session event stream failed: {}", e.message) }
                    .collect { event ->
                        safeRun("handleSessionEvent") { handleSessionEvent(event) }
                    }
            }

            launch(CoroutineName("miru-metrics-libraries")) {
                val stream =
                    if (librarySyncEvents is SharedFlow<LibrarySyncSummary>) {
                        librarySyncEvents.onSubscription { safeRun("refreshLibraryStats") { refreshLibraryStats() } }
                    } else {
                        safeRun("refreshLibraryStats") { refreshLibraryStats() }
                        librarySyncEvents
                    }
                stream
                    .catch { e -> logger.warn("Metrics library sync stream failed: {}", e.message) }
                    .collect {
                        safeRun("refreshLibraryStats") { refreshLibraryStats() }
                    }
            }

            if (useMultiServerWebsocket) {
                launch(CoroutineName("miru-metrics-multi-ws-state")) {
                    val wsStream = websocketStateEvents
                    val stream =
                        if (wsStream is SharedFlow<ServerWebsocketStateEvent>) {
                            wsStream.onSubscription {
                                safeRun("refreshAllWebsocketStates") { refreshAllWebsocketStates() }
                            }
                        } else {
                            safeRun("refreshAllWebsocketStates") { refreshAllWebsocketStates() }
                            wsStream
                        }
                    stream
                        ?.catch { e -> logger.warn("Metrics multi-server websocket state stream failed: {}", e.message) }
                        ?.collect { event ->
                            safeRun("handleWebsocketStateEvent") { handleWebsocketStateEvent(event) }
                        }
                }
                launch(CoroutineName("miru-metrics-multi-ws-reconnects")) {
                    websocketReconnectEvents
                        ?.catch { e -> logger.warn("Metrics multi-server websocket reconnect stream failed: {}", e.message) }
                        ?.collect { event ->
                            safeRun("recordServerWebsocketReconnect") { recordServerWebsocketReconnect(event) }
                        }
                }
            } else {
                launch(CoroutineName("miru-metrics-ws-state")) {
                    websocketConnected.collect { connected ->
                        safeRun("refreshWebsocketState") { refreshWebsocketState(connected) }
                    }
                }

                launch(CoroutineName("miru-metrics-ws-reconnects")) {
                    websocketReconnected
                        .catch { e -> logger.warn("Metrics websocket reconnect stream failed: {}", e.message) }
                        .collect {
                            safeRun("recordWebsocketReconnect") { recordWebsocketReconnect() }
                        }
                }
            }
        }
    }

    private suspend fun safeRun(
        action: String,
        block: suspend () -> Unit,
    ) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Metrics action {} failed: {}", action, e.message)
        }
    }

    suspend fun refreshActiveSessions() {
        val sessions = activeSessionsProvider()
        stateMutex.withLock {
            refreshServerNameCacheLocked()
            trackedSessions.clear()
            for (session in sessions) {
                trackedSessions[session.key] = session
            }
            updateActiveSessionGaugesLocked()
            publishWebsocketGaugesLocked()
        }
    }

    suspend fun handleSessionEvent(event: SessionEvent) {
        stateMutex.withLock {
            refreshServerNameCacheLocked()
            when (event) {
                is SessionEvent.SessionStarted -> {
                    trackedSessions[event.key] = event.session
                    updateActiveSessionGaugesLocked()
                    publishWebsocketGaugesLocked()
                }

                is SessionEvent.SessionUpdated -> {
                    trackedSessions[event.key] = event.session
                    updateActiveSessionGaugesLocked()
                }

                is SessionEvent.SessionStopped -> {
                    trackedSessions.remove(event.key)
                    updateActiveSessionGaugesLocked()
                    val history = event.historyRecord
                    if (history != null && !event.mergedIntoHistory) {
                        val server = resolveServerLabelLocked(history.serverId)
                        val decision =
                            classifyStreamDecision(
                                streamDecision = history.streamTech.streamDecision,
                                videoDecision = history.streamTech.videoDecision,
                                audioDecision = history.streamTech.audioDecision,
                                hwTranscode = history.streamTech.hwTranscode,
                                mediaType = history.media.mediaType,
                            ).metricDecision
                        val mediaType = normalizeMediaType(history.media.mediaType)
                        Counter
                            .builder(METRIC_PLAYS_COMPLETED_TOTAL)
                            .description("Total completed playback sessions persisted to history")
                            .tags(
                                TAG_SERVER,
                                server,
                                TAG_DECISION,
                                decision,
                                TAG_MEDIA_TYPE,
                                mediaType,
                            ).register(registry)
                            .increment()
                    }
                }
            }
        }
    }

    suspend fun refreshLibraryStats() {
        val sections =
            librarySectionsProvider().fold(
                ifLeft = { error ->
                    logger.warn("Failed refreshing library metrics: {}", error.message)
                    return
                },
                ifRight = { it },
            )
        stateMutex.withLock {
            serverNameCache.clear()
            refreshServerNameCacheLocked()
            updateLibraryGaugesLocked(sections)
            publishWebsocketGaugesLocked()
        }
    }

    suspend fun refreshWebsocketState(connected: Boolean) {
        stateMutex.withLock {
            lastWebsocketConnected = connected
            publishWebsocketGaugesLocked()
        }
    }

    suspend fun refreshAllWebsocketStates() {
        val snapshot = currentWebsocketStatesProvider?.invoke().orEmpty()
        stateMutex.withLock {
            refreshServerNameCacheLocked()
            trackedWebsocketStates.clear()
            for (entry in snapshot) {
                if (!entry.removed) {
                    trackedWebsocketStates[entry.runtimeKey] = entry
                }
            }
            publishMultiServerWebsocketGaugeLocked()
        }
    }

    suspend fun handleWebsocketStateEvent(event: ServerWebsocketStateEvent) {
        stateMutex.withLock {
            if (event.removed) {
                trackedWebsocketStates.remove(event.runtimeKey)
            } else {
                trackedWebsocketStates[event.runtimeKey] = event
            }
            refreshServerNameCacheLocked()
            publishMultiServerWebsocketGaugeLocked()
        }
    }

    suspend fun recordServerWebsocketReconnect(event: ServerWebsocketReconnectEvent) {
        stateMutex.withLock {
            refreshServerNameCacheLocked()
            val server = resolveWebsocketEventLabelLocked(event.serverId, event.serverName, event.runtimeKey)
            Counter
                .builder(METRIC_WEBSOCKET_RECONNECTS_TOTAL)
                .description("Total media server real-time WebSocket reconnections")
                .tag(TAG_SERVER, server)
                .register(registry)
                .increment()
        }
    }

    suspend fun onServerDisconnected(serverId: String? = null) {
        if (useMultiServerWebsocket) {
            stateMutex.withLock {
                if (!serverId.isNullOrBlank()) {
                    val trimmed = serverId.trim()
                    trackedWebsocketStates.entries.removeAll { (key, state) ->
                        key == trimmed || state.serverId == trimmed
                    }
                }
            }
            refreshAllWebsocketStates()
        } else {
            refreshWebsocketState(websocketConnected.value)
        }
        refreshActiveSessions()
    }

    suspend fun onServerRemoved(serverId: String) {
        val trimmed = serverId.trim()
        stateMutex.withLock {
            serverNameCache.remove(trimmed)
            trackedWebsocketStates.entries.removeAll { (key, state) ->
                key == trimmed || state.serverId == trimmed
            }
        }
        if (useMultiServerWebsocket) {
            refreshAllWebsocketStates()
        }
        refreshActiveSessions()
        refreshLibraryStats()
    }

    suspend fun recordWebsocketReconnect() {
        stateMutex.withLock {
            val server = resolveActiveWebsocketServerLabelLocked()
            Counter
                .builder(METRIC_WEBSOCKET_RECONNECTS_TOTAL)
                .description("Total media server real-time WebSocket reconnections")
                .tag(TAG_SERVER, server)
                .register(registry)
                .increment()
        }
    }

    /** Counts a stats cache lookup for [endpoint], one of a fixed set of stats endpoints. */
    fun recordStatsCacheLookup(
        endpoint: String,
        hit: Boolean,
    ) {
        val builder =
            if (hit) {
                Counter
                    .builder(METRIC_STATS_CACHE_HITS_TOTAL)
                    .description("Stats requests served without scanning playback history, including ones that joined a running scan")
            } else {
                Counter
                    .builder(METRIC_STATS_CACHE_MISSES_TOTAL)
                    .description("Stats requests that scanned playback history because no cached result was available")
            }
        builder.tag(TAG_ENDPOINT, normalizeStatsEndpoint(endpoint)).register(registry).increment()
    }

    /** Counts a stale-while-revalidate (SWR) hit for a coarse stats [endpoint]. */
    fun recordStatsCacheStaleHit(endpoint: String) {
        Counter
            .builder(METRIC_STATS_CACHE_STALE_HITS_TOTAL)
            .description("Coarse stats requests served stale within SWR grace while triggering background refresh")
            .tag(TAG_ENDPOINT, normalizeStatsEndpoint(endpoint))
            .register(registry)
            .increment()
    }

    /** Counts a stats cache eviction by bounded [reason] (`capacity`, `expired`). */
    fun recordStatsCacheEviction(reason: StatsCacheEvictionReason) {
        Counter
            .builder(METRIC_STATS_CACHE_EVICTIONS_TOTAL)
            .description("Total StatsResultCache evictions by reason (capacity, expired)")
            .tag(TAG_REASON, reason.label)
            .register(registry)
            .increment()
    }

    /** Counts a stats cache invalidation by bounded [scope] (`all`, `playback`, `library`, `user`). */
    fun recordStatsCacheInvalidation(scope: StatsCacheInvalidationScope) {
        Counter
            .builder(METRIC_STATS_CACHE_INVALIDATIONS_TOTAL)
            .description("Total StatsResultCache invalidations by scope (all, playback, library, user)")
            .tag(TAG_SCOPE, scope.label)
            .register(registry)
            .increment()
    }

    @Suppress("SpreadOperator")
    private fun latencyTimerBuilder(
        name: String,
        description: String,
    ): Timer.Builder =
        Timer
            .builder(name)
            .description(description)
            .serviceLevelObjectives(*LATENCY_SLOS)

    /** Records core database write duration for a strictly bounded [operation] label. */
    fun recordCoreWriteDuration(
        operation: String,
        durationNanos: Long,
    ) {
        if (durationNanos < 0L) return
        latencyTimerBuilder(
            METRIC_CORE_WRITE_DURATION_SECONDS,
            "Core database write transaction duration in seconds by bounded operation",
        ).tag(TAG_OPERATION, normalizeCoreWriteOperation(operation))
            .register(registry)
            .record(durationNanos, TimeUnit.NANOSECONDS)
    }

    /** Records SQLite writer gate / lock wait duration in seconds by bounded [priority] (`high`, `background`). */
    fun recordDbWriteWaitDuration(
        priority: String,
        durationNanos: Long,
    ) {
        if (durationNanos < 0L) return
        latencyTimerBuilder(
            METRIC_DB_WRITE_WAIT_DURATION_SECONDS,
            "Time spent waiting to acquire the database write gate in seconds",
        ).tag(TAG_PRIORITY, normalizeWritePriority(priority))
            .register(registry)
            .record(durationNanos, TimeUnit.NANOSECONDS)
    }

    /** Increments the SQLite busy/lock retry counter. */
    fun recordDbBusyRetry() {
        busyRetriesCounter.increment()
    }

    /** Records per-server session reconciliation cycle duration by bounded [trigger] label. */
    fun recordSessionReconcileDuration(
        trigger: String,
        durationNanos: Long,
    ) {
        if (durationNanos < 0L) return
        latencyTimerBuilder(
            METRIC_SESSION_RECONCILE_DURATION_SECONDS,
            "Active session reconciliation cycle duration in seconds by trigger",
        ).tag(TAG_TRIGGER, normalizeReconcileTrigger(trigger))
            .register(registry)
            .record(durationNanos, TimeUnit.NANOSECONDS)
    }

    /** Records analytics read query duration by strictly bounded [endpoint] and [range] labels. */
    fun recordAnalyticsQueryDuration(
        endpoint: String,
        range: String?,
        durationNanos: Long,
    ) {
        if (durationNanos < 0L) return
        val normalizedEndpoint = AnalyticsQueryTelemetry.normalizeEndpoint(endpoint)
        val normalizedRange = AnalyticsQueryTelemetry.normalizeRange(normalizedEndpoint, range)
        latencyTimerBuilder(
            METRIC_ANALYTICS_QUERY_DURATION_SECONDS,
            "Analytics read query duration in seconds by endpoint and range",
        ).tags(TAG_ENDPOINT, normalizedEndpoint, TAG_RANGE, normalizedRange)
            .register(registry)
            .record(durationNanos, TimeUnit.NANOSECONDS)
    }

    /** Records a database backup run outcome and duration by bounded [trigger] (`manual`, `scheduled`). */
    fun recordBackupRun(
        trigger: String,
        success: Boolean,
        durationNanos: Long,
        compressedSizeBytes: Long? = null,
        completedAtEpochSeconds: Long? = null,
    ) {
        val normalizedTrigger = normalizeBackupTrigger(trigger)
        val status = if (success) BACKUP_STATUS_SUCCESS else BACKUP_STATUS_FAILURE
        Counter
            .builder(METRIC_BACKUPS_TOTAL)
            .description("Total database backup attempts by trigger and outcome status")
            .tags(TAG_TRIGGER, normalizedTrigger, TAG_STATUS, status)
            .register(registry)
            .increment()
        if (durationNanos >= 0L) {
            latencyTimerBuilder(
                METRIC_BACKUP_DURATION_SECONDS,
                "Database backup execution duration in seconds by trigger",
            ).tag(TAG_TRIGGER, normalizedTrigger)
                .register(registry)
                .record(durationNanos, TimeUnit.NANOSECONDS)
        }
        if (success) {
            compressedSizeBytes?.let { backupLastSizeBytes.set(it.coerceAtLeast(0L)) }
            completedAtEpochSeconds?.let { backupLastSuccessTimestampSeconds.set(it.coerceAtLeast(0L)) }
        }
    }

    /** Updates stored database backup count and total compressed byte footprint gauges. */
    fun updateBackupStoredInventory(
        storedCount: Int,
        storedBytes: Long,
    ) {
        backupStoredCount.set(storedCount.coerceAtLeast(0))
        backupStoredBytes.set(storedBytes.coerceAtLeast(0L))
    }

    /** Increments the pruned scheduled backups counter by [count]. */
    fun recordBackupsPruned(count: Int) {
        if (count > 0) {
            backupPrunedCounter.increment(count.toDouble())
        }
    }

    /** Records an S3 off-site backup upload outcome and duration by bounded [trigger] (`manual`, `scheduled`). */
    fun recordBackupS3Upload(
        trigger: String,
        success: Boolean,
        durationNanos: Long,
    ) {
        val normalizedTrigger = normalizeBackupTrigger(trigger)
        val status = if (success) BACKUP_STATUS_SUCCESS else BACKUP_STATUS_FAILURE
        Counter
            .builder(METRIC_BACKUP_S3_UPLOADS_TOTAL)
            .description("Total S3 off-site database backup upload attempts by trigger and outcome status")
            .tags(TAG_TRIGGER, normalizedTrigger, TAG_STATUS, status)
            .register(registry)
            .increment()
        if (durationNanos >= 0L) {
            latencyTimerBuilder(
                METRIC_BACKUP_S3_UPLOAD_DURATION_SECONDS,
                "S3 off-site database backup upload duration in seconds by trigger",
            ).tag(TAG_TRIGGER, normalizedTrigger)
                .register(registry)
                .record(durationNanos, TimeUnit.NANOSECONDS)
        }
    }

    /** Increments the pruned S3 scheduled backups counter by [count]. */
    fun recordBackupS3Pruned(count: Int) {
        if (count > 0) {
            backupS3PrunedCounter.increment(count.toDouble())
        }
    }

    /** Updates the rollup drift pending gauge (`true` -> 1, `false` -> 0). */
    fun setRollupDriftPending(pending: Boolean) {
        rollupDriftPending.set(if (pending) 1 else 0)
    }

    /** Records playback stats rollup maintenance duration by whether a rebuild occurred. */
    fun recordRollupMaintenanceDuration(
        durationNanos: Long,
        rebuilt: Boolean,
    ) {
        if (durationNanos < 0L) return
        latencyTimerBuilder(
            METRIC_ROLLUP_MAINTENANCE_DURATION_SECONDS,
            "Duration of playback stats rollup reconciliation/maintenance runs in seconds",
        ).tag(TAG_REBUILT, rebuilt.toString())
            .register(registry)
            .record(durationNanos, TimeUnit.NANOSECONDS)
    }

    /** Counts an artwork cache lookup outcome for a fixed cache [tier] and [result]. */
    fun recordArtworkCacheLookup(
        tier: ArtworkCacheTier,
        result: ArtworkCacheLookupResult,
    ) {
        Counter
            .builder(METRIC_ARTWORK_CACHE_REQUESTS_TOTAL)
            .description("Artwork cache lookups by tier and outcome (hit, miss, negative_hit, error)")
            .tags(TAG_TIER, tier.label, TAG_RESULT, result.label)
            .register(registry)
            .increment()
    }

    private suspend fun updateActiveSessionGaugesLocked() {
        if (trackedSessions.isEmpty()) {
            synchronized(gaugePublishLock) {
                activeStreamsGauge.register(emptyList(), true)
                activeBandwidthGauge.register(emptyList(), true)
            }
            return
        }

        val streamCounts = linkedMapOf<ActiveStreamSeriesKey, Int>()
        val bandwidthSums = linkedMapOf<BandwidthSeriesKey, Long>()

        for (session in trackedSessions.values) {
            val server = resolveServerLabelLocked(session.serverId)
            val effective =
                classifyStreamDecision(
                    streamDecision = session.streamTech.streamDecision,
                    videoDecision = session.streamTech.videoDecision,
                    audioDecision = session.streamTech.audioDecision,
                    hwTranscode = session.streamTech.hwTranscode,
                    mediaType = session.media.mediaType,
                )
            val decision = effective.metricDecision
            val location = normalizeLocation(session.player.location)
            val mediaType = normalizeMediaType(session.media.mediaType)
            val hwTranscode = (effective == EffectiveStreamDecision.HW_TRANSCODE).toString()

            val streamKey =
                ActiveStreamSeriesKey(
                    server = server,
                    decision = decision,
                    location = location,
                    mediaType = mediaType,
                    hwTranscode = hwTranscode,
                )
            streamCounts[streamKey] = (streamCounts[streamKey] ?: 0) + 1

            val bwKey = BandwidthSeriesKey(server = server, location = location)
            val kbps = (session.streamTech.bandwidthKbps ?: 0).coerceAtLeast(0).toLong()
            bandwidthSums[bwKey] = (bandwidthSums[bwKey] ?: 0L) + kbps
        }

        val streamRows =
            streamCounts.map { (key, count) ->
                MultiGauge.Row.of(
                    Tags.of(
                        TAG_SERVER,
                        key.server,
                        TAG_DECISION,
                        key.decision,
                        TAG_LOCATION,
                        key.location,
                        TAG_MEDIA_TYPE,
                        key.mediaType,
                        TAG_HW_TRANSCODE,
                        key.hwTranscode,
                    ),
                    count,
                )
            }
        val bandwidthRows =
            bandwidthSums.map { (key, totalKbps) ->
                MultiGauge.Row.of(
                    Tags.of(
                        TAG_SERVER,
                        key.server,
                        TAG_LOCATION,
                        key.location,
                    ),
                    totalKbps,
                )
            }

        synchronized(gaugePublishLock) {
            activeStreamsGauge.register(streamRows, true)
            activeBandwidthGauge.register(bandwidthRows, true)
        }
    }

    private suspend fun updateLibraryGaugesLocked(sections: List<LibrarySectionRecord>) {
        if (sections.isEmpty()) {
            synchronized(gaugePublishLock) {
                libraryItemsGauge.register(emptyList(), true)
                librarySizeBytesGauge.register(emptyList(), true)
            }
            return
        }

        val aggregated = linkedMapOf<LibrarySeriesKey, LibraryTotals>()
        for (section in sections) {
            val server = resolveServerLabelLocked(section.serverId)
            val library = normalizeLibraryLabel(section.title, section.sectionKey)
            val mediaType = normalizeSectionType(section.sectionType)
            val key = LibrarySeriesKey(server = server, library = library, mediaType = mediaType)
            val previous = aggregated[key]
            val items = section.itemCount.coerceAtLeast(0).toLong()
            val sizeBytes = section.totalSizeBytes.coerceAtLeast(0L)
            aggregated[key] =
                LibraryTotals(
                    items = (previous?.items ?: 0L) + items,
                    sizeBytes = (previous?.sizeBytes ?: 0L) + sizeBytes,
                )
        }

        val itemRows =
            aggregated.map { (key, totals) ->
                MultiGauge.Row.of(
                    Tags.of(
                        TAG_SERVER,
                        key.server,
                        TAG_LIBRARY,
                        key.library,
                        TAG_MEDIA_TYPE,
                        key.mediaType,
                    ),
                    totals.items,
                )
            }
        val sizeRows =
            aggregated.map { (key, totals) ->
                MultiGauge.Row.of(
                    Tags.of(
                        TAG_SERVER,
                        key.server,
                        TAG_LIBRARY,
                        key.library,
                        TAG_MEDIA_TYPE,
                        key.mediaType,
                    ),
                    totals.sizeBytes,
                )
            }

        synchronized(gaugePublishLock) {
            libraryItemsGauge.register(itemRows, true)
            librarySizeBytesGauge.register(sizeRows, true)
        }
    }

    private suspend fun publishWebsocketGaugesLocked() {
        if (useMultiServerWebsocket) {
            publishMultiServerWebsocketGaugeLocked()
        } else {
            updateWebsocketGaugeLocked(lastWebsocketConnected)
        }
    }

    private suspend fun publishMultiServerWebsocketGaugeLocked() {
        if (trackedWebsocketStates.isEmpty()) {
            synchronized(gaugePublishLock) {
                websocketConnectedGauge.register(emptyList(), true)
            }
            return
        }
        val states = trackedWebsocketStates.values.toList()
        val rawLabelsByKey = linkedMapOf<String, String>()
        val keyByRuntimeKey = linkedMapOf<String, String>()
        for (state in states) {
            val disambigKey =
                state.serverId?.trim()?.takeIf { it.isNotEmpty() }
                    ?: state.runtimeKey.removePrefix("env:").trim().ifEmpty { state.runtimeKey }
            val uniqueKey = if (disambigKey in rawLabelsByKey) state.runtimeKey else disambigKey
            keyByRuntimeKey[state.runtimeKey] = uniqueKey
            rawLabelsByKey[uniqueKey] = resolveWebsocketEventLabelLocked(state.serverId, state.serverName, state.runtimeKey)
        }
        val finalLabels = disambiguateServerLabels(rawLabelsByKey)
        val rows =
            states.map { state ->
                val uniqueKey = keyByRuntimeKey[state.runtimeKey] ?: state.runtimeKey
                val label = finalLabels[uniqueKey] ?: DEFAULT_SERVER_LABEL
                val value = if (state.connected) 1.0 else 0.0
                MultiGauge.Row.of(Tags.of(TAG_SERVER, label), value)
            }
        synchronized(gaugePublishLock) {
            websocketConnectedGauge.register(rows, true)
        }
    }

    private suspend fun resolveWebsocketEventLabelLocked(
        serverId: String?,
        serverName: String?,
        runtimeKey: String,
    ): String {
        val trimmedId = serverId?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmedId != null) {
            return resolveServerLabelLocked(trimmedId)
        }
        return serverName?.trim()?.takeIf { it.isNotEmpty() }
            ?: runtimeKey.trim().takeIf { it.isNotEmpty() }
            ?: DEFAULT_SERVER_LABEL
    }

    private suspend fun updateWebsocketGaugeLocked(connected: Boolean) {
        val server = resolveActiveWebsocketServerLabelLocked()
        val value = if (connected) 1.0 else 0.0
        synchronized(gaugePublishLock) {
            websocketConnectedGauge.register(
                listOf(MultiGauge.Row.of(Tags.of(TAG_SERVER, server), value)),
                true,
            )
        }
    }

    private suspend fun refreshServerNameCacheLocked() {
        val provider = allServerNamesProvider ?: return
        val disambiguated = disambiguateServerLabels(provider())
        serverNameCache.clear()
        serverNameCache.putAll(disambiguated)
    }

    private suspend fun resolveServerLabelLocked(serverId: String): String {
        val normalizedId = serverId.trim().ifEmpty { DEFAULT_SERVER_LABEL }
        serverNameCache[normalizedId]?.let { return it }
        if (allServerNamesProvider != null) {
            refreshServerNameCacheLocked()
            serverNameCache[normalizedId]?.let { return it }
        }
        val resolved =
            serverNameByIdProvider(normalizedId)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: return normalizedId
        serverNameCache[normalizedId] = resolved
        return resolved
    }

    private suspend fun resolveActiveWebsocketServerLabelLocked(): String =
        activeWebsocketServerLabelProvider()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: serverNameCache.values.firstOrNull()
            ?: DEFAULT_SERVER_LABEL

    companion object {
        const val METRIC_ACTIVE_STREAMS = "miru_active_streams"
        const val METRIC_ACTIVE_BANDWIDTH_KBPS = "miru_active_bandwidth_kbps"
        const val METRIC_LIBRARY_ITEMS = "miru_library_items"
        const val METRIC_LIBRARY_SIZE_BYTES = "miru_library_size_bytes"
        const val METRIC_PLAYS_COMPLETED_TOTAL = "miru_plays_completed_total"
        const val METRIC_WEBSOCKET_CONNECTED = "miru_websocket_connected"
        const val METRIC_WEBSOCKET_RECONNECTS_TOTAL = "miru_websocket_reconnects_total"
        const val METRIC_STATS_CACHE_HITS_TOTAL = "miru_stats_cache_hits_total"
        const val METRIC_STATS_CACHE_MISSES_TOTAL = "miru_stats_cache_misses_total"
        const val METRIC_STATS_CACHE_STALE_HITS_TOTAL = "miru_stats_cache_stale_hits_total"
        const val METRIC_STATS_CACHE_BYTES = "miru_stats_cache_bytes"
        const val METRIC_STATS_CACHE_ENTRIES = "miru_stats_cache_entries"
        const val METRIC_STATS_CACHE_EVICTIONS_TOTAL = "miru_stats_cache_evictions_total"
        const val METRIC_STATS_CACHE_INVALIDATIONS_TOTAL = "miru_stats_cache_invalidations_total"
        const val METRIC_CORE_WRITE_DURATION_SECONDS = "miru_core_write_duration_seconds"
        const val METRIC_DB_WRITE_WAIT_DURATION_SECONDS = "miru_db_write_wait_duration_seconds"
        const val METRIC_DB_BUSY_RETRIES_TOTAL = "miru_db_busy_retries_total"
        const val METRIC_SESSION_RECONCILE_DURATION_SECONDS = "miru_session_reconcile_duration_seconds"
        const val METRIC_ANALYTICS_QUERY_DURATION_SECONDS = "miru_analytics_query_duration_seconds"
        const val METRIC_ROLLUP_DRIFT_PENDING = "miru_rollup_drift_pending"
        const val METRIC_ROLLUP_MAINTENANCE_DURATION_SECONDS = "miru_rollup_maintenance_duration_seconds"
        const val METRIC_ARTWORK_CACHE_REQUESTS_TOTAL = "miru_artwork_cache_requests_total"
        const val METRIC_ARTWORK_CACHE_BYTES = "miru_artwork_cache_bytes"
        const val METRIC_ARTWORK_CACHE_ENTRIES = "miru_artwork_cache_entries"
        const val METRIC_BACKUPS_TOTAL = "miru_backups_total"
        const val METRIC_BACKUP_DURATION_SECONDS = "miru_backup_duration_seconds"
        const val METRIC_BACKUP_LAST_SUCCESS_TIMESTAMP_SECONDS = "miru_backup_last_success_timestamp_seconds"
        const val METRIC_BACKUP_LAST_SIZE_BYTES = "miru_backup_last_size_bytes"
        const val METRIC_BACKUP_STORED_COUNT = "miru_backup_stored_count"
        const val METRIC_BACKUP_STORED_BYTES = "miru_backup_stored_bytes"
        const val METRIC_BACKUP_PRUNED_TOTAL = "miru_backup_pruned_total"
        const val METRIC_BACKUP_S3_UPLOADS_TOTAL = "miru_backup_s3_uploads_total"
        const val METRIC_BACKUP_S3_UPLOAD_DURATION_SECONDS = "miru_backup_s3_upload_duration_seconds"
        const val METRIC_BACKUP_S3_PRUNED_TOTAL = "miru_backup_s3_pruned_total"

        const val TAG_SERVER = "server"
        const val TAG_DECISION = "decision"
        const val TAG_LOCATION = "location"
        const val TAG_MEDIA_TYPE = "media_type"
        const val TAG_HW_TRANSCODE = "hw_transcode"
        const val TAG_LIBRARY = "library"
        const val TAG_ENDPOINT = "endpoint"
        const val TAG_RANGE = "range"
        const val TAG_OPERATION = "operation"
        const val TAG_PRIORITY = "priority"
        const val TAG_TRIGGER = "trigger"
        const val TAG_REASON = "reason"
        const val TAG_SCOPE = "scope"
        const val TAG_REBUILT = "rebuilt"
        const val TAG_TIER = "tier"
        const val TAG_RESULT = "result"
        const val TAG_STATUS = "status"

        private val LATENCY_SLOS: Array<Duration> =
            arrayOf(
                Duration.ofMillis(1),
                Duration.ofMillis(5),
                Duration.ofMillis(10),
                Duration.ofMillis(25),
                Duration.ofMillis(50),
                Duration.ofMillis(100),
                Duration.ofMillis(250),
                Duration.ofMillis(500),
                Duration.ofSeconds(1),
                Duration.ofMillis(2_500),
                Duration.ofSeconds(5),
                Duration.ofSeconds(10),
            )

        private val VALID_CORE_WRITE_OPERATIONS = CoreWriteOperation.entries.map { it.label }.toSet()
        private val VALID_WRITE_PRIORITIES = WritePriority.entries.map { it.name.lowercase() }.toSet()
        private val VALID_RECONCILE_TRIGGERS = ReconcileTrigger.entries.map { it.name.lowercase() }.toSet()
        private val VALID_BACKUP_TRIGGERS = BackupTrigger.entries.map { it.wireValue }.toSet()
        private const val BACKUP_STATUS_SUCCESS = "success"
        private const val BACKUP_STATUS_FAILURE = "failure"
        private val VALID_STATS_ENDPOINTS =
            setOf(
                "overview",
                "user",
                "heatmap",
                "clients",
                "transcode_causes",
                "wrapped",
                "library_storage_roi",
                "section_storage_roi",
            )

        internal fun normalizeCoreWriteOperation(raw: String?): String {
            val candidate = raw?.trim()?.lowercase().orEmpty()
            return if (candidate in VALID_CORE_WRITE_OPERATIONS) candidate else OTHER_VALUE
        }

        internal fun normalizeWritePriority(raw: String?): String {
            val candidate = raw?.trim()?.lowercase().orEmpty()
            return if (candidate in VALID_WRITE_PRIORITIES) candidate else WritePriority.HIGH.name.lowercase()
        }

        internal fun normalizeReconcileTrigger(raw: String?): String {
            val candidate = raw?.trim()?.lowercase().orEmpty()
            return if (candidate in VALID_RECONCILE_TRIGGERS) candidate else OTHER_VALUE
        }

        internal fun normalizeBackupTrigger(raw: String?): String {
            val candidate = raw?.trim()?.lowercase().orEmpty()
            return if (candidate in VALID_BACKUP_TRIGGERS) candidate else BackupTrigger.MANUAL.wireValue
        }

        internal fun normalizeStatsEndpoint(raw: String?): String {
            val candidate = raw?.trim()?.lowercase().orEmpty()
            return if (candidate in VALID_STATS_ENDPOINTS) candidate else OTHER_VALUE
        }

        private const val DEFAULT_SERVER_LABEL = "plex"
        private const val UNKNOWN_VALUE = "unknown"
        private const val OTHER_VALUE = "other"

        private val VALID_DECISIONS = StreamDecision.entries.map { it.name.lowercase() }.toSet()
        private val VALID_LOCATIONS = StreamLocation.entries.map { it.name.lowercase() }.toSet()
        private val VALID_MEDIA_TYPES = MediaType.entries.map { it.name.lowercase() }.toSet()
        private val VALID_SECTION_TYPES = LibrarySectionType.entries.map { it.name.lowercase() }.toSet()

        internal fun normalizeDecision(raw: String?): String {
            val candidate = raw?.trim()?.lowercase().orEmpty()
            return if (candidate in VALID_DECISIONS) candidate else UNKNOWN_VALUE
        }

        internal fun normalizeLocation(raw: String?): String {
            val candidate = raw?.trim()?.lowercase().orEmpty()
            return if (candidate in VALID_LOCATIONS) candidate else UNKNOWN_VALUE
        }

        internal fun normalizeMediaType(raw: String?): String {
            val candidate = raw?.trim()?.lowercase().orEmpty()
            return if (candidate in VALID_MEDIA_TYPES) candidate else UNKNOWN_VALUE
        }

        internal fun normalizeSectionType(raw: String?): String {
            val candidate = raw?.trim()?.lowercase().orEmpty()
            return if (candidate in VALID_SECTION_TYPES) candidate else OTHER_VALUE
        }

        internal fun disambiguateServerLabels(serverNamesById: Map<String, String>): Map<String, String> {
            val trimmedById =
                serverNamesById.mapValues { (id, name) ->
                    name.trim().ifEmpty { id.trim().ifEmpty { DEFAULT_SERVER_LABEL } }
                }
            val idsByName = linkedMapOf<String, MutableList<String>>()
            for ((id, name) in trimmedById) {
                idsByName.getOrPut(name) { mutableListOf() } += id
            }
            val result = linkedMapOf<String, String>()
            for ((name, ids) in idsByName) {
                if (ids.size == 1) {
                    result[ids.first()] = name
                } else {
                    val sortedIds = ids.sorted()
                    var prefixLen = 4
                    while (prefixLen < 36 && sortedIds.map { it.take(prefixLen) }.distinct().size < sortedIds.size) {
                        prefixLen += 4
                    }
                    for (id in sortedIds) {
                        result[id] = "$name (${id.take(prefixLen)})"
                    }
                }
            }
            return result
        }

        internal fun normalizeLibraryLabel(
            title: String,
            sectionKey: String,
        ): String =
            title.trim().takeIf { it.isNotEmpty() }
                ?: sectionKey.trim().takeIf { it.isNotEmpty() }
                ?: UNKNOWN_VALUE
    }
}
