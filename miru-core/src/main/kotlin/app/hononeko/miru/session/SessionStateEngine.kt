package app.hononeko.miru.session

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.TranscodeCauseClassifier
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseTransactionRunner
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.SessionFinalizationOutcome
import app.hononeko.miru.persistence.model.SessionFinalizationRequest
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.calculateCompletionPercent
import app.hononeko.miru.persistence.model.moreConvertedStreamTech
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import app.hononeko.miru.logging.kv
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private const val MILLIS_PER_SECOND = 1_000L
private const val SESSION_EVENT_BUFFER_CAPACITY = 256
private const val DEFAULT_ACTIVE_SESSION_PERSIST_THROTTLE_MS = 10_000L
private val PLAYING_STATE = PlaybackState.PLAYING.name.lowercase()
private val BUFFERING_STATE = PlaybackState.BUFFERING.name.lowercase()
private val PAUSED_STATE = PlaybackState.PAUSED.name.lowercase()
private val STOPPED_STATE = PlaybackState.STOPPED.name.lowercase()

/**
 * Stream details for a history row merged from two segments: the more converted segment's, so a transcode
 * in one segment (e.g. burned-in subtitles) is not erased by a later direct-play resume. Ties go to [later].
 */
fun moreConverted(
    earlier: StreamTechRecord,
    later: StreamTechRecord,
): StreamTechRecord = moreConvertedStreamTech(earlier, later)

/**
 * Reconciles active stream snapshots into persisted `active_sessions` and finalized `playback_history` records.
 */
