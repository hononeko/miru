package app.hononeko.miru.metrics

import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.runtime.ServerWebsocketReconnectEvent
import app.hononeko.miru.adapter.runtime.ServerWebsocketStateEvent
import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.analytics.cache.StatsCacheEvictionReason
import app.hononeko.miru.analytics.cache.StatsCacheInvalidationScope
import app.hononeko.miru.artwork.ArtworkCacheLookupResult
import app.hononeko.miru.artwork.ArtworkCacheTier
import app.hononeko.miru.artwork.ArtworkCacheTierStats
import app.hononeko.miru.artwork.ImageOutputFormat
import app.hononeko.miru.artwork.ImageTranscodeFailureReason
import app.hononeko.miru.artwork.ImageTranscodeMetricsListener
import app.hononeko.miru.backup.BackupMetricsListener
import app.hononeko.miru.backup.BackupTrigger
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.MetricsScraper
import app.hononeko.miru.library.LibrarySyncSummary
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.port.CoreWriteOperation
import app.hononeko.miru.persistence.port.DatabaseTelemetryListener
import app.hononeko.miru.persistence.port.WritePriority
import app.hononeko.miru.session.ReconcileTrigger
import app.hononeko.miru.session.SessionEvent
import arrow.core.Either
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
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
 * Thin coordinator exposing bounded-cardinality Prometheus telemetry for Miru by wiring reactive
 * session/library/WebSocket streams to dedicated domain meter binders ([LiveStreamMetricsBinder],
 * [LibraryMetricsBinder], and [MiruMetricsTelemetry]'s cache/analytics, database/job, and
 * system/backup binders).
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
    serverNameByIdProvider: suspend (String) -> String? = { null },
    activeWebsocketServerLabelProvider: suspend () -> String? = { null },
    allServerNamesProvider: (suspend () -> Map<String, String>)? = null,
    private val websocketStateEvents: Flow<ServerWebsocketStateEvent>? = null,
    private val websocketReconnectEvents: Flow<ServerWebsocketReconnectEvent>? = null,
    private val currentWebsocketStatesProvider: (suspend () -> List<ServerWebsocketStateEvent>)? = null,
    artworkCacheStatsProvider: ((ArtworkCacheTier) -> ArtworkCacheTierStats)? = null,
    statsCacheBytesProvider: (() -> Long)? = null,
    statsCacheEntriesProvider: (() -> Int)? = null,
    private val scope: CoroutineScope? = null,
    val telemetry: MiruMetricsTelemetry = MiruMetricsTelemetry(registry),
) : RealtimeLifecycle,
    MetricsScraper,
    AutoCloseable {
    private val logger = LoggerFactory.getLogger(MiruMetricsService::class.java)
    private val lifecycleLock = Any()
    private val gaugePublishLock = Any()
    private val stateMutex = Mutex()
    private var collectorJob: Job? = null
    private val useMultiServerWebsocket: Boolean =
        websocketStateEvents != null || currentWebsocketStatesProvider != null || websocketReconnectEvents != null

    val liveStreamBinder =
        LiveStreamMetricsBinder(
            registry = registry,
            gaugePublishLock = gaugePublishLock,
            serverNameByIdProvider = serverNameByIdProvider,
            activeWebsocketServerLabelProvider = activeWebsocketServerLabelProvider,
            allServerNamesProvider = allServerNamesProvider,
            useMultiServerWebsocket = useMultiServerWebsocket,
            initialWebsocketConnected = websocketConnected.value,
        )

    val libraryBinder =
        LibraryMetricsBinder(
            registry = registry,
            gaugePublishLock = gaugePublishLock,
        )

    init {
        artworkCacheStatsProvider?.let { telemetry.cacheAndAnalyticsBinder.registerArtworkCacheGauges(it) }
        if (statsCacheBytesProvider != null && statsCacheEntriesProvider != null) {
            registerStatsCacheGauges(statsCacheBytesProvider, statsCacheEntriesProvider)
        }
    }

    /** Registers live stats cache bytes/entries gauges once (safe to call from runtime wiring). */
    fun registerStatsCacheGauges(
        bytesProvider: () -> Long,
        entriesProvider: () -> Int,
    ) = telemetry.cacheAndAnalyticsBinder.registerStatsCacheGauges(bytesProvider, entriesProvider)

    /** Returns a [DatabaseTelemetryListener] wired directly to this registry's core write & rollup metrics. */
    fun databaseTelemetryListener(): DatabaseTelemetryListener = telemetry.databaseTelemetryListener()

    /** Returns a [BackupMetricsListener] wired directly to this registry's backup metrics. */
    fun backupMetricsListener(): BackupMetricsListener = telemetry.backupMetricsListener()

    /** Returns an [ImageTranscodeMetricsListener] wired directly to this registry's artwork transcode metrics. */
    fun imageTranscodeMetricsListener(): ImageTranscodeMetricsListener = telemetry.imageTranscodeMetricsListener()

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
            liveStreamBinder.replaceActiveSessions(sessions)
        }
    }

    suspend fun handleSessionEvent(event: SessionEvent) {
        stateMutex.withLock {
            liveStreamBinder.onSessionEvent(event)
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
            liveStreamBinder.clearServerNameCache()
            liveStreamBinder.refreshServerNameCache()
            libraryBinder.publish(sections) { serverId -> liveStreamBinder.resolveServerLabel(serverId) }
            liveStreamBinder.publishWebsocketGauges()
        }
    }

    suspend fun refreshWebsocketState(connected: Boolean) {
        stateMutex.withLock {
            liveStreamBinder.updateSingleWebsocketState(connected)
        }
    }

    suspend fun refreshAllWebsocketStates() {
        val snapshot = currentWebsocketStatesProvider?.invoke().orEmpty()
        stateMutex.withLock {
            liveStreamBinder.replaceWebsocketStates(snapshot)
        }
    }

    suspend fun handleWebsocketStateEvent(event: ServerWebsocketStateEvent) {
        stateMutex.withLock {
            liveStreamBinder.onWebsocketStateEvent(event)
        }
    }

    suspend fun recordServerWebsocketReconnect(event: ServerWebsocketReconnectEvent) {
        stateMutex.withLock {
            liveStreamBinder.recordServerWebsocketReconnect(event)
        }
    }

    suspend fun onServerDisconnected(serverId: String? = null) {
        if (useMultiServerWebsocket) {
            stateMutex.withLock {
                if (!serverId.isNullOrBlank()) {
                    liveStreamBinder.removeWebsocketServer(serverId)
                }
            }
            refreshAllWebsocketStates()
        } else {
            refreshWebsocketState(websocketConnected.value)
        }
        refreshActiveSessions()
    }

    suspend fun onServerRemoved(serverId: String) {
        stateMutex.withLock {
            liveStreamBinder.removeServerFromCache(serverId)
            liveStreamBinder.removeWebsocketServer(serverId)
        }
        if (useMultiServerWebsocket) {
            refreshAllWebsocketStates()
        }
        refreshActiveSessions()
        refreshLibraryStats()
    }

    suspend fun recordWebsocketReconnect() {
        stateMutex.withLock {
            liveStreamBinder.recordSingleWebsocketReconnect()
        }
    }

    /** Counts a stats cache lookup for [endpoint], one of a fixed set of stats endpoints. */
    fun recordStatsCacheLookup(
        endpoint: String,
        hit: Boolean,
    ) = telemetry.recordStatsCacheLookup(endpoint, hit)

    /** Counts a stale-while-revalidate (SWR) hit for a coarse stats [endpoint]. */
    fun recordStatsCacheStaleHit(endpoint: String) = telemetry.recordStatsCacheStaleHit(endpoint)

    /** Counts a stats cache eviction by bounded [reason] (`capacity`, `expired`). */
    fun recordStatsCacheEviction(reason: StatsCacheEvictionReason) = telemetry.recordStatsCacheEviction(reason)

    /** Counts a stats cache invalidation by bounded [scope] (`all`, `playback`, `library`, `user`). */
    fun recordStatsCacheInvalidation(scope: StatsCacheInvalidationScope) = telemetry.recordStatsCacheInvalidation(scope)

    /** Records core database write duration for a strictly bounded [operation] label. */
    fun recordCoreWriteDuration(
        operation: String,
        durationNanos: Long,
    ) = telemetry.recordCoreWriteDuration(operation, durationNanos)

    /** Records SQLite writer gate / lock wait duration in seconds by bounded [priority] (`high`, `background`). */
    fun recordDbWriteWaitDuration(
        priority: String,
        durationNanos: Long,
    ) = telemetry.recordDbWriteWaitDuration(priority, durationNanos)

    /** Increments the SQLite busy/lock retry counter. */
    fun recordDbBusyRetry() = telemetry.recordDbBusyRetry()

    /** Records per-server session reconciliation cycle duration by bounded [trigger] label. */
    fun recordSessionReconcileDuration(
        trigger: String,
        durationNanos: Long,
    ) = telemetry.recordSessionReconcileDuration(trigger, durationNanos)

    /** Records analytics read query duration by strictly bounded [endpoint] and [range] labels. */
    fun recordAnalyticsQueryDuration(
        endpoint: String,
        range: String?,
        durationNanos: Long,
    ) = telemetry.recordAnalyticsQueryDuration(endpoint, range, durationNanos)

    /** Records a database backup run outcome and duration by bounded [trigger] (`manual`, `scheduled`). */
    fun recordBackupRun(
        trigger: String,
        success: Boolean,
        durationNanos: Long,
        compressedSizeBytes: Long? = null,
        completedAtEpochSeconds: Long? = null,
    ) = telemetry.recordBackupRun(trigger, success, durationNanos, compressedSizeBytes, completedAtEpochSeconds)

    /** Updates stored database backup count and total compressed byte footprint gauges. */
    fun updateBackupStoredInventory(
        storedCount: Int,
        storedBytes: Long,
    ) = telemetry.updateBackupStoredInventory(storedCount, storedBytes)

    /** Increments the pruned scheduled backups counter by [count]. */
    fun recordBackupsPruned(count: Int) = telemetry.recordBackupsPruned(count)

    /** Records an S3 off-site backup upload outcome and duration by bounded [trigger] (`manual`, `scheduled`). */
    fun recordBackupS3Upload(
        trigger: String,
        success: Boolean,
        durationNanos: Long,
    ) = telemetry.recordBackupS3Upload(trigger, success, durationNanos)

    /** Increments the pruned S3 scheduled backups counter by [count]. */
    fun recordBackupS3Pruned(count: Int) = telemetry.recordBackupS3Pruned(count)

    /** Updates the rollup drift pending gauge (`true` -> 1, `false` -> 0). */
    fun setRollupDriftPending(pending: Boolean) = telemetry.setRollupDriftPending(pending)

    /** Records playback stats rollup maintenance duration by whether a rebuild occurred. */
    fun recordRollupMaintenanceDuration(
        durationNanos: Long,
        rebuilt: Boolean,
    ) = telemetry.recordRollupMaintenanceDuration(durationNanos, rebuilt)

    /** Counts an artwork cache lookup outcome for a fixed cache [tier] and [result]. */
    fun recordArtworkCacheLookup(
        tier: ArtworkCacheTier,
        result: ArtworkCacheLookupResult,
    ) = telemetry.recordArtworkCacheLookup(tier, result)

    /** Records a successful local native artwork transcode by bounded output [format] and duration. */
    fun recordArtworkTranscodeSuccess(
        format: ImageOutputFormat,
        durationNanos: Long,
    ) = telemetry.recordArtworkTranscodeSuccess(format, durationNanos)

    /** Records a failed local native artwork transcode by bounded output [format], [reason], and duration. */
    fun recordArtworkTranscodeFailure(
        format: ImageOutputFormat,
        reason: ImageTranscodeFailureReason,
        durationNanos: Long,
    ) = telemetry.recordArtworkTranscodeFailure(format, reason, durationNanos)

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
        const val METRIC_ARTWORK_TRANSCODES_TOTAL = "miru_artwork_transcodes_total"
        const val METRIC_ARTWORK_TRANSCODE_FAILURES_TOTAL = "miru_artwork_transcode_failures_total"
        const val METRIC_ARTWORK_TRANSCODE_DURATION_SECONDS = "miru_artwork_transcode_duration_seconds"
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
        const val TAG_OUTCOME = "outcome"
        const val TAG_FORMAT = "format"

        private val VALID_CORE_WRITE_OPERATIONS = CoreWriteOperation.entries.map { it.label }.toSet()
        private val VALID_WRITE_PRIORITIES = WritePriority.entries.map { it.name.lowercase() }.toSet()
        private val VALID_RECONCILE_TRIGGERS = ReconcileTrigger.entries.map { it.name.lowercase() }.toSet()
        private val VALID_BACKUP_TRIGGERS = BackupTrigger.entries.map { it.wireValue }.toSet()
        private val VALID_STATS_ENDPOINTS: Set<String> = AnalyticsQueryTelemetry.ALL_STATS_CACHE_ENDPOINT_LABELS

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

        private const val DEFAULT_SERVER_LABEL = "unknown"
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
