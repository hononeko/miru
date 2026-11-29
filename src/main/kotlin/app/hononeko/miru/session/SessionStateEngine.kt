package app.hononeko.miru.session

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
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

private const val MILLIS_PER_SECOND = 1_000L
private const val PERCENT_SCALE = 100.0
private const val SESSION_EVENT_BUFFER_CAPACITY = 256
private val PAUSED_STATE = PlaybackState.PAUSED.name.lowercase()
private val STOPPED_STATE = PlaybackState.STOPPED.name.lowercase()

private val CONVERSION_RANK = mapOf("direct_play" to 0, "direct_stream" to 1, "transcode" to 2)

/**
 * Stream details for a history row merged from two segments: the more converted segment's, so a transcode
 * in one segment (e.g. burned-in subtitles) is not erased by a later direct-play resume. Ties go to [later].
 */
internal fun moreConverted(
    earlier: StreamTechRecord,
    later: StreamTechRecord,
): StreamTechRecord {
    val earlierRank = CONVERSION_RANK[earlier.streamDecision.lowercase()] ?: 0
    val laterRank = CONVERSION_RANK[later.streamDecision.lowercase()] ?: 0
    return if (earlierRank > laterRank) earlier else later
}

/**
 * Reconciles active stream snapshots into persisted `active_sessions` and finalized `playback_history` records.
 */
