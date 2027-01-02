package app.hononeko.miru.webhook.engine

import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.domain.is4kResolution
import app.hononeko.miru.session.event.SessionEvent
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import app.hononeko.miru.webhook.roundWebhookNumber
import app.hononeko.miru.webhook.toStoppedWebhookSessionPayload
import app.hononeko.miru.webhook.toWebhookSessionPayload

private const val MILLIS_PER_SECOND = 1_000L
private const val KBPS_PER_MBPS = 1_000
private const val MAX_BUFFERING_RETENTION_MS = WebhookTargetRecord.MAX_BUFFERING_WINDOW_SECONDS * MILLIS_PER_SECOND
private const val MAX_KNOWN_DEVICES = 10_000

internal fun isVideoTranscoding(session: ActiveSessionRecord): Boolean {
    if (session.state.equals("stopped", ignoreCase = true)) return false
    if (session.media.mediaType.equals("track", ignoreCase = true)) return false
    val videoDecision = session.streamTech.videoDecision?.trim()?.lowercase()
    if (videoDecision != null) {
        return videoDecision == "transcode"
    }
    val streamDecision = session.streamTech.streamDecision.trim().lowercase()
    val audioDecision = session.streamTech.audioDecision?.trim()?.lowercase()
    return streamDecision == "transcode" && audioDecision != "transcode"
}

/**
 * Stateful webhook event source that observes live [SessionEvent] transitions and emits
 * playback lifecycle (`playback.started`, `playback.stopped`, `playback.paused`, `playback.resumed`,
 * `playback.watched`), stream diagnostics (`transcode.started`, `stream.decision_changed`,
 * `stream.concurrent_limit`, `stream.buffering_spike`, `bandwidth.threshold`), and `user.new_device`
 * events onto [emitter].
 */