@Suppress("LongParameterList")
class SessionStateEngine(
    private val serverIdProvider: suspend () -> Either<MiruError, String>,
    private val userRepository: UserRepository,
    private val activeSessionRepository: ActiveSessionRepository,
    private val playbackHistoryRepository: PlaybackWriteRepository,
    private val config: SessionConfig = SessionConfig(),
    private val missedPollsThreshold: Int = DEFAULT_MISSED_POLLS_THRESHOLD,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    private val userLastSeenThrottleMs: Long = DEFAULT_USER_LAST_SEEN_THROTTLE_MS,
    private val activeSessionPersistThrottleMs: Long = DEFAULT_ACTIVE_SESSION_PERSIST_THROTTLE_MS,
    private val fastPathRevalidateIntervalMs: Long = DEFAULT_FAST_PATH_REVALIDATE_INTERVAL_MS,
    private val onReconcileCompleted: ((ReconcileTrigger, Long) -> Unit)? = null,
    private val serverType: String? = null,
    private val featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.ALL_ENABLED,
) : ActiveSessionsSink {
    init {
        require(missedPollsThreshold >= 1) { "missedPollsThreshold must be >= 1" }
        require(userLastSeenThrottleMs >= 0L) { "userLastSeenThrottleMs must be >= 0" }
        require(activeSessionPersistThrottleMs >= 0L) { "activeSessionPersistThrottleMs must be >= 0" }
        require(fastPathRevalidateIntervalMs >= 0L) { "fastPathRevalidateIntervalMs must be >= 0" }
    }

    private data class PublishedSnapshot(
        val sessions: List<ActiveSessionRecord>,
        val liveTechByKey: Map<ActiveSessionKey, StreamTechnicalInfo>,
    )

    private data class TrackedSession(
        val record: ActiveSessionRecord,
        val pausedDurationMs: Long = record.pausedDurationSec * MILLIS_PER_SECOND,
        val fromCrashRecovery: Boolean = false,
        val peakStreamTech: StreamTechRecord = record.streamTech,
        val lastPersistedAtMs: Long = record.lastSeenAtMs,
        val lastFullReconcileAtMs: Long = record.lastSeenAtMs,
    )

    private class WorkingState(
        val tracked: LinkedHashMap<ActiveSessionKey, TrackedSession>,
        val liveTechByKey: LinkedHashMap<ActiveSessionKey, StreamTechnicalInfo>,
        val lastPersistedUserSeenMs: HashMap<String, Long>,
        val pendingDisallowedKeys: LinkedHashSet<ActiveSessionKey>,
        var recovered: Boolean,
        var sessionSetChanged: Boolean = false,
    )

    private val logger = LoggerFactory.getLogger(SessionStateEngine::class.java)
    private val mutex = Mutex()
    private val tracked = linkedMapOf<ActiveSessionKey, TrackedSession>()
    private val liveTechByKey = linkedMapOf<ActiveSessionKey, StreamTechnicalInfo>()
    private val lastPersistedUserSeenMs = hashMapOf<String, Long>()
    private val pendingDisallowedKeys = linkedSetOf<ActiveSessionKey>()
    private var recovered = false
    private val publishedSnapshot = AtomicReference(PublishedSnapshot(emptyList(), emptyMap()))

    // Bumped under the mutex strictly after publishing publishedSnapshot, so a reader can tell whether the sessions
    // it read here and the rows it read from `active_sessions` describe the same moment.
    private val sessionSetVersion = AtomicLong()

    private val _sessionEvents =
        MutableSharedFlow<SessionEvent>(
            extraBufferCapacity = SESSION_EVENT_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val sessionEvents: SharedFlow<SessionEvent> = _sessionEvents.asSharedFlow()

    fun currentSessions(): List<ActiveSessionRecord> = publishedSnapshot.get().sessions

    /** Changes whenever a session starts, ends, or is restored from `active_sessions`; never on a plain update. */
    fun sessionSetVersion(): Long = sessionSetVersion.get()

    fun currentLiveTechnical(): Map<ActiveSessionKey, StreamTechnicalInfo> = publishedSnapshot.get().liveTechByKey

    suspend fun recoverFromPersistence(): Either<MiruError, Unit> =
        mutex.withLock {
            either {
                val serverId = serverIdProvider().bind()
                val working = snapshotWorkingStateLocked()
                transactionRunner
                    .withReadTransaction("session_recover") {
                        ensureRecovered(serverId, working, purgeDisallowed = false)
                    }.bind()
                commitWorkingStateLocked(working)
            }
        }

    /** Clears in-memory tracked sessions without modifying the database so a restarted runtime re-recovers cleanly. */
    suspend fun resetInMemoryState() {
        mutex.withLock {
            tracked.clear()
            liveTechByKey.clear()
            lastPersistedUserSeenMs.clear()
            pendingDisallowedKeys.clear()
            recovered = false
            publishedSnapshot.set(PublishedSnapshot(emptyList(), emptyMap()))
            sessionSetVersion.incrementAndGet()
        }
    }

    override suspend fun onSnapshots(
        snapshots: List<ActiveStreamSnapshot>,
        trigger: ReconcileTrigger,
        stopped: Set<StoppedPlayback>,
    ) {
        reconcile(snapshots, trigger, stopped).fold(
            ifLeft = { error ->
                logger.warn(
                    "Session reconciliation failed {} {}",
                    kv("trigger", trigger.name),
                    kv("reason", error.message),
                )
            },
            ifRight = { /* Events emitted after persistence succeeds */ },
        )
    }

    /**
     * Fast path for WebSocket progress/buffering notifications on an already-tracked session:
     * updates `viewOffsetMs` and `playing`/`buffering` state in-place without forcing an upstream
     * `/status/sessions` fetch, while still requiring a full revalidation every
     * [fastPathRevalidateIntervalMs] and on session starts, stops, item changes, or pause transitions.
     */
    override suspend fun tryApplyPlayingEvent(event: MediaServerEvent.PlayingEvent): Boolean {
        if (fastPathRevalidateIntervalMs <= 0L || event.state == PlaybackState.STOPPED) {
            return false
        }
        val emitted =
            mutex.withLock {
                if (!recovered || tracked.isEmpty()) return false
                val match = findUniqueTrackedSessionLocked(event) ?: return false
                val (key, prev) = match
                if (prev.fromCrashRecovery) return false
                val nowMs = clock()
                if (nowMs - prev.lastFullReconcileAtMs >= fastPathRevalidateIntervalMs) return false

                val nextState = event.state.name.lowercase()
                if (!isFastPathStateTransition(prev.record.state, nextState)) return false

                applyFastPathPlayingUpdateLocked(key, prev, event, nextState, nowMs)
            } ?: return true

        _sessionEvents.emit(emitted)
        return true
    }

    private fun findUniqueTrackedSessionLocked(
        event: MediaServerEvent.PlayingEvent,
    ): Map.Entry<ActiveSessionKey, TrackedSession>? {
        var found: Map.Entry<ActiveSessionKey, TrackedSession>? = null
        for (entry in tracked.entries) {
            val key = entry.key
            val matchesKey = key.sessionKey == event.sessionKey
            val matchesRating = event.ratingKey == null || key.ratingKey == event.ratingKey
            if (matchesKey && matchesRating) {
                if (found != null) return null
                found = entry
            }
        }
        return found
    }

    private fun isFastPathStateTransition(
        previousState: String,
        nextState: String,
    ): Boolean =
        previousState == nextState ||
            (previousState == PLAYING_STATE && nextState == BUFFERING_STATE) ||
            (previousState == BUFFERING_STATE && nextState == PLAYING_STATE)

    private suspend fun applyFastPathPlayingUpdateLocked(
        key: ActiveSessionKey,
        prev: TrackedSession,
        event: MediaServerEvent.PlayingEvent,
        nextState: String,
        nowMs: Long,
    ): SessionEvent.SessionUpdated? {
        val totalPausedMs = accumulatePauseDurationMs(prev, nowMs)
        val nextViewOffsetMs =
            when {
                event.viewOffsetMs == null -> prev.record.viewOffsetMs
                MediaPlaybackSemantics.isLiveTv(prev.record.media.mediaType) &&
                    event.viewOffsetMs == 0L &&
                    prev.record.viewOffsetMs > 0L -> prev.record.viewOffsetMs
                else -> event.viewOffsetMs
            }
        val updated =
            prev.record.copy(
                state = nextState,
                viewOffsetMs = nextViewOffsetMs,
                lastSeenAtMs = nowMs,
                pausedDurationSec = (totalPausedMs / MILLIS_PER_SECOND).toInt(),
                pausedAtMs = resolvePausedAtMs(prev, nextState, nowMs),
                missedPolls = 0,
            )
        val shouldPersistSession = requiresActiveSessionPersist(prev, updated, nowMs)
        val lastUserSeen = lastPersistedUserSeenMs[prev.record.userId]
        val shouldPersistUser = lastUserSeen == null || nowMs - lastUserSeen >= userLastSeenThrottleMs

        val working = snapshotWorkingStateLocked()
        if (shouldPersistSession || shouldPersistUser) {
            val persisted =
                transactionRunner.withTransaction("session_fast_progress") {
                    if (shouldPersistUser) {
                        userRepository.updateLastSeen(prev.record.userId, lastSeenAtMs = nowMs).bind()
                    }
                    if (shouldPersistSession) {
                        activeSessionRepository.upsert(updated).bind()
                    }
                }
            persisted.onLeft { error ->
                logger.warn("Fast-path session progress persistence failed: {}", error.message)
                return null
            }
            if (shouldPersistUser) {
                working.lastPersistedUserSeenMs[prev.record.userId] = nowMs
            }
        }

        working.tracked[key] =
            prev.copy(
                record = updated,
                pausedDurationMs = totalPausedMs,
                lastPersistedAtMs = if (shouldPersistSession) nowMs else prev.lastPersistedAtMs,
            )
        commitWorkingStateLocked(working)

        return SessionEvent.SessionUpdated(
            serverId = key.serverId,
            key = key,
            timestampMs = nowMs,
            session = updated,
            previousState = prev.record.state,
            previousStreamDecision = prev.record.streamTech.streamDecision,
            streamDecisionChanged = false,
            liveTechnical = liveTechByKey[key],
        )
    }

    suspend fun reconcile(
        snapshots: List<ActiveStreamSnapshot>,
        trigger: ReconcileTrigger,
        stopped: Set<StoppedPlayback> = emptySet(),
    ): Either<MiruError, List<SessionEvent>> {
        val startNanos = System.nanoTime()
        val result =
            try {
                mutex.withLock {
                either {
                    // Resolve serverId before opening the DB transaction so upstream health checks never hold a tx open.
                    val serverId = serverIdProvider().bind()
                    val hasNoPendingWork = recovered && tracked.isEmpty() && pendingDisallowedKeys.isEmpty()
                    if (hasNoPendingWork && snapshots.isEmpty()) {
                        return@either emptyList()
                    }
                    val working = snapshotWorkingStateLocked()
                    tryReconcileProgressOnlyLocked(serverId, snapshots, working)?.let { fastEvents ->
                        commitWorkingStateLocked(working)
                        return@either fastEvents
                    }
                    val events =
                        transactionRunner
                            .withTransaction("session_reconcile") {
                                ensureRecovered(serverId, working, purgeDisallowed = true)
                                val nowMs = clock()
                                val events = mutableListOf<SessionEvent>()
                                val pendingSessionUpserts = linkedMapOf<ActiveSessionKey, ActiveSessionRecord>()

                                val incomingKeys = HashSet<ActiveSessionKey>(snapshots.size)
                                val incomingSessionKeys = HashSet<String>(snapshots.size)
                                for (snapshot in snapshots) {
                                    val key = snapshotKey(serverId, snapshot)
                                    incomingKeys += key
                                    if (snapshot.state != PlaybackState.STOPPED) {
                                        incomingSessionKeys += key.sessionKey
                                    }
                                }

                                for (snapshot in snapshots) {
                                    val key = snapshotKey(serverId, snapshot)
                                    val existing = working.tracked[key]
                                    val event =
                                        if (existing == null) {
                                            handleNewSnapshot(serverId, key, snapshot, nowMs, working, pendingSessionUpserts)
                                        } else {
                                            handleOngoingSnapshot(serverId, existing, snapshot, nowMs, working, pendingSessionUpserts)
                                        }
                                    if (event != null) {
                                        events += event
                                    }
                                }

                                for ((key, prev) in working.tracked.entries.toList()) {
                                    if (key in incomingKeys) continue
                                    val reportedStopped = stopped.any { it.matches(key.sessionKey, key.ratingKey) }
                                    val event =
                                        handleMissingSession(
                                            serverId = serverId,
                                            prev = prev,
                                            incomingSessionKeys = incomingSessionKeys,
                                            reportedStopped = reportedStopped,
                                            nowMs = nowMs,
                                            working = working,
                                            pendingSessionUpserts = pendingSessionUpserts,
                                        )
                                    if (event != null) {
                                        events += event
                                    }
                                }

                                if (pendingSessionUpserts.isNotEmpty()) {
                                    activeSessionRepository.upsertBatch(pendingSessionUpserts.values.toList()).bind()
                                }

                                events.toList()
                            }.bind()

                    commitWorkingStateLocked(working)
                    logger.debug(
                        "Reconciled session state {} {} {} {}",
                        kv("trigger", trigger.name),
                        kv("snapshots", snapshots.size),
                        kv("active", tracked.size),
                        kv("events", events.size),
                    )
                    events
                }
            }
            } finally {
                onReconcileCompleted?.invoke(trigger, (System.nanoTime() - startNanos).coerceAtLeast(0L))
            }

        result.onRight { events ->
            for (event in events) {
                _sessionEvents.emit(event)
            }
        }
        return result
    }

    /**
     * Closes all live and persisted active sessions for [serverId] using normal stop semantics
     * (writing plays meeting [SessionConfig.minPlayDurationSeconds] to history, deleting rows from
     * `active_sessions`, and emitting [SessionEvent.SessionStopped] events).
     */
    suspend fun closeAllSessionsForServer(serverId: String): Either<MiruError, List<SessionEvent.SessionStopped>> {
        val result =
            mutex.withLock {
                either {
                    val working = snapshotWorkingStateLocked()
                    val stoppedEvents =
                        transactionRunner
                            .withTransaction("session_close_all") {
                                val nowMs = clock()
                                val persisted = activeSessionRepository.findByServer(serverId).bind()
                                val targets = linkedMapOf<ActiveSessionKey, Pair<ActiveSessionRecord, Long>>()
                                for (persistedRecord in persisted) {
                                    targets[persistedRecord.key] =
                                        persistedRecord to (persistedRecord.pausedDurationSec * MILLIS_PER_SECOND)
                                }
                                for ((key, entry) in working.tracked) {
                                    if (key.serverId == serverId) {
                                        targets[key] = entry.record to accumulatePauseDurationMs(entry, nowMs)
                                    }
                                }

                                val events = mutableListOf<SessionEvent.SessionStopped>()
                                for ((key, target) in targets) {
                                    val (record, pausedDurationMs) = target
                                    if (!featurePolicy.isSessionMediaTypeAllowed(record.media.mediaType)) {
                                        activeSessionRepository.deleteByKey(key).bind()
                                        working.pendingDisallowedKeys.remove(key)
                                        removeTrackedSession(key, working)
                                        continue
                                    }
                                    val peakTech = working.tracked[key]?.peakStreamTech ?: record.streamTech
                                    val stoppedEvent =
                                        finalizeSession(
                                            serverId = serverId,
                                            record = record,
                                            pausedDurationMs = pausedDurationMs,
                                            stoppedAtMs = nowMs,
                                            reason = StopReason.EXPLICIT_STOP,
                                            eventTimestampMs = nowMs,
                                            peakStreamTech = peakTech,
                                            working = working,
                                        )
                                    if (stoppedEvent != null) {
                                        events += stoppedEvent
                                    }
                                }
                                if (working.tracked.keys.none { it.serverId == serverId }) {
                                    working.recovered = false
                                }
                                events.toList()
                            }.bind()

                    commitWorkingStateLocked(working)
                    stoppedEvents
                }
            }

        result.onRight { events ->
            for (event in events) {
                _sessionEvents.emit(event)
            }
        }
        return result
    }

    /**
     * Immediately drops active sessions belonging to [excludedSectionKeys] on [serverId] without
     * writing any rows to `playback_history`, emitting [SessionEvent.SessionStopped] (with
     * `historyRecord = null`) so live dashboards clear right away.
     */
    suspend fun discardSessionsForSections(
        serverId: String,
        excludedSectionKeys: Set<String>,
        resolveSectionKey: suspend (ratingKey: String) -> String? = { null },
    ): Either<MiruError, List<SessionEvent.SessionStopped>> {
        if (excludedSectionKeys.isEmpty()) return Either.Right(emptyList())
        val normalizedExcluded = excludedSectionKeys.mapNotNullTo(LinkedHashSet()) { it.trim().takeIf(String::isNotEmpty) }
        if (normalizedExcluded.isEmpty()) return Either.Right(emptyList())

        val result =
            mutex.withLock {
                either {
                    val working = snapshotWorkingStateLocked()
                    val persisted = activeSessionRepository.findByServer(serverId).bind()
                    val candidateRecords = linkedMapOf<ActiveSessionKey, ActiveSessionRecord>()
                    for (record in persisted) {
                        candidateRecords[record.key] = record
                    }
                    for ((key, entry) in working.tracked) {
                        if (key.serverId == serverId) {
                            candidateRecords[key] = entry.record
                        }
                    }

                    // Resolve any missing section keys (e.g. Jellyfin/Silo sessions started before any exclusion)
                    // outside the write transaction so upstream lookups never hold a DB lock.
                    val matchingTargets = linkedMapOf<ActiveSessionKey, ActiveSessionRecord>()
                    for ((key, record) in candidateRecords) {
                        val sectionKey =
                            record.media.librarySectionKey?.trim()?.takeIf { it.isNotEmpty() }
                                ?: resolveSectionKey(record.media.ratingKey)?.trim()?.takeIf { it.isNotEmpty() }
                        if (sectionKey != null && sectionKey in normalizedExcluded) {
                            matchingTargets[key] = record
                        }
                    }
                    if (matchingTargets.isEmpty()) {
                        return@either emptyList()
                    }

                    val nowMs = clock()
                    val stoppedEvents =
                        transactionRunner
                            .withTransaction("session_discard_excluded") {
                                val events = mutableListOf<SessionEvent.SessionStopped>()
                                for ((key, record) in matchingTargets) {
                                    activeSessionRepository.deleteByKey(key).bind()
                                    val lastLiveTech = working.liveTechByKey[key]
                                    removeTrackedSession(key, working)
                                    events +=
                                        SessionEvent.SessionStopped(
                                            serverId = serverId,
                                            key = key,
                                            timestampMs = nowMs,
                                            session = record,
                                            historyRecord = null,
                                            mergedIntoHistory = false,
                                            reason = StopReason.EXPLICIT_STOP,
                                            newlyWatched = false,
                                            liveTechnical = lastLiveTech,
                                        )
                                }
                                events.toList()
                            }.bind()

                    commitWorkingStateLocked(working)
                    stoppedEvents
                }
            }

        result.onRight { events ->
            for (event in events) {
                _sessionEvents.emit(event)
            }
        }
        return result
    }

    private fun snapshotWorkingStateLocked(): WorkingState =
        WorkingState(
            tracked = LinkedHashMap(tracked),
            liveTechByKey = LinkedHashMap(liveTechByKey),
            lastPersistedUserSeenMs = HashMap(lastPersistedUserSeenMs),
            pendingDisallowedKeys = LinkedHashSet(pendingDisallowedKeys),
            recovered = recovered,
        )

    private fun commitWorkingStateLocked(working: WorkingState) {
        tracked.clear()
        tracked.putAll(working.tracked)
        liveTechByKey.clear()
        liveTechByKey.putAll(working.liveTechByKey)
        lastPersistedUserSeenMs.clear()
        lastPersistedUserSeenMs.putAll(working.lastPersistedUserSeenMs)
        pendingDisallowedKeys.clear()
        pendingDisallowedKeys.addAll(working.pendingDisallowedKeys)
        recovered = working.recovered
        // Publish snapshot strictly before bumping sessionSetVersion so lock-free readers always observe matching state.
        publishedSnapshot.set(
            PublishedSnapshot(
                sessions = tracked.values.map { it.record },
                liveTechByKey = liveTechByKey.toMap(),
            ),
        )
        if (working.sessionSetChanged) {
            sessionSetVersion.incrementAndGet()
        }
    }

    /**
     * Fast path for high-frequency WebSocket progress updates: when every tracked session is present,
     * no session starts/stops/changes persisted fields, and neither user last-seen nor active-session
     * persistence throttle intervals have elapsed, update in-memory state and emit SSE without opening
     * a database write transaction.
     */
    private fun tryReconcileProgressOnlyLocked(
        serverId: String,
        snapshots: List<ActiveStreamSnapshot>,
        working: WorkingState,
    ): List<SessionEvent>? {
        val fastPathReady = working.recovered && working.pendingDisallowedKeys.isEmpty()
        if (!fastPathReady || activeSessionPersistThrottleMs <= 0L || snapshots.isEmpty()) {
            return null
        }
        if (snapshots.size != working.tracked.size) {
            return null
        }
        val nowMs = clock()
        val seenKeys = HashSet<ActiveSessionKey>(snapshots.size)
        val events = ArrayList<SessionEvent>(snapshots.size)
        val updatedEntries = ArrayList<Pair<ActiveSessionKey, Pair<TrackedSession, StreamTechnicalInfo>>>(snapshots.size)
        for (snapshot in snapshots) {
            if (snapshot.state == PlaybackState.STOPPED) return null
            val key = snapshotKey(serverId, snapshot)
            if (!seenKeys.add(key)) return null
            val prev = working.tracked[key] ?: return null
            val lastUserSeen = working.lastPersistedUserSeenMs[prev.record.userId]
            if (lastUserSeen == null || nowMs - lastUserSeen >= userLastSeenThrottleMs) {
                return null
            }
            val totalPausedMs = accumulatePauseDurationMs(prev, nowMs)
            val nextState = snapshot.state.name.lowercase()
            val updated =
                buildActiveSessionRecord(
                    serverId = serverId,
                    key = prev.record.key,
                    userId = prev.record.userId,
                    snapshot = snapshot,
                    startedAtMs = prev.record.startedAtMs,
                    lastSeenAtMs = nowMs,
                    pausedDurationSec = (totalPausedMs / MILLIS_PER_SECOND).toInt(),
                    pausedAtMs = resolvePausedAtMs(prev, nextState, nowMs),
                    fallbackDurationMs = prev.record.media.durationMs,
                )
            if (requiresActiveSessionPersist(prev, updated, nowMs)) {
                return null
            }
            val nextTracked =
                TrackedSession(
                    record = updated,
                    pausedDurationMs = totalPausedMs,
                    fromCrashRecovery = false,
                    peakStreamTech = moreConverted(prev.peakStreamTech, updated.streamTech),
                    lastPersistedAtMs = prev.lastPersistedAtMs,
                    lastFullReconcileAtMs = nowMs,
                )
            updatedEntries += key to (nextTracked to snapshot.technical)
            events +=
                SessionEvent.SessionUpdated(
                    serverId = serverId,
                    key = key,
                    timestampMs = nowMs,
                    session = updated,
                    previousState = prev.record.state,
                    previousStreamDecision = prev.record.streamTech.streamDecision,
                    streamDecisionChanged = prev.record.streamTech.streamDecision != updated.streamTech.streamDecision,
                    liveTechnical = snapshot.technical,
                )
        }
        for ((key, pair) in updatedEntries) {
            working.tracked[key] = pair.first
            working.liveTechByKey[key] = pair.second
        }
        return events
    }

    private fun requiresActiveSessionPersist(
        prev: TrackedSession,
        updated: ActiveSessionRecord,
        nowMs: Long,
    ): Boolean {
        if (activeSessionPersistThrottleMs <= 0L || prev.fromCrashRecovery) return true
        if (nowMs - prev.lastPersistedAtMs >= activeSessionPersistThrottleMs) return true
        return prev.record.state != updated.state ||
            prev.record.pausedDurationSec != updated.pausedDurationSec ||
            prev.record.pausedAtMs != updated.pausedAtMs ||
            prev.record.missedPolls != updated.missedPolls ||
            prev.record.streamTech != updated.streamTech ||
            prev.record.media != updated.media ||
            prev.record.player != updated.player
    }

    private suspend fun Raise<MiruError>.ensureRecovered(
        serverId: String,
        working: WorkingState,
        purgeDisallowed: Boolean,
    ) {
        if (!working.recovered) {
            val existing = activeSessionRepository.findByServer(serverId).bind()
            working.tracked.clear()
            working.liveTechByKey.clear()
            working.pendingDisallowedKeys.clear()
            for (record in existing) {
                if (!featurePolicy.isSessionMediaTypeAllowed(record.media.mediaType)) {
                    if (purgeDisallowed) {
                        activeSessionRepository.deleteByKey(record.key).bind()
                    } else {
                        working.pendingDisallowedKeys += record.key
                    }
                    continue
                }
                working.tracked[record.key] =
                    TrackedSession(
                        record = record,
                        pausedDurationMs = record.pausedDurationSec * MILLIS_PER_SECOND,
                        fromCrashRecovery = true,
                    )
            }
            working.recovered = true
            working.sessionSetChanged = true
        } else if (purgeDisallowed && working.pendingDisallowedKeys.isNotEmpty()) {
            for (key in working.pendingDisallowedKeys) {
                activeSessionRepository.deleteByKey(key).bind()
            }
            working.pendingDisallowedKeys.clear()
            working.sessionSetChanged = true
        }
    }

    private suspend fun Raise<MiruError>.handleNewSnapshot(
        serverId: String,
        key: ActiveSessionKey,
        snapshot: ActiveStreamSnapshot,
        nowMs: Long,
        working: WorkingState,
        pendingSessionUpserts: MutableMap<ActiveSessionKey, ActiveSessionRecord>,
    ): SessionEvent? {
        if (snapshot.state == PlaybackState.STOPPED) {
            return null
        }

        val userId = resolveUserId(serverId, snapshot.user, nowMs)
        working.lastPersistedUserSeenMs[userId] = nowMs
        val initialState = snapshot.state.name.lowercase()
        val record =
            buildActiveSessionRecord(
                serverId = serverId,
                key = key,
                userId = userId,
                snapshot = snapshot,
                startedAtMs = nowMs,
                lastSeenAtMs = nowMs,
                pausedDurationSec = 0,
                pausedAtMs = if (initialState == PAUSED_STATE) nowMs else null,
                fallbackDurationMs = 0L,
            )
        pendingSessionUpserts[key] = record
        working.tracked[key] =
            TrackedSession(
                record = record,
                pausedDurationMs = 0L,
                fromCrashRecovery = false,
                lastPersistedAtMs = nowMs,
                lastFullReconcileAtMs = nowMs,
            )
        working.liveTechByKey[key] = snapshot.technical
        working.sessionSetChanged = true

        return SessionEvent.SessionStarted(
            serverId = serverId,
            key = key,
            timestampMs = nowMs,
            session = record,
            liveTechnical = snapshot.technical,
        )
    }

    private suspend fun Raise<MiruError>.handleOngoingSnapshot(
        serverId: String,
        prev: TrackedSession,
        snapshot: ActiveStreamSnapshot,
        nowMs: Long,
        working: WorkingState,
        pendingSessionUpserts: MutableMap<ActiveSessionKey, ActiveSessionRecord>,
    ): SessionEvent? {
        val totalPausedMs = accumulatePauseDurationMs(prev, nowMs)

        if (snapshot.state == PlaybackState.STOPPED) {
            pendingSessionUpserts.remove(prev.record.key)
            val effectiveViewOffsetMs =
                if (snapshot.viewOffsetMs > 0L) snapshot.viewOffsetMs else prev.record.viewOffsetMs
            val stoppedRecord =
                prev.record.copy(
                    viewOffsetMs = effectiveViewOffsetMs,
                    state = STOPPED_STATE,
                    lastSeenAtMs = nowMs,
                    pausedDurationSec = (totalPausedMs / MILLIS_PER_SECOND).toInt(),
                    pausedAtMs = null,
                )
            return finalizeSession(
                serverId = serverId,
                record = stoppedRecord,
                pausedDurationMs = totalPausedMs,
                stoppedAtMs = nowMs,
                reason = StopReason.EXPLICIT_STOP,
                eventTimestampMs = nowMs,
                peakStreamTech = prev.peakStreamTech,
                working = working,
            )
        }

        val lastPersisted = working.lastPersistedUserSeenMs[prev.record.userId]
        if (lastPersisted == null || nowMs - lastPersisted >= userLastSeenThrottleMs) {
            userRepository.updateLastSeen(prev.record.userId, lastSeenAtMs = nowMs).bind()
            working.lastPersistedUserSeenMs[prev.record.userId] = nowMs
        }

        val nextState = snapshot.state.name.lowercase()
        val updated =
            buildActiveSessionRecord(
                serverId = serverId,
                key = prev.record.key,
                userId = prev.record.userId,
                snapshot = snapshot,
                startedAtMs = prev.record.startedAtMs,
                lastSeenAtMs = nowMs,
                pausedDurationSec = (totalPausedMs / MILLIS_PER_SECOND).toInt(),
                pausedAtMs = resolvePausedAtMs(prev, nextState, nowMs),
                fallbackDurationMs = prev.record.media.durationMs,
            )
        val shouldPersist = requiresActiveSessionPersist(prev, updated, nowMs)
        if (shouldPersist) {
            pendingSessionUpserts[prev.record.key] = updated
        }
        working.tracked[prev.record.key] =
            TrackedSession(
                record = updated,
                pausedDurationMs = totalPausedMs,
                fromCrashRecovery = false,
                peakStreamTech = moreConverted(prev.peakStreamTech, updated.streamTech),
                lastPersistedAtMs = if (shouldPersist) nowMs else prev.lastPersistedAtMs,
                lastFullReconcileAtMs = nowMs,
            )
        working.liveTechByKey[prev.record.key] = snapshot.technical

        return SessionEvent.SessionUpdated(
            serverId = serverId,
            key = prev.record.key,
            timestampMs = nowMs,
            session = updated,
            previousState = prev.record.state,
            previousStreamDecision = prev.record.streamTech.streamDecision,
            streamDecisionChanged = prev.record.streamTech.streamDecision != updated.streamTech.streamDecision,
            liveTechnical = snapshot.technical,
        )
    }

    @Suppress("LongParameterList")
    private suspend fun Raise<MiruError>.handleMissingSession(
        serverId: String,
        prev: TrackedSession,
        incomingSessionKeys: Set<String>,
        reportedStopped: Boolean,
        nowMs: Long,
        working: WorkingState,
        pendingSessionUpserts: MutableMap<ActiveSessionKey, ActiveSessionRecord>,
    ): SessionEvent? {
        if (prev.fromCrashRecovery) {
            return finalizeSession(
                serverId = serverId,
                record = prev.record,
                pausedDurationMs = prev.pausedDurationMs,
                stoppedAtMs = prev.record.lastSeenAtMs,
                reason = StopReason.CRASH_RECOVERY,
                eventTimestampMs = nowMs,
                peakStreamTech = prev.peakStreamTech,
                working = working,
            )
        }

        if (prev.record.sessionKey in incomingSessionKeys) {
            val totalPausedMs = accumulatePauseDurationMs(prev, nowMs)
            val finalizedRecord =
                prev.record.copy(
                    pausedDurationSec = (totalPausedMs / MILLIS_PER_SECOND).toInt(),
                )
            return finalizeSession(
                serverId = serverId,
                record = finalizedRecord,
                pausedDurationMs = totalPausedMs,
                stoppedAtMs = nowMs,
                reason = StopReason.VANISHED,
                eventTimestampMs = nowMs,
                peakStreamTech = prev.peakStreamTech,
                working = working,
            )
        }

        // Without a stop report the session may only be missing from this one response, so give it another poll.
        val nextMissedPolls = prev.record.missedPolls + 1
        if (reportedStopped || nextMissedPolls >= missedPollsThreshold) {
            return finalizeSession(
                serverId = serverId,
                record = prev.record,
                pausedDurationMs = prev.pausedDurationMs,
                stoppedAtMs = prev.record.lastSeenAtMs,
                reason = if (reportedStopped) StopReason.EXPLICIT_STOP else StopReason.VANISHED,
                eventTimestampMs = nowMs,
                peakStreamTech = prev.peakStreamTech,
                working = working,
            )
        }

        val updated = prev.record.copy(missedPolls = nextMissedPolls)
        pendingSessionUpserts[prev.record.key] = updated
        working.tracked[prev.record.key] = prev.copy(record = updated)
        return null
    }

    private data class FinalizationMetrics(
        val pausedSec: Int,
        val watchedSec: Int,
        val completionPercent: Double,
        val isWatched: Boolean,
    )

    private fun computeFinalizationMetrics(
        record: ActiveSessionRecord,
        pausedDurationMs: Long,
        stoppedAtMs: Long,
    ): FinalizationMetrics {
        val wallSec = ((stoppedAtMs - record.startedAtMs).coerceAtLeast(0L) / MILLIS_PER_SECOND).toInt()
        val pausedSec = (pausedDurationMs / MILLIS_PER_SECOND).toInt().coerceAtMost(wallSec)
        val rawWatchedSec = (wallSec - pausedSec).coerceAtLeast(0)
        val isTrack = MediaPlaybackSemantics.isTrack(record.media.mediaType)
        // On progress-less music servers (viewOffsetMs == 0), Subsonic retains nowPlaying through a
        // staleness grace window after track completion; cap wall-clock listen duration at track length.
        val watchedSec =
            if (isTrack && record.viewOffsetMs == 0L && record.media.durationMs > 0L) {
                val trackDurationSec = (record.media.durationMs / MILLIS_PER_SECOND).toInt().coerceAtLeast(1)
                rawWatchedSec.coerceAtMost(trackDurationSec)
            } else {
                rawWatchedSec
            }
        val effectiveViewOffsetMs =
            if (isTrack && record.media.durationMs > 0L) {
                maxOf(record.viewOffsetMs, watchedSec.toLong() * MILLIS_PER_SECOND).coerceAtMost(record.media.durationMs)
            } else {
                record.viewOffsetMs
            }
        val completionPercent =
            if (MediaPlaybackSemantics.supportsCompletionPercent(record.media.mediaType)) {
                calculateCompletionPercent(effectiveViewOffsetMs, record.media.durationMs)
            } else {
                0.0
            }
        val isWatched =
            if (MediaPlaybackSemantics.usesDurationThresholdForWatched(record.media.mediaType)) {
                watchedSec >= config.minPlayDurationSeconds
            } else {
                completionPercent >= config.watchedThresholdPercent.toDouble()
            }
        return FinalizationMetrics(
            pausedSec = pausedSec,
            watchedSec = watchedSec,
            completionPercent = completionPercent,
            isWatched = isWatched,
        )
    }

    @Suppress("LongParameterList")
    private suspend fun Raise<MiruError>.finalizeSession(
        serverId: String,
        record: ActiveSessionRecord,
        pausedDurationMs: Long,
        stoppedAtMs: Long,
        reason: StopReason,
        eventTimestampMs: Long,
        peakStreamTech: StreamTechRecord = record.streamTech,
        working: WorkingState,
    ): SessionEvent.SessionStopped? {
        val (pausedSec, watchedSec, completionPercent, isWatched) =
            computeFinalizationMetrics(record = record, pausedDurationMs = pausedDurationMs, stoppedAtMs = stoppedAtMs)

        if (!playbackHistoryRepository.claimsActiveSessionOnFinalize) {
            val claimed = activeSessionRepository.deleteByKey(record.key).bind()
            if (!claimed) {
                removeTrackedSession(record.key, working)
                logger.debug(
                    "Active session already finalized elsewhere {} {} {}",
                    kv("serverId", serverId),
                    kv("sessionKey", record.sessionKey),
                    kv("ratingKey", record.media.ratingKey),
                )
                return null
            }
        }

        val outcome =
            playbackHistoryRepository
                .finalizeActiveSession(
                    SessionFinalizationRequest(
                        session = record.copy(serverId = serverId),
                        watchedDurationSec = watchedSec,
                        pausedDurationSec = pausedSec,
                        completionPercent = completionPercent,
                        isWatched = isWatched,
                        peakStreamTech = peakStreamTech,
                        stoppedAtMs = stoppedAtMs,
                        minPlayDurationSeconds = config.minPlayDurationSeconds,
                        resumeMergeWindowSeconds = config.resumeMergeWindowSeconds,
                        watchedThresholdPercent = config.watchedThresholdPercent,
                    ),
                    historyIdGenerator = idGenerator,
                ).bind()

        val lastLiveTech = working.liveTechByKey[record.key]
        removeTrackedSession(record.key, working)

        if (outcome != SessionFinalizationOutcome.AlreadyFinalized && reason != StopReason.CRASH_RECOVERY) {
            val lastPersisted = working.lastPersistedUserSeenMs[record.userId] ?: Long.MIN_VALUE
            if (stoppedAtMs > lastPersisted) {
                userRepository.updateLastSeen(record.userId, lastSeenAtMs = stoppedAtMs).bind()
                working.lastPersistedUserSeenMs[record.userId] = stoppedAtMs
            }
        }

        return when (outcome) {
            SessionFinalizationOutcome.AlreadyFinalized -> {
                logger.debug(
                    "Active session already finalized elsewhere {} {} {}",
                    kv("serverId", serverId),
                    kv("sessionKey", record.sessionKey),
                    kv("ratingKey", record.media.ratingKey),
                )
                null
            }

            SessionFinalizationOutcome.BelowMinDuration -> {
                logger.debug(
                    "Not recording a play shorter than the minimum {} {} {} {}",
                    kv("serverId", serverId),
                    kv("watchedSec", watchedSec),
                    kv("minPlayDurationSec", config.minPlayDurationSeconds),
                    kv("completionPercent", completionPercent),
                )
                SessionEvent.SessionStopped(
                    serverId = serverId,
                    key = record.key,
                    timestampMs = eventTimestampMs,
                    session = record,
                    historyRecord = null,
                    mergedIntoHistory = false,
                    reason = reason,
                    newlyWatched = false,
                    liveTechnical = lastLiveTech,
                )
            }

            is SessionFinalizationOutcome.Merged ->
                SessionEvent.SessionStopped(
                    serverId = serverId,
                    key = record.key,
                    timestampMs = eventTimestampMs,
                    session = record,
                    historyRecord = outcome.record,
                    mergedIntoHistory = true,
                    reason = reason,
                    newlyWatched = !outcome.wasPreviouslyWatched && outcome.record.isWatched,
                    liveTechnical = lastLiveTech,
                )

            is SessionFinalizationOutcome.Inserted ->
                SessionEvent.SessionStopped(
                    serverId = serverId,
                    key = record.key,
                    timestampMs = eventTimestampMs,
                    session = record,
                    historyRecord = outcome.record,
                    mergedIntoHistory = false,
                    reason = reason,
                    newlyWatched = outcome.record.isWatched,
                    liveTechnical = lastLiveTech,
                )
        }
    }

    private fun removeTrackedSession(
        key: ActiveSessionKey,
        working: WorkingState,
    ) {
        working.tracked.remove(key)
        working.liveTechByKey.remove(key)
        working.sessionSetChanged = true
    }

    private suspend fun Raise<MiruError>.resolveUserId(
        serverId: String,
        user: StreamUser,
        nowMs: Long,
    ): String {
        val existing = userRepository.findByExternalId(serverId, user.externalId).bind()
        if (existing != null) {
            if (existing.isDeactivated) {
                // Someone who is streaming has access again; the next user sync would reactivate them anyway.
                userRepository.upsert(existing.copy(deactivatedAtMs = null, lastSeenAtMs = nowMs, updatedAtMs = nowMs)).bind()
            } else {
                userRepository.updateLastSeen(existing.id, lastSeenAtMs = nowMs).bind()
            }
            return existing.id
        }

        val isPlexLocalOwner =
            (serverType == null || serverType.equals("plex", ignoreCase = true)) &&
                user.externalId == LOCAL_OWNER_EXTERNAL_ID
        if (isPlexLocalOwner) {
            val matchedOwner = findFallbackLocalOwner(serverId = serverId, username = user.username).bind()
            if (matchedOwner != null) {
                userRepository.updateLastSeen(matchedOwner.id, lastSeenAtMs = nowMs).bind()
                return matchedOwner.id
            }
        }

        val created =
            userRepository
                .upsert(
                    UserRecord(
                        id = idGenerator(),
                        serverId = serverId,
                        externalUserId = user.externalId,
                        username = user.username,
                        displayName = user.username,
                        thumbUrl = user.thumbUrl,
                        isAdmin = isPlexLocalOwner,
                        lastSeenAtMs = nowMs,
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs,
                    ),
                ).bind()
        return created.id
    }

    private suspend fun findFallbackLocalOwner(
        serverId: String,
        username: String,
    ): Either<MiruError, UserRecord?> =
        userRepository.findByServer(serverId).map { users ->
            val candidates =
                users.filter { it.externalUserId != "0" && it.externalUserId != LOCAL_OWNER_EXTERNAL_ID }
            val normalizedName = username.trim()
            candidates.firstOrNull { candidate ->
                candidate.isAdmin &&
                    normalizedName.isNotEmpty() &&
                    (
                        candidate.username.equals(normalizedName, ignoreCase = true) ||
                            candidate.displayName?.equals(normalizedName, ignoreCase = true) == true
                    )
            }
                ?: candidates.singleOrNull { it.isAdmin }
                ?: if (normalizedName.isNotEmpty()) {
                    candidates.singleOrNull { it.username.equals(normalizedName, ignoreCase = true) }
                } else {
                    null
                }
        }

    private fun accumulatePauseDurationMs(
        prev: TrackedSession,
        nowMs: Long,
    ): Long =
        if (prev.record.state == PAUSED_STATE) {
            prev.pausedDurationMs + (nowMs - prev.record.lastSeenAtMs).coerceAtLeast(0L)
        } else {
            prev.pausedDurationMs
        }

    private fun resolvePausedAtMs(
        prev: TrackedSession,
        nextState: String,
        nowMs: Long,
    ): Long? =
        when {
            nextState != PAUSED_STATE -> null
            prev.record.state != PAUSED_STATE -> nowMs
            else -> prev.record.pausedAtMs ?: prev.record.lastSeenAtMs
        }

    private fun snapshotKey(
        serverId: String,
        snapshot: ActiveStreamSnapshot,
    ): ActiveSessionKey =
        ActiveSessionKey(
            serverId = serverId,
            sessionKey =
                snapshot.sessionKey
                    ?: snapshot.sessionId
                    ?: "${snapshot.media.ratingKey}:${snapshot.player.machineIdentifier}",
            ratingKey = snapshot.media.ratingKey,
        )

    @Suppress("LongParameterList")
    private fun buildActiveSessionRecord(
        serverId: String,
        key: ActiveSessionKey,
        userId: String,
        snapshot: ActiveStreamSnapshot,
        startedAtMs: Long,
        lastSeenAtMs: Long,
        pausedDurationSec: Int,
        pausedAtMs: Long?,
        fallbackDurationMs: Long,
    ): ActiveSessionRecord =
        ActiveSessionRecord(
            serverId = serverId,
            sessionKey = key.sessionKey,
            sessionId = snapshot.sessionId,
            userId = userId,
            media = snapshot.media.toMetadataRecord(fallbackDurationMs),
            viewOffsetMs = snapshot.viewOffsetMs,
            state = snapshot.state.name.lowercase(),
            streamTech = snapshot.technical.toStreamTechRecord(),
            player = snapshot.player.toPlayerRecord(),
            startedAtMs = startedAtMs,
            lastSeenAtMs = lastSeenAtMs,
            pausedDurationSec = pausedDurationSec,
            pausedAtMs = pausedAtMs,
            missedPolls = 0,
        )

    private fun StreamMedia.toMetadataRecord(fallbackDurationMs: Long): MediaMetadataRecord =
        MediaMetadataRecord(
            ratingKey = ratingKey,
            mediaType = mediaType.name.lowercase(),
            title = title,
            parentTitle = parentTitle,
            grandparentTitle = grandparentTitle,
            parentIndex = parentIndex,
            mediaIndex = index,
            year = year,
            thumbPath = thumbPath,
            librarySectionKey = librarySectionId,
            durationMs = durationMs?.takeIf { it > 0L } ?: fallbackDurationMs,
            providerGuid = providerGuid,
            grandparentProviderGuid = grandparentProviderGuid,
        )

    private fun StreamTechnicalInfo.toStreamTechRecord(): StreamTechRecord =
        StreamTechRecord(
            streamDecision = decision.name.lowercase(),
            videoDecision = videoDecision?.name?.lowercase(),
            audioDecision = audioDecision?.name?.lowercase(),
            hwTranscode = isHwTranscode,
            videoCodec = videoCodec,
            audioCodec = audioCodec,
            videoResolution = videoResolution,
            bandwidthKbps = bitrateKbps,
            transcodeVideoCodec = transcodeVideoCodec,
            transcodeAudioCodec = transcodeAudioCodec,
            container = container,
            transcodeContainer = transcodeContainer,
            subtitleDecision = subtitleDecision,
            subtitleCodec = subtitleCodec,
            transcodeVideoResolution = transcodeVideoResolution,
            audioChannels = audioChannels,
            transcodeAudioChannels = transcodeAudioChannels,
            hdrToneMapped = hdrToneMapped,
            serverTranscodeReasons = TranscodeCauseClassifier.serializeServerTranscodeReasons(serverTranscodeReasons),
        )

    private fun StreamPlayer.toPlayerRecord(): PlayerRecord =
        PlayerRecord(
            playerName = title ?: device ?: product,
            playerPlatform = platform,
            playerProduct = product,
            playerMachineId = machineIdentifier,
            ipAddress = address,
            location = location.name.lowercase(),
        )

    companion object {
        const val DEFAULT_MISSED_POLLS_THRESHOLD = 2
        const val DEFAULT_USER_LAST_SEEN_THROTTLE_MS = 60_000L
        const val DEFAULT_FAST_PATH_REVALIDATE_INTERVAL_MS = 60_000L
        private const val LOCAL_OWNER_EXTERNAL_ID = "1"
    }
}