class SessionStateEngine(
    private val serverIdProvider: suspend () -> Either<MiruError, String>,
    private val userRepository: UserRepository,
    private val activeSessionRepository: ActiveSessionRepository,
    private val playbackHistoryRepository: PlaybackHistoryRepository,
    private val config: SessionConfig = SessionConfig(),
    private val missedPollsThreshold: Int = DEFAULT_MISSED_POLLS_THRESHOLD,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
) : ActiveSessionsSink {
    init {
        require(missedPollsThreshold >= 1) { "missedPollsThreshold must be >= 1" }
    }

    private data class TrackedSession(
        val record: ActiveSessionRecord,
        val pausedDurationMs: Long = record.pausedDurationSec * MILLIS_PER_SECOND,
        val fromCrashRecovery: Boolean = false,
        val peakStreamTech: StreamTechRecord = record.streamTech,
    )

    private data class MergedHistoryResult(
        val record: PlaybackHistoryRecord,
        val wasPreviouslyWatched: Boolean,
    )

    private val logger = LoggerFactory.getLogger(SessionStateEngine::class.java)
    private val mutex = Mutex()
    private val tracked = linkedMapOf<ActiveSessionKey, TrackedSession>()
    private val liveTechByKey = linkedMapOf<ActiveSessionKey, StreamTechnicalInfo>()
    private var recovered = false

    // Bumped under the mutex after every change to which sessions exist, so a reader can tell whether the sessions
    // it read here and the rows it read from `active_sessions` describe the same moment.
    private val sessionSetVersion = AtomicLong()

    private val _sessionEvents =
        MutableSharedFlow<SessionEvent>(
            extraBufferCapacity = SESSION_EVENT_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val sessionEvents: SharedFlow<SessionEvent> = _sessionEvents.asSharedFlow()

    suspend fun currentSessions(): List<ActiveSessionRecord> =
        mutex.withLock {
            tracked.values.map { it.record }
        }

    /** Changes whenever a session starts, ends, or is restored from `active_sessions`; never on a plain update. */
    fun sessionSetVersion(): Long = sessionSetVersion.get()

    suspend fun currentLiveTechnical(): Map<ActiveSessionKey, StreamTechnicalInfo> =
        mutex.withLock {
            liveTechByKey.toMap()
        }

    suspend fun recoverFromPersistence(): Either<MiruError, Unit> =
        mutex.withLock {
            either {
                ensureRecoveredLocked()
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

    suspend fun reconcile(
        snapshots: List<ActiveStreamSnapshot>,
        trigger: ReconcileTrigger,
        stopped: Set<StoppedPlayback> = emptySet(),
    ): Either<MiruError, List<SessionEvent>> {
        val result =
            mutex.withLock {
                either {
                    val serverId = ensureRecoveredLocked()
                    val nowMs = clock()
                    val events = mutableListOf<SessionEvent>()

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
                        val existing = tracked[key]
                        val event =
                            if (existing == null) {
                                handleNewSnapshot(serverId, key, snapshot, nowMs)
                            } else {
                                handleOngoingSnapshot(serverId, existing, snapshot, nowMs)
                            }
                        if (event != null) {
                            events += event
                        }
                    }

                    for ((key, prev) in tracked.entries.toList()) {
                        if (key in incomingKeys) continue
                        val reportedStopped = stopped.any { it.matches(key.sessionKey, key.ratingKey) }
                        val event = handleMissingSession(serverId, prev, incomingSessionKeys, reportedStopped, nowMs)
                        if (event != null) {
                            events += event
                        }
                    }

                    logger.debug(
                        "Reconciled session state {} {} {} {}",
                        kv("trigger", trigger.name),
                        kv("snapshots", snapshots.size),
                        kv("active", tracked.size),
                        kv("events", events.size),
                    )
                    events.toList()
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
     * Closes all live and persisted active sessions for [serverId] using normal stop semantics
     * (writing plays meeting [SessionConfig.minPlayDurationSeconds] to history, deleting rows from
     * `active_sessions`, and emitting [SessionEvent.SessionStopped] events).
     */
    suspend fun closeAllSessionsForServer(serverId: String): Either<MiruError, List<SessionEvent.SessionStopped>> {
        val result =
            mutex.withLock {
                either {
                    val nowMs = clock()
                    val persisted = activeSessionRepository.findByServer(serverId).bind()
                    val targets = linkedMapOf<ActiveSessionKey, Pair<ActiveSessionRecord, Long>>()
                    for (persistedRecord in persisted) {
                        targets[persistedRecord.key] =
                            persistedRecord to (persistedRecord.pausedDurationSec * MILLIS_PER_SECOND)
                    }
                    for ((key, entry) in tracked) {
                        if (key.serverId == serverId) {
                            targets[key] = entry.record to accumulatePauseDurationMs(entry, nowMs)
                        }
                    }

                    val stoppedEvents = mutableListOf<SessionEvent.SessionStopped>()
                    for ((key, target) in targets) {
                        val (record, pausedDurationMs) = target
                        val peakTech = tracked[key]?.peakStreamTech ?: record.streamTech
                        stoppedEvents +=
                            finalizeSession(
                                serverId = serverId,
                                record = record,
                                pausedDurationMs = pausedDurationMs,
                                stoppedAtMs = nowMs,
                                reason = StopReason.EXPLICIT_STOP,
                                eventTimestampMs = nowMs,
                                peakStreamTech = peakTech,
                            )
                    }
                    if (tracked.keys.none { it.serverId == serverId }) {
                        recovered = false
                    }
                    stoppedEvents.toList()
                }
            }

        result.onRight { events ->
            for (event in events) {
                _sessionEvents.emit(event)
            }
        }
        return result
    }

    private suspend fun Raise<MiruError>.ensureRecoveredLocked(): String {
        val serverId = serverIdProvider().bind()
        if (!recovered) {
            val existing = activeSessionRepository.findByServer(serverId).bind()
            tracked.clear()
            liveTechByKey.clear()
            for (record in existing) {
                tracked[record.key] =
                    TrackedSession(
                        record = record,
                        pausedDurationMs = record.pausedDurationSec * MILLIS_PER_SECOND,
                        fromCrashRecovery = true,
                    )
            }
            recovered = true
            sessionSetVersion.incrementAndGet()
        }
        return serverId
    }

    private suspend fun Raise<MiruError>.handleNewSnapshot(
        serverId: String,
        key: ActiveSessionKey,
        snapshot: ActiveStreamSnapshot,
        nowMs: Long,
    ): SessionEvent? {
        if (snapshot.state == PlaybackState.STOPPED) {
            return null
        }

        val userId = resolveUserId(serverId, snapshot.user, nowMs)
        val record =
            buildActiveSessionRecord(
                serverId = serverId,
                key = key,
                userId = userId,
                snapshot = snapshot,
                startedAtMs = nowMs,
                lastSeenAtMs = nowMs,
                pausedDurationSec = 0,
                fallbackDurationMs = 0L,
            )
        activeSessionRepository.upsert(record).bind()
        tracked[key] = TrackedSession(record = record, pausedDurationMs = 0L, fromCrashRecovery = false)
        liveTechByKey[key] = snapshot.technical
        sessionSetVersion.incrementAndGet()

        return SessionEvent.SessionStarted(
            serverId = serverId,
            key = key,
            timestampMs = nowMs,
            session = record,
        )
    }

    private suspend fun Raise<MiruError>.handleOngoingSnapshot(
        serverId: String,
        prev: TrackedSession,
        snapshot: ActiveStreamSnapshot,
        nowMs: Long,
    ): SessionEvent {
        val totalPausedMs = accumulatePauseDurationMs(prev, nowMs)

        if (snapshot.state == PlaybackState.STOPPED) {
            val effectiveViewOffsetMs =
                if (snapshot.viewOffsetMs > 0L) snapshot.viewOffsetMs else prev.record.viewOffsetMs
            val stoppedRecord =
                prev.record.copy(
                    viewOffsetMs = effectiveViewOffsetMs,
                    state = STOPPED_STATE,
                    lastSeenAtMs = nowMs,
                    pausedDurationSec = (totalPausedMs / MILLIS_PER_SECOND).toInt(),
                )
            return finalizeSession(
                serverId = serverId,
                record = stoppedRecord,
                pausedDurationMs = totalPausedMs,
                stoppedAtMs = nowMs,
                reason = StopReason.EXPLICIT_STOP,
                eventTimestampMs = nowMs,
                peakStreamTech = prev.peakStreamTech,
            )
        }

        userRepository.updateLastSeen(prev.record.userId, lastSeenAtMs = nowMs).bind()

        val updated =
            buildActiveSessionRecord(
                serverId = serverId,
                key = prev.record.key,
                userId = prev.record.userId,
                snapshot = snapshot,
                startedAtMs = prev.record.startedAtMs,
                lastSeenAtMs = nowMs,
                pausedDurationSec = (totalPausedMs / MILLIS_PER_SECOND).toInt(),
                fallbackDurationMs = prev.record.media.durationMs,
            )
        activeSessionRepository.upsert(updated).bind()
        tracked[prev.record.key] =
            TrackedSession(
                record = updated,
                pausedDurationMs = totalPausedMs,
                fromCrashRecovery = false,
                peakStreamTech = moreConverted(prev.peakStreamTech, updated.streamTech),
            )
        liveTechByKey[prev.record.key] = snapshot.technical

        return SessionEvent.SessionUpdated(
            serverId = serverId,
            key = prev.record.key,
            timestampMs = nowMs,
            session = updated,
            previousState = prev.record.state,
            previousStreamDecision = prev.record.streamTech.streamDecision,
            streamDecisionChanged = prev.record.streamTech.streamDecision != updated.streamTech.streamDecision,
        )
    }

    private suspend fun Raise<MiruError>.handleMissingSession(
        serverId: String,
        prev: TrackedSession,
        incomingSessionKeys: Set<String>,
        reportedStopped: Boolean,
        nowMs: Long,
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
            )
        }

        val updated = prev.record.copy(missedPolls = nextMissedPolls)
        activeSessionRepository.upsert(updated).bind()
        tracked[prev.record.key] = prev.copy(record = updated)
        return null
    }

    private suspend fun Raise<MiruError>.finalizeSession(
        serverId: String,
        record: ActiveSessionRecord,
        pausedDurationMs: Long,
        stoppedAtMs: Long,
        reason: StopReason,
        eventTimestampMs: Long,
        peakStreamTech: StreamTechRecord = record.streamTech,
    ): SessionEvent.SessionStopped {
        activeSessionRepository.deleteByKey(record.key).bind()
        tracked.remove(record.key)
        liveTechByKey.remove(record.key)
        sessionSetVersion.incrementAndGet()

        val wallSec = ((stoppedAtMs - record.startedAtMs).coerceAtLeast(0L) / MILLIS_PER_SECOND).toInt()
        val pausedSec = (pausedDurationMs / MILLIS_PER_SECOND).toInt().coerceAtMost(wallSec)
        val watchedSec = (wallSec - pausedSec).coerceAtLeast(0)
        val completionPercent = calculateCompletionPercent(record.viewOffsetMs, record.media.durationMs)
        val isWatched = completionPercent >= config.watchedThresholdPercent.toDouble()

        val mergedResult =
            tryMergeIntoHistory(
                serverId = serverId,
                record = record,
                watchedSec = watchedSec,
                pausedSec = pausedSec,
                stoppedAtMs = stoppedAtMs,
                peakStreamTech = peakStreamTech,
            )
        if (mergedResult != null) {
            return SessionEvent.SessionStopped(
                serverId = serverId,
                key = record.key,
                timestampMs = eventTimestampMs,
                session = record,
                historyRecord = mergedResult.record,
                mergedIntoHistory = true,
                reason = reason,
                newlyWatched = !mergedResult.wasPreviouslyWatched && mergedResult.record.isWatched,
            )
        }

        if (watchedSec < config.minPlayDurationSeconds) {
            logger.debug(
                "Not recording a play shorter than the minimum {} {} {} {}",
                kv("serverId", serverId),
                kv("watchedSec", watchedSec),
                kv("minPlayDurationSec", config.minPlayDurationSeconds),
                kv("completionPercent", completionPercent),
            )
            return SessionEvent.SessionStopped(
                serverId = serverId,
                key = record.key,
                timestampMs = eventTimestampMs,
                session = record,
                historyRecord = null,
                mergedIntoHistory = false,
                reason = reason,
                newlyWatched = false,
            )
        }

        val historyRecord =
            PlaybackHistoryRecord(
                id = idGenerator(),
                serverId = serverId,
                userId = record.userId,
                externalImportKey = null,
                media = record.media,
                viewOffsetMs = record.viewOffsetMs,
                watchedDurationSec = watchedSec,
                pausedDurationSec = pausedSec,
                completionPercent = completionPercent,
                isWatched = isWatched,
                streamTech = peakStreamTech,
                player = record.player,
                startedAtMs = record.startedAtMs,
                stoppedAtMs = stoppedAtMs,
            )
        playbackHistoryRepository.insert(historyRecord).bind()

        return SessionEvent.SessionStopped(
            serverId = serverId,
            key = record.key,
            timestampMs = eventTimestampMs,
            session = record,
            historyRecord = historyRecord,
            mergedIntoHistory = false,
            reason = reason,
            newlyWatched = historyRecord.isWatched,
        )
    }

    private suspend fun Raise<MiruError>.tryMergeIntoHistory(
        serverId: String,
        record: ActiveSessionRecord,
        watchedSec: Int,
        pausedSec: Int,
        stoppedAtMs: Long,
        peakStreamTech: StreamTechRecord = record.streamTech,
    ): MergedHistoryResult? {
        if (config.resumeMergeWindowSeconds <= 0) {
            return null
        }

        val minStoppedAtMs = record.startedAtMs - config.resumeMergeWindowSeconds * MILLIS_PER_SECOND
        val candidate =
            playbackHistoryRepository
                .findLatestMergeCandidate(
                    serverId = serverId,
                    userId = record.userId,
                    ratingKey = record.media.ratingKey,
                    minStoppedAtMs = minStoppedAtMs,
                    playerMachineId = record.player.playerMachineId,
                ).bind()
                ?: return null

        val matchesWindowAndPlayer =
            candidate.stoppedAtMs <= record.startedAtMs &&
                candidate.player.playerMachineId == record.player.playerMachineId
        if (!matchesWindowAndPlayer) {
            return null
        }

        val mergedViewOffsetMs =
            if (record.viewOffsetMs > 0L) {
                maxOf(candidate.viewOffsetMs, record.viewOffsetMs)
            } else {
                candidate.viewOffsetMs
            }
        val mergedMedia = if (record.media.durationMs > 0L) record.media else candidate.media
        val mergedCompletion =
            if (mergedMedia.durationMs > 0L) {
                calculateCompletionPercent(mergedViewOffsetMs, mergedMedia.durationMs)
            } else {
                candidate.completionPercent
            }
        val wasPreviouslyWatched = candidate.isWatched
        val merged =
            candidate.copy(
                media = mergedMedia,
                viewOffsetMs = mergedViewOffsetMs,
                watchedDurationSec = candidate.watchedDurationSec + watchedSec,
                pausedDurationSec = candidate.pausedDurationSec + pausedSec,
                completionPercent = mergedCompletion,
                isWatched = wasPreviouslyWatched || mergedCompletion >= config.watchedThresholdPercent.toDouble(),
                streamTech = moreConverted(candidate.streamTech, peakStreamTech),
                player = record.player,
                startedAtMs = minOf(candidate.startedAtMs, record.startedAtMs),
                stoppedAtMs = maxOf(candidate.stoppedAtMs, stoppedAtMs),
            )
        playbackHistoryRepository.updateMergedSession(merged).bind()
        return MergedHistoryResult(record = merged, wasPreviouslyWatched = wasPreviouslyWatched)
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

        if (user.externalId == LOCAL_OWNER_EXTERNAL_ID) {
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
                        isAdmin = user.externalId == LOCAL_OWNER_EXTERNAL_ID,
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

    private fun calculateCompletionPercent(
        viewOffsetMs: Long,
        durationMs: Long,
    ): Double =
        if (durationMs > 0L) {
            ((viewOffsetMs.toDouble() / durationMs.toDouble()) * PERCENT_SCALE).coerceIn(0.0, PERCENT_SCALE)
        } else {
            0.0
        }

    @Suppress("LongParameterList")
    private fun buildActiveSessionRecord(
        serverId: String,
        key: ActiveSessionKey,
        userId: String,
        snapshot: ActiveStreamSnapshot,
        startedAtMs: Long,
        lastSeenAtMs: Long,
        pausedDurationSec: Int,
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
        private const val LOCAL_OWNER_EXTERNAL_ID = "1"
    }
}