class SessionWebhookSource(
    private val emitter: WebhookEmitter,
    private val watchedThresholdPercent: Int = SessionConfig().watchedThresholdPercent,
    private val onConcurrentStreamsChanged: (userId: String, streamCount: Int, isStop: Boolean) -> Unit = { _, _, _ -> },
    private val onBandwidthChanged: (serverId: String, wanKbps: Int, totalKbps: Int) -> Unit = { _, _, _ -> },
    private val deviceSeenChecker: (suspend (userId: String, playerMachineId: String) -> Boolean?)? = null,
    private val supportsUserIdentityProvider: suspend (serverId: String) -> Boolean = { true },
    private val isAnonymousUserProvider: suspend (userId: String) -> Boolean = { false },
    private val enabledTargetsProvider: (suspend () -> List<WebhookTargetRecord>)? = null,
) {
    constructor(
        rail: WebhookRail,
        watchedThresholdPercent: Int = SessionConfig().watchedThresholdPercent,
        deviceSeenChecker: (suspend (userId: String, playerMachineId: String) -> Boolean?)? = null,
        supportsUserIdentityProvider: suspend (serverId: String) -> Boolean = { true },
        isAnonymousUserProvider: suspend (userId: String) -> Boolean = { false },
    ) : this(
        emitter = rail,
        watchedThresholdPercent = watchedThresholdPercent,
        onConcurrentStreamsChanged = { userId, count, isStop ->
            rail.syncConcurrentStreams(userId = userId, streamCount = count, isStop = isStop)
        },
        onBandwidthChanged = { serverId, wanKbps, totalKbps ->
            rail.syncBandwidth(serverId = serverId, wanBandwidthKbps = wanKbps, totalBandwidthKbps = totalKbps)
        },
        deviceSeenChecker = deviceSeenChecker,
        supportsUserIdentityProvider = supportsUserIdentityProvider,
        isAnonymousUserProvider = isAnonymousUserProvider,
        enabledTargetsProvider = rail::enabledTargets,
    )

    init {
        require(watchedThresholdPercent in 1..100) { "watchedThresholdPercent must be in 1..100" }
    }

    private val mutex = Mutex()
    private val transcodingSessions = hashSetOf<ActiveSessionKey>()
    private val bufferingTimestamps = linkedMapOf<ActiveSessionKey, ArrayDeque<Long>>()
    private val elevatedConcurrentUsers = hashSetOf<String>()
    private val elevatedBandwidthServers = hashSetOf<String>()
    private val knownUserDevices = LinkedHashSet<Pair<String, String>>()

    suspend fun onSessionEvent(
        event: SessionEvent,
        activeSessions: List<ActiveSessionRecord>,
    ) {
        val enabledTargets = enabledTargetsProvider?.invoke()
        val subscribedTypes: Set<WebhookEventType>? =
            enabledTargets?.let { targets ->
                if (targets.isEmpty()) {
                    emptySet()
                } else {
                    targets.flatMapTo(HashSet()) { it.subscribedEvents }
                }
            }
        val activeSession =
            when (event) {
                is SessionEvent.SessionStarted -> event.session
                is SessionEvent.SessionUpdated -> event.session
                is SessionEvent.SessionStopped -> null
            }
        val concurrentSubscribed = subscribedTypes == null || WebhookEventType.STREAM_CONCURRENT_LIMIT in subscribedTypes
        val hasElevatedConcurrencyCandidate =
            concurrentSubscribed &&
                activeSession != null &&
                activeSessions.count { active ->
                    active.userId == activeSession.userId &&
                        !active.state.equals("stopped", ignoreCase = true) &&
                        active.missedPolls == 0
                } > WebhookTargetRecord.MIN_CONCURRENT_STREAM_THRESHOLD
        val supportsUserIdentity =
            if (activeSession != null && hasElevatedConcurrencyCandidate) {
                supportsUserIdentityProvider(activeSession.serverId) && !isAnonymousUserProvider(activeSession.userId)
            } else {
                true
            }
        var newDeviceCandidate: ActiveSessionRecord? = null
        mutex.withLock {
            when (event) {
                is SessionEvent.SessionStopped -> handleStoppedEventLocked(event, activeSessions, subscribedTypes)
                is SessionEvent.SessionStarted ->
                    newDeviceCandidate =
                        handleStartedEventLocked(
                            event = event,
                            activeSessions = activeSessions,
                            supportsUserIdentity = supportsUserIdentity,
                            concurrentSubscribed = concurrentSubscribed,
                            enabledTargets = enabledTargets,
                            subscribedTypes = subscribedTypes,
                        )
                is SessionEvent.SessionUpdated ->
                    handleUpdatedEventLocked(
                        event = event,
                        activeSessions = activeSessions,
                        supportsUserIdentity = supportsUserIdentity,
                        concurrentSubscribed = concurrentSubscribed,
                        enabledTargets = enabledTargets,
                        subscribedTypes = subscribedTypes,
                    )
            }
        }
        val candidate = newDeviceCandidate
        if (candidate != null && event is SessionEvent.SessionStarted) {
            checkAndEmitNewDevice(candidate, event.timestampMs)
        }
    }

    private fun handleStoppedEventLocked(
        event: SessionEvent.SessionStopped,
        activeSessions: List<ActiveSessionRecord>,
        subscribedTypes: Set<WebhookEventType>?,
    ) {
        cleanupStoppedSessionLocked(event, activeSessions)
        if (!event.suppressStopWebhook) {
            if (isSubscribed(subscribedTypes, WebhookEventType.PLAYBACK_STOPPED)) {
                emitPlaybackStoppedLocked(event)
            }
            if (isSubscribed(subscribedTypes, WebhookEventType.PLAYBACK_WATCHED)) {
                emitPlaybackWatchedIfNeededLocked(event)
            }
        }
        syncBandwidthOnStopLocked(event.serverId, activeSessions)
    }

    @Suppress("LongParameterList")
    private fun handleStartedEventLocked(
        event: SessionEvent.SessionStarted,
        activeSessions: List<ActiveSessionRecord>,
        supportsUserIdentity: Boolean,
        concurrentSubscribed: Boolean,
        enabledTargets: List<WebhookTargetRecord>?,
        subscribedTypes: Set<WebhookEventType>?,
    ): ActiveSessionRecord? {
        if (isSubscribed(subscribedTypes, WebhookEventType.PLAYBACK_STARTED)) {
            emitPlaybackStartedLocked(event)
        }
        detectTranscodeStartedLocked(event.session, event.timestampMs, subscribedTypes)
        if (supportsUserIdentity) {
            detectConcurrentLimitLocked(event.session, activeSessions, event.timestampMs, concurrentSubscribed)
        }
        detectBandwidthThresholdLocked(event.serverId, activeSessions, event.timestampMs, enabledTargets)
        if (event.session.state.equals("buffering", ignoreCase = true)) {
            detectBufferingSpikeLocked(event.session, event.timestampMs, subscribedTypes)
        }
        return if (isSubscribed(subscribedTypes, WebhookEventType.USER_NEW_DEVICE)) {
            checkNewDeviceCandidateLocked(event.session)
        } else {
            null
        }
    }

    @Suppress("LongParameterList")
    private fun handleUpdatedEventLocked(
        event: SessionEvent.SessionUpdated,
        activeSessions: List<ActiveSessionRecord>,
        supportsUserIdentity: Boolean,
        concurrentSubscribed: Boolean,
        enabledTargets: List<WebhookTargetRecord>?,
        subscribedTypes: Set<WebhookEventType>?,
    ) {
        detectPauseResumeLocked(event, subscribedTypes)
        if (event.streamDecisionChanged && isSubscribed(subscribedTypes, WebhookEventType.STREAM_DECISION_CHANGED)) {
            emitStreamDecisionChangedLocked(event)
        }
        detectTranscodeStartedLocked(event.session, event.timestampMs, subscribedTypes)
        if (supportsUserIdentity) {
            detectConcurrentLimitLocked(event.session, activeSessions, event.timestampMs, concurrentSubscribed)
        }
        detectBandwidthThresholdLocked(event.serverId, activeSessions, event.timestampMs, enabledTargets)
        val transitionedToBuffering =
            event.session.state.equals("buffering", ignoreCase = true) &&
                !event.previousState.equals("buffering", ignoreCase = true)
        if (transitionedToBuffering) {
            detectBufferingSpikeLocked(event.session, event.timestampMs, subscribedTypes)
        }
    }

    private fun isSubscribed(
        subscribedTypes: Set<WebhookEventType>?,
        eventType: WebhookEventType,
    ): Boolean = subscribedTypes == null || eventType in subscribedTypes

    private fun checkNewDeviceCandidateLocked(session: ActiveSessionRecord): ActiveSessionRecord? {
        if (deviceSeenChecker == null) return null
        val machineId = session.player.playerMachineId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val pair = session.userId to machineId
        return if (pair in knownUserDevices) null else session
    }

    private suspend fun checkAndEmitNewDevice(
        session: ActiveSessionRecord,
        timestampMs: Long,
    ) {
        val checker = deviceSeenChecker ?: return
        val machineId = session.player.playerMachineId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val seenBefore = checker(session.userId, machineId) ?: return
        val shouldEmit =
            mutex.withLock {
                val pair = session.userId to machineId
                val isFirstTime = knownUserDevices.add(pair)
                if (knownUserDevices.size > MAX_KNOWN_DEVICES) {
                    knownUserDevices.firstOrNull()?.let(knownUserDevices::remove)
                }
                isFirstTime && !seenBefore
            }
        if (shouldEmit) {
            emitter.emit(
                WebhookEvent.UserNewDevice(
                    serverId = session.serverId,
                    userId = session.userId,
                    session = session.toWebhookSessionPayload(),
                    playerMachineId = machineId,
                    playerName = session.player.playerName,
                    playerPlatform = session.player.playerPlatform,
                    playerProduct = session.player.playerProduct,
                    location = session.player.location,
                    timestampMs = timestampMs,
                ),
            )
        }
    }

    private fun emitPlaybackStartedLocked(event: SessionEvent.SessionStarted) {
        val session = event.session
        emitter.emit(
            WebhookEvent.PlaybackStarted(
                serverId = event.serverId,
                userId = session.userId,
                sessionKey = session.sessionKey,
                session = session.toWebhookSessionPayload(),
                media = session.media,
                viewOffsetMs = session.viewOffsetMs,
                location = session.player.location,
                playerMachineId = session.player.playerMachineId,
                timestampMs = event.timestampMs,
            ),
        )
    }

    private fun emitPlaybackStoppedLocked(event: SessionEvent.SessionStopped) {
        val session = event.session
        val history = event.historyRecord
        val watchedSec =
            history?.watchedDurationSec
                ?: (((event.timestampMs - session.startedAtMs).coerceAtLeast(0L) / MILLIS_PER_SECOND) - session.pausedDurationSec)
                    .coerceAtLeast(0L)
                    .toInt()
        val pausedSec = history?.pausedDurationSec ?: session.pausedDurationSec
        val completionPct =
            history?.completionPercent
                ?: if (!MediaPlaybackSemantics.supportsCompletionPercent(session.media.mediaType)) {
                    0.0
                } else {
                    val effectiveOffsetMs =
                        if (MediaPlaybackSemantics.isTrack(session.media.mediaType) && session.media.durationMs > 0L) {
                            maxOf(session.viewOffsetMs, watchedSec.toLong() * MILLIS_PER_SECOND)
                                .coerceAtMost(session.media.durationMs)
                        } else {
                            session.viewOffsetMs
                        }
                    computeCompletionPercent(effectiveOffsetMs, session.media.durationMs)
                }
        emitter.emit(
            WebhookEvent.PlaybackStopped(
                serverId = event.serverId,
                userId = session.userId,
                sessionKey = session.sessionKey,
                session = toStoppedWebhookSessionPayload(session, history),
                media = history?.media ?: session.media,
                historyId = history?.id,
                viewOffsetMs = history?.viewOffsetMs ?: session.viewOffsetMs,
                watchedDurationSec = watchedSec,
                pausedDurationSec = pausedSec,
                completionPercent = completionPct,
                watched = history?.isWatched == true,
                stopReason = event.reason,
                timestampMs = event.timestampMs,
            ),
        )
    }

    private fun detectPauseResumeLocked(
        event: SessionEvent.SessionUpdated,
        subscribedTypes: Set<WebhookEventType>?,
    ) {
        val session = event.session
        val nowPaused = session.state.equals("paused", ignoreCase = true)
        val wasPaused = event.previousState.equals("paused", ignoreCase = true)
        val nowPlaying = session.state.equals("playing", ignoreCase = true)
        when {
            nowPaused && !wasPaused && isSubscribed(subscribedTypes, WebhookEventType.PLAYBACK_PAUSED) ->
                emitter.emit(
                    WebhookEvent.PlaybackPaused(
                        serverId = event.serverId,
                        userId = session.userId,
                        sessionKey = session.sessionKey,
                        ratingKey = session.media.ratingKey,
                        session = session.toWebhookSessionPayload(),
                        previousState = event.previousState,
                        viewOffsetMs = session.viewOffsetMs,
                        durationMs = session.media.durationMs,
                        pausedDurationSec = session.pausedDurationSec,
                        timestampMs = event.timestampMs,
                    ),
                )

            nowPlaying && wasPaused && isSubscribed(subscribedTypes, WebhookEventType.PLAYBACK_RESUMED) ->
                emitter.emit(
                    WebhookEvent.PlaybackResumed(
                        serverId = event.serverId,
                        userId = session.userId,
                        sessionKey = session.sessionKey,
                        ratingKey = session.media.ratingKey,
                        session = session.toWebhookSessionPayload(),
                        previousState = event.previousState,
                        viewOffsetMs = session.viewOffsetMs,
                        durationMs = session.media.durationMs,
                        pausedDurationSec = session.pausedDurationSec,
                        timestampMs = event.timestampMs,
                    ),
                )
        }
    }

    private fun emitStreamDecisionChangedLocked(event: SessionEvent.SessionUpdated) {
        val session = event.session
        emitter.emit(
            WebhookEvent.StreamDecisionChanged(
                serverId = event.serverId,
                userId = session.userId,
                sessionKey = session.sessionKey,
                ratingKey = session.media.ratingKey,
                session = session.toWebhookSessionPayload(),
                previousStreamDecision = event.previousStreamDecision,
                timestampMs = event.timestampMs,
            ),
        )
    }

    private fun detectTranscodeStartedLocked(
        session: ActiveSessionRecord,
        nowMs: Long,
        subscribedTypes: Set<WebhookEventType>?,
    ) {
        val nowTranscoding = isVideoTranscoding(session)
        val wasTranscoding = session.key in transcodingSessions
        if (!nowTranscoding) {
            transcodingSessions.remove(session.key)
            return
        }
        transcodingSessions.add(session.key)
        if (wasTranscoding || !isSubscribed(subscribedTypes, WebhookEventType.TRANSCODE_STARTED)) return

        val is4k = is4kResolution(session.streamTech.videoResolution)
        emitter.emit(WebhookEvent.TranscodeStarted.fromSession(session = session, is4k = is4k, timestampMs = nowMs))
    }

    private fun detectConcurrentLimitLocked(
        session: ActiveSessionRecord,
        activeSessions: List<ActiveSessionRecord>,
        nowMs: Long,
        concurrentSubscribed: Boolean,
    ) {
        if (!concurrentSubscribed) {
            if (elevatedConcurrentUsers.remove(session.userId)) {
                onConcurrentStreamsChanged(session.userId, 0, false)
            }
            return
        }
        val userStreams =
            activeSessions.filter { active ->
                active.userId == session.userId && !active.state.equals("stopped", ignoreCase = true)
            }
        // Streams absent from the last poll (missedPolls > 0) do not count toward triggering an alert,
        // but remain in trackedUserStreams so a transient poll hiccup does not reset an existing watermark.
        val activeUserStreams = userStreams.count { it.missedPolls == 0 }
        val trackedUserStreams = userStreams.size

        if (activeUserStreams > WebhookTargetRecord.MIN_CONCURRENT_STREAM_THRESHOLD) {
            elevatedConcurrentUsers.add(session.userId)
            emitter.emit(
                WebhookEvent.StreamConcurrentLimit(
                    serverId = session.serverId,
                    userId = session.userId,
                    session = session.toWebhookSessionPayload(),
                    activeStreamCount = activeUserStreams,
                    trackedStreamCount = trackedUserStreams,
                    timestampMs = nowMs,
                ),
            )
        } else if (session.userId in elevatedConcurrentUsers) {
            onConcurrentStreamsChanged(session.userId, trackedUserStreams, false)
            if (trackedUserStreams <= WebhookTargetRecord.MIN_CONCURRENT_STREAM_THRESHOLD) {
                elevatedConcurrentUsers.remove(session.userId)
            }
        }
    }

    private fun detectBandwidthThresholdLocked(
        serverId: String,
        activeSessions: List<ActiveSessionRecord>,
        nowMs: Long,
        enabledTargets: List<WebhookTargetRecord>?,
    ) {
        val bandwidthTargets =
            enabledTargets?.filter { target ->
                WebhookEventType.BANDWIDTH_THRESHOLD in target.subscribedEvents && target.matchesServer(serverId)
            }
        if (bandwidthTargets != null && bandwidthTargets.isEmpty()) {
            if (elevatedBandwidthServers.remove(serverId)) {
                onBandwidthChanged(serverId, 0, 0)
            }
            return
        }

        val liveServerStreams =
            activeSessions.filter { active ->
                active.serverId == serverId && !active.state.equals("stopped", ignoreCase = true) && active.missedPolls == 0
            }
        val wanStreams = liveServerStreams.filter { it.player.location.equals("wan", ignoreCase = true) }
        val wanKbps = wanStreams.sumOf { (it.streamTech.bandwidthKbps ?: 0).coerceAtLeast(0) }
        val totalKbps = liveServerStreams.sumOf { (it.streamTech.bandwidthKbps ?: 0).coerceAtLeast(0) }
        val anyTargetExceeded =
            if (bandwidthTargets != null) {
                bandwidthTargets.any { target ->
                    val targetEffectiveKbps = if (target.bandwidthWanOnly) wanKbps else totalKbps
                    targetEffectiveKbps > target.bandwidthThresholdMbps * KBPS_PER_MBPS
                }
            } else {
                totalKbps > WebhookTargetRecord.MIN_BANDWIDTH_THRESHOLD_MBPS * KBPS_PER_MBPS
            }

        if (anyTargetExceeded) {
            elevatedBandwidthServers.add(serverId)
            emitter.emit(
                WebhookEvent.BandwidthThreshold(
                    serverId = serverId,
                    wanBandwidthKbps = wanKbps,
                    totalBandwidthKbps = totalKbps,
                    wanStreamCount = wanStreams.size,
                    activeStreamCount = liveServerStreams.size,
                    timestampMs = nowMs,
                ),
            )
        } else if (elevatedBandwidthServers.remove(serverId)) {
            onBandwidthChanged(serverId, wanKbps, totalKbps)
        }
    }

    private fun syncBandwidthOnStopLocked(
        serverId: String,
        remainingActiveSessions: List<ActiveSessionRecord>,
    ) {
        if (serverId !in elevatedBandwidthServers) return
        val liveServerStreams =
            remainingActiveSessions.filter { active ->
                active.serverId == serverId && !active.state.equals("stopped", ignoreCase = true) && active.missedPolls == 0
            }
        val wanKbps =
            liveServerStreams
                .filter { it.player.location.equals("wan", ignoreCase = true) }
                .sumOf { (it.streamTech.bandwidthKbps ?: 0).coerceAtLeast(0) }
        val totalKbps = liveServerStreams.sumOf { (it.streamTech.bandwidthKbps ?: 0).coerceAtLeast(0) }
        onBandwidthChanged(serverId, wanKbps, totalKbps)
        if (totalKbps <= WebhookTargetRecord.MIN_BANDWIDTH_THRESHOLD_MBPS * KBPS_PER_MBPS) {
            elevatedBandwidthServers.remove(serverId)
        }
    }

    private fun detectBufferingSpikeLocked(
        session: ActiveSessionRecord,
        nowMs: Long,
        subscribedTypes: Set<WebhookEventType>?,
    ) {
        val timestamps = bufferingTimestamps.getOrPut(session.key) { ArrayDeque() }
        timestamps.addLast(nowMs)
        val retentionCutoff = nowMs - MAX_BUFFERING_RETENTION_MS
        while (timestamps.isNotEmpty() && timestamps.first() < retentionCutoff) {
            timestamps.removeFirst()
        }
        if (timestamps.size < WebhookTargetRecord.MIN_BUFFERING_SPIKE_THRESHOLD) return
        if (!isSubscribed(subscribedTypes, WebhookEventType.STREAM_BUFFERING_SPIKE)) return

        emitter.emit(
            WebhookEvent.StreamBufferingSpike(
                serverId = session.serverId,
                userId = session.userId,
                sessionKey = session.sessionKey,
                ratingKey = session.media.ratingKey,
                session = session.toWebhookSessionPayload(),
                recentBufferingTimestampsMs = timestamps.toList(),
                timestampMs = nowMs,
            ),
        )
    }

    private fun emitPlaybackWatchedIfNeededLocked(event: SessionEvent.SessionStopped) {
        val history = event.historyRecord
        if (!event.newlyWatched || history == null) return
        emitter.emit(
            WebhookEvent.PlaybackWatched.fromStopped(
                event = event,
                history = history,
                watchedThresholdPercent = watchedThresholdPercent,
            ),
        )
    }

    private fun cleanupStoppedSessionLocked(
        event: SessionEvent.SessionStopped,
        remainingActiveSessions: List<ActiveSessionRecord>,
    ) {
        transcodingSessions.remove(event.key)
        bufferingTimestamps.remove(event.key)
        val activeCountsByUser =
            remainingActiveSessions
                .filterNot { it.state.equals("stopped", ignoreCase = true) }
                .groupingBy { it.userId }
                .eachCount()

        val usersToSync = elevatedConcurrentUsers.toList() + event.session.userId
        for (userId in usersToSync.distinct()) {
            val remaining = activeCountsByUser[userId] ?: 0
            onConcurrentStreamsChanged(userId, remaining, true)
            if (remaining <= WebhookTargetRecord.MIN_CONCURRENT_STREAM_THRESHOLD) {
                elevatedConcurrentUsers.remove(userId)
            }
        }
    }

    private fun computeCompletionPercent(
        viewOffsetMs: Long,
        durationMs: Long?,
    ): Double {
        if (durationMs == null || durationMs <= 0L) return 0.0
        val pct = (viewOffsetMs.coerceIn(0L, durationMs).toDouble() / durationMs.toDouble()) * 100.0
        return roundWebhookNumber(pct)
    }
}
