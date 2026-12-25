package app.hononeko.miru.session

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.LocalOwnerPolicy
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.adapter.ViewerIdentity
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.logging.kv
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.SessionFinalizationOutcome
import app.hononeko.miru.persistence.model.SessionFinalizationRequest
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.calculateCompletionPercent
import app.hononeko.miru.persistence.model.moreConvertedStreamTech
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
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
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private const val SESSION_EVENT_BUFFER_CAPACITY = 256
private const val DEFAULT_ACTIVE_SESSION_PERSIST_THROTTLE_MS = 10_000L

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
 *
 * All ongoing session updates (poll reconcile, progress-only fast path, crash-recovery resume, and
 * WebSocket `PlayingEvent` updates) share the single pure [computeOngoingSessionTransition] function,
 * and external I/O (`serverIdProvider`, user lookup/upsert pre-resolution, and section-key lookups
 * during exclusion discard) runs outside [mutex].
 */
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
    private val featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
    private val localOwnerPolicy: LocalOwnerPolicy? = null,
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
        val sessionKeys: Set<ActiveSessionKey> = sessions.mapTo(HashSet(sessions.size)) { it.key },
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
    private val recoveredFlag = AtomicBoolean(false)
    private val publishedSnapshot = AtomicReference(PublishedSnapshot(emptyList(), emptyMap(), emptySet()))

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
        either {
            val serverId = serverIdProvider().bind()
            mutex.withLock {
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
            recoveredFlag.set(false)
            publishedSnapshot.set(PublishedSnapshot(emptyList(), emptyMap(), emptySet()))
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
     * updates `viewOffsetMs` and `playing`/`buffering` state in-place using
     * [computeOngoingSessionTransition] without forcing an upstream `/status/sessions` fetch,
     * while still requiring a full revalidation every [fastPathRevalidateIntervalMs] and on session
     * starts, stops, item changes, or pause transitions.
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

                applyFastPathPlayingUpdateLocked(key, prev, event, nowMs)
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
            (previousState == SESSION_PLAYING_STATE && nextState == SESSION_BUFFERING_STATE) ||
            (previousState == SESSION_BUFFERING_STATE && nextState == SESSION_PLAYING_STATE)

    private suspend fun applyFastPathPlayingUpdateLocked(
        key: ActiveSessionKey,
        prev: TrackedSession,
        event: MediaServerEvent.PlayingEvent,
        nowMs: Long,
    ): SessionEvent.SessionUpdated? {
        val transition =
            computeOngoingSessionTransition(
                prev = prev,
                input =
                    OngoingSessionInput.PlayingEventUpdate(
                        event = event,
                        nowMs = nowMs,
                        liveTechnical = liveTechByKey[key],
                    ),
                activeSessionPersistThrottleMs = activeSessionPersistThrottleMs,
            )
        val shouldPersistSession = transition.shouldPersistSession
        val lastUserSeen = lastPersistedUserSeenMs[prev.record.userId]
        val shouldPersistUser = lastUserSeen == null || nowMs - lastUserSeen >= userLastSeenThrottleMs

        val working = snapshotWorkingStateLocked()
        if (shouldPersistSession || shouldPersistUser) {
            val persisted =
                transactionRunner.withTransaction("session_fast_progress") {
                    if (shouldPersistUser) {
                        userRepository.updateLastSeen(prev.record.userId, lastSeenAtMs = nowMs).map {}.bind()
                    }
                    if (shouldPersistSession) {
                        activeSessionRepository.upsert(transition.nextRecord).bind()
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

        working.tracked[key] = transition.nextTracked
        commitWorkingStateLocked(working)
        return transition.event
    }

    suspend fun reconcile(
        snapshots: List<ActiveStreamSnapshot>,
        trigger: ReconcileTrigger,
        stopped: Set<StoppedPlayback> = emptySet(),
    ): Either<MiruError, List<SessionEvent>> {
        val startNanos = System.nanoTime()
        val result =
            try {
                either {
                    // Resolve serverId and perform read-only lookups for new session users OUTSIDE
                    // mutex.withLock so upstream probes and lookups never stall concurrent reads or
                    // WS fast-path updates; all mutating user upserts/lastSeen writes execute inside
                    // transactionRunner.withTransaction("session_reconcile") with a single nowMs.
                    val serverId = serverIdProvider().bind()
                    val preLookedUpUsers = preLookupNewUsersOutsideLock(serverId, snapshots).bind()

                    mutex.withLock {
                        val hasNoPendingWork = recovered && tracked.isEmpty() && pendingDisallowedKeys.isEmpty()
                        if (hasNoPendingWork && snapshots.isEmpty()) {
                            return@withLock emptyList()
                        }
                        val working = snapshotWorkingStateLocked()
                        tryReconcileProgressOnlyLocked(serverId, snapshots, working)?.let { fastEvents ->
                            commitWorkingStateLocked(working)
                            return@withLock fastEvents
                        }
                        val events =
                            transactionRunner
                                .withTransaction("session_reconcile") {
                                    ensureRecovered(serverId, working, purgeDisallowed = true)
                                    val nowMs = clock()
                                    val events = mutableListOf<SessionEvent>()
                                    val pendingSessionUpserts = linkedMapOf<ActiveSessionKey, ActiveSessionRecord>()
                                    val resolvedUserIdsInPass = HashMap<String, String>()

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
                                                handleNewSnapshot(
                                                    serverId = serverId,
                                                    key = key,
                                                    snapshot = snapshot,
                                                    nowMs = nowMs,
                                                    working = working,
                                                    pendingSessionUpserts = pendingSessionUpserts,
                                                    preLookedUpUsers = preLookedUpUsers,
                                                    resolvedUserIdsInPass = resolvedUserIdsInPass,
                                                )
                                            } else {
                                                handleOngoingSnapshot(
                                                    serverId = serverId,
                                                    prev = existing,
                                                    snapshot = snapshot,
                                                    nowMs = nowMs,
                                                    working = working,
                                                    pendingSessionUpserts = pendingSessionUpserts,
                                                )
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
     * Performs read-only DB user lookups for incoming non-stopped snapshots not currently in
     * [publishedSnapshot] outside [mutex] so read I/O never stalls concurrent WS fast-path updates.
     *
     * Never writes to `users` and never samples [clock]: user creation, reactivation, and
     * `last_seen_at_ms` updates happen strictly inside `withTransaction("session_reconcile")`
     * using that pass's single `nowMs`.
     */
    private suspend fun preLookupNewUsersOutsideLock(
        serverId: String,
        snapshots: List<ActiveStreamSnapshot>,
    ): Either<MiruError, Map<String, UserRecord?>> =
        either {
            if (snapshots.isEmpty() || !recoveredFlag.get()) {
                return@either emptyMap()
            }
            val currentKeys = publishedSnapshot.get().sessionKeys
            val lookedUp = LinkedHashMap<String, UserRecord?>()
            for (snapshot in snapshots) {
                if (snapshot.state == PlaybackState.STOPPED) continue
                val key = snapshotKey(serverId, snapshot)
                if (key in currentKeys) continue
                val externalId = snapshot.viewer.storageExternalId
                if (externalId in lookedUp) continue
                lookedUp[externalId] = userRepository.findByExternalId(serverId, externalId).bind()
            }
            lookedUp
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
                                        persistedRecord to (persistedRecord.pausedDurationSec * SESSION_MILLIS_PER_SECOND)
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
                                        activeSessionRepository.deleteByKey(key).map {}.bind()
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
     *
     * Candidate discovery and missing section-key lookups ([resolveSectionKey]) execute completely
     * outside [mutex] so upstream HTTP calls never stall live session reconciliation.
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
            either {
                val resolvedSectionByRatingKey = HashMap<String, String?>()
                var candidatesOutsideLock = collectDiscardCandidatesOutsideLock(serverId).bind()
                resolveMissingSectionKeys(candidatesOutsideLock.values, resolvedSectionByRatingKey, resolveSectionKey)

                var remainingPasses = MAX_DISCARD_SECTION_RESOLVE_PASSES
                var stoppedEvents: List<SessionEvent.SessionStopped> = emptyList()

                while (true) {
                    val unresolvedRatingKeys = LinkedHashSet<String>()
                    var completed = false
                    mutex.withLock {
                        val working = snapshotWorkingStateLocked()
                        val candidateRecords = linkedMapOf<ActiveSessionKey, ActiveSessionRecord>()
                        candidateRecords.putAll(candidatesOutsideLock)
                        for ((key, entry) in working.tracked) {
                            if (key.serverId == serverId) {
                                candidateRecords[key] = entry.record
                            }
                        }

                        if (remainingPasses > 0) {
                            for (record in candidateRecords.values) {
                                val direct = record.media.librarySectionKey?.trim()?.takeIf { it.isNotEmpty() }
                                if (direct == null && record.media.ratingKey !in resolvedSectionByRatingKey) {
                                    unresolvedRatingKeys += record.media.ratingKey
                                }
                            }
                            if (unresolvedRatingKeys.isNotEmpty()) {
                                return@withLock
                            }
                        }

                        val matchingTargets = linkedMapOf<ActiveSessionKey, ActiveSessionRecord>()
                        for ((key, record) in candidateRecords) {
                            val sectionKey =
                                record.media.librarySectionKey?.trim()?.takeIf { it.isNotEmpty() }
                                    ?: resolvedSectionByRatingKey[record.media.ratingKey]
                            if (sectionKey != null && sectionKey in normalizedExcluded) {
                                matchingTargets[key] = record
                            }
                        }
                        if (matchingTargets.isEmpty()) {
                            completed = true
                            return@withLock
                        }

                        val nowMs = clock()
                        stoppedEvents =
                            transactionRunner
                                .withTransaction("session_discard_excluded") {
                                    val events = mutableListOf<SessionEvent.SessionStopped>()
                                    for ((key, record) in matchingTargets) {
                                        val wasTracked = working.tracked.containsKey(key)
                                        val deletedFromDb = activeSessionRepository.deleteByKey(key).bind()
                                        if (!wasTracked && !deletedFromDb) {
                                            continue
                                        }
                                        val lastLiveTech = working.liveTechByKey[key]
                                        if (wasTracked) {
                                            removeTrackedSession(key, working)
                                        } else {
                                            working.pendingDisallowedKeys.remove(key)
                                        }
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

                        if (stoppedEvents.isNotEmpty()) {
                            commitWorkingStateLocked(working)
                        }
                        completed = true
                    }

                    if (completed) break
                    remainingPasses--
                    for (ratingKey in unresolvedRatingKeys) {
                        if (ratingKey !in resolvedSectionByRatingKey) {
                            resolvedSectionByRatingKey[ratingKey] =
                                resolveSectionKey(ratingKey)?.trim()?.takeIf { it.isNotEmpty() }
                        }
                    }
                    candidatesOutsideLock = collectDiscardCandidatesOutsideLock(serverId).bind()
                    resolveMissingSectionKeys(candidatesOutsideLock.values, resolvedSectionByRatingKey, resolveSectionKey)
                }

                stoppedEvents
            }

        result.onRight { events ->
            for (event in events) {
                _sessionEvents.emit(event)
            }
        }
        return result
    }

    private suspend fun collectDiscardCandidatesOutsideLock(
        serverId: String,
    ): Either<MiruError, Map<ActiveSessionKey, ActiveSessionRecord>> =
        either {
            val persisted = activeSessionRepository.findByServer(serverId).bind()
            val candidates = linkedMapOf<ActiveSessionKey, ActiveSessionRecord>()
            for (record in persisted) {
                candidates[record.key] = record
            }
            for (record in publishedSnapshot.get().sessions) {
                if (record.serverId == serverId) {
                    candidates[record.key] = record
                }
            }
            candidates
        }

    private suspend fun resolveMissingSectionKeys(
        records: Collection<ActiveSessionRecord>,
        resolvedSectionByRatingKey: MutableMap<String, String?>,
        resolveSectionKey: suspend (ratingKey: String) -> String?,
    ) {
        for (record in records) {
            val direct = record.media.librarySectionKey?.trim()?.takeIf { it.isNotEmpty() }
            if (direct == null && record.media.ratingKey !in resolvedSectionByRatingKey) {
                resolvedSectionByRatingKey[record.media.ratingKey] =
                    resolveSectionKey(record.media.ratingKey)?.trim()?.takeIf { it.isNotEmpty() }
            }
        }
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
        recoveredFlag.set(working.recovered)
        // Publish snapshot strictly before bumping sessionSetVersion so lock-free readers always observe matching state.
        val sessions = tracked.values.map { it.record }
        publishedSnapshot.set(
            PublishedSnapshot(
                sessions = sessions,
                liveTechByKey = liveTechByKey.toMap(),
                sessionKeys = tracked.keys.toHashSet(),
            ),
        )
        if (working.sessionSetChanged) {
            sessionSetVersion.incrementAndGet()
        }
    }

    /**
     * Fast path for high-frequency WebSocket progress updates: when every tracked session is present,
     * no session starts/stops/changes persisted fields, and neither user last-seen nor active-session
     * persistence throttle intervals have elapsed, update in-memory state via the unified
     * [computeOngoingSessionTransition] and emit SSE without opening a database write transaction.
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
        val transitions = ArrayList<Pair<ActiveSessionKey, OngoingSessionTransition>>(snapshots.size)
        for (snapshot in snapshots) {
            if (snapshot.state == PlaybackState.STOPPED) return null
            val key = snapshotKey(serverId, snapshot)
            if (!seenKeys.add(key)) return null
            val prev = working.tracked[key] ?: return null
            val lastUserSeen = working.lastPersistedUserSeenMs[prev.record.userId]
            if (lastUserSeen == null || nowMs - lastUserSeen >= userLastSeenThrottleMs) {
                return null
            }
            val transition =
                computeOngoingSessionTransition(
                    prev = prev,
                    input = OngoingSessionInput.SnapshotUpdate(snapshot = snapshot, nowMs = nowMs),
                    activeSessionPersistThrottleMs = activeSessionPersistThrottleMs,
                )
            if (transition.shouldPersistSession) {
                return null
            }
            transitions += key to transition
            events += transition.event
        }
        for ((key, transition) in transitions) {
            working.tracked[key] = transition.nextTracked
            transition.nextLiveTechnical?.let { working.liveTechByKey[key] = it }
        }
        return events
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
                        activeSessionRepository.deleteByKey(record.key).map {}.bind()
                    } else {
                        working.pendingDisallowedKeys += record.key
                    }
                    continue
                }
                working.tracked[record.key] =
                    TrackedSession(
                        record = record,
                        pausedDurationMs = record.pausedDurationSec * SESSION_MILLIS_PER_SECOND,
                        fromCrashRecovery = true,
                    )
            }
            working.recovered = true
            working.sessionSetChanged = true
        } else if (purgeDisallowed && working.pendingDisallowedKeys.isNotEmpty()) {
            for (key in working.pendingDisallowedKeys) {
                activeSessionRepository.deleteByKey(key).map {}.bind()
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
        preLookedUpUsers: Map<String, UserRecord?>,
        resolvedUserIdsInPass: MutableMap<String, String>,
    ): SessionEvent? {
        if (snapshot.state == PlaybackState.STOPPED) {
            return null
        }

        val externalId = snapshot.viewer.storageExternalId
        val userId =
            resolvedUserIdsInPass[externalId]
                ?: resolveNewSessionUserInTx(
                    serverId = serverId,
                    user = snapshot.user,
                    preLookedUp = preLookedUpUsers[externalId],
                    nowMs = nowMs,
                ).also { resolvedId ->
                    resolvedUserIdsInPass[externalId] = resolvedId
                    working.lastPersistedUserSeenMs[resolvedId] = nowMs
                }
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
                pausedAtMs = if (initialState == SESSION_PAUSED_STATE) nowMs else null,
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
                    state = SESSION_STOPPED_STATE,
                    lastSeenAtMs = nowMs,
                    pausedDurationSec = (totalPausedMs / SESSION_MILLIS_PER_SECOND).toInt(),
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
            userRepository.updateLastSeen(prev.record.userId, lastSeenAtMs = nowMs).map {}.bind()
            working.lastPersistedUserSeenMs[prev.record.userId] = nowMs
        }

        val transition =
            computeOngoingSessionTransition(
                prev = prev,
                input = OngoingSessionInput.SnapshotUpdate(snapshot = snapshot, nowMs = nowMs),
                activeSessionPersistThrottleMs = activeSessionPersistThrottleMs,
            )
        if (transition.shouldPersistSession) {
            pendingSessionUpserts[prev.record.key] = transition.nextRecord
        }
        working.tracked[prev.record.key] = transition.nextTracked
        transition.nextLiveTechnical?.let { working.liveTechByKey[prev.record.key] = it }
        return transition.event
    }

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
                    pausedDurationSec = (totalPausedMs / SESSION_MILLIS_PER_SECOND).toInt(),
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
        val wallSec = ((stoppedAtMs - record.startedAtMs).coerceAtLeast(0L) / SESSION_MILLIS_PER_SECOND).toInt()
        val pausedSec = (pausedDurationMs / SESSION_MILLIS_PER_SECOND).toInt().coerceAtMost(wallSec)
        val rawWatchedSec = (wallSec - pausedSec).coerceAtLeast(0)
        val isTrack = MediaPlaybackSemantics.isTrack(record.media.mediaType)
        // On progress-less music servers (viewOffsetMs == 0), Subsonic retains nowPlaying through a
        // staleness grace window after track completion; cap wall-clock listen duration at track length.
        val watchedSec =
            if (isTrack && record.viewOffsetMs == 0L && record.media.durationMs > 0L) {
                val trackDurationSec = (record.media.durationMs / SESSION_MILLIS_PER_SECOND).toInt().coerceAtLeast(1)
                rawWatchedSec.coerceAtMost(trackDurationSec)
            } else {
                rawWatchedSec
            }
        val effectiveViewOffsetMs =
            if (isTrack && record.media.durationMs > 0L) {
                maxOf(record.viewOffsetMs, watchedSec.toLong() * SESSION_MILLIS_PER_SECOND).coerceAtMost(record.media.durationMs)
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
                userRepository.updateLastSeen(record.userId, lastSeenAtMs = stoppedAtMs).map {}.bind()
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

    private suspend fun Raise<MiruError>.resolveNewSessionUserInTx(
        serverId: String,
        user: StreamUser,
        preLookedUp: UserRecord?,
        nowMs: Long,
    ): String {
        if (preLookedUp != null) {
            if (preLookedUp.isDeactivated) {
                userRepository.upsert(preLookedUp.copy(deactivatedAtMs = null, lastSeenAtMs = nowMs, updatedAtMs = nowMs)).map {}.bind()
                return preLookedUp.id
            }
            if (userRepository.updateLastSeen(preLookedUp.id, lastSeenAtMs = nowMs).bind()) {
                return preLookedUp.id
            }
        }
        return resolveUserId(serverId, user, nowMs)
    }

    private suspend fun Raise<MiruError>.resolveUserId(
        serverId: String,
        user: StreamUser,
        nowMs: Long,
    ): String {
        val identity = user.identity
        val storageExternalId = identity.storageExternalId
        val existing = userRepository.findByExternalId(serverId, storageExternalId).bind()
        if (existing != null) {
            if (existing.isDeactivated) {
                // Someone who is streaming has access again; the next user sync would reactivate them anyway.
                userRepository.upsert(existing.copy(deactivatedAtMs = null, lastSeenAtMs = nowMs, updatedAtMs = nowMs)).map {}.bind()
            } else {
                userRepository.updateLastSeen(existing.id, lastSeenAtMs = nowMs).map {}.bind()
            }
            return existing.id
        }

        return when (identity) {
            is ViewerIdentity.Authenticated -> {
                val policy = localOwnerPolicy
                val isLocalOwnerPlaceholder = policy != null && policy.isPlaceholder(identity.externalUserId)
                if (isLocalOwnerPlaceholder) {
                    val existingUsers = userRepository.findByServer(serverId).bind()
                    val matchedOwner = policy.findFallbackOwner(existingUsers, identity.username)
                    if (matchedOwner != null) {
                        userRepository.updateLastSeen(matchedOwner.id, lastSeenAtMs = nowMs).map {}.bind()
                        return matchedOwner.id
                    }
                }
                userRepository
                    .upsert(
                        UserRecord(
                            id = idGenerator(),
                            serverId = serverId,
                            externalUserId = identity.storageExternalId,
                            username = identity.username,
                            displayName = identity.username,
                            thumbUrl = identity.thumbUrl,
                            isAdmin = isLocalOwnerPlaceholder,
                            lastSeenAtMs = nowMs,
                            createdAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                    ).bind()
                    .id
            }

            is ViewerIdentity.AnonymousClient -> {
                // Persist a bounded non-admin client-app row to satisfy NOT NULL user_id FK constraints
                // without applying authenticated owner heuristics or treating anonymous clients as admins.
                userRepository
                    .upsert(
                        UserRecord(
                            id = idGenerator(),
                            serverId = serverId,
                            externalUserId = identity.storageExternalId,
                            username = identity.displayLabel,
                            displayName = identity.displayLabel,
                            thumbUrl = null,
                            isAdmin = false,
                            lastSeenAtMs = nowMs,
                            createdAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                    ).bind()
                    .id
            }
        }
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

    companion object {
        const val DEFAULT_MISSED_POLLS_THRESHOLD = 2
        const val DEFAULT_USER_LAST_SEEN_THROTTLE_MS = 60_000L
        const val DEFAULT_FAST_PATH_REVALIDATE_INTERVAL_MS = 60_000L
        private const val MAX_DISCARD_SECTION_RESOLVE_PASSES = 3
    }
}
