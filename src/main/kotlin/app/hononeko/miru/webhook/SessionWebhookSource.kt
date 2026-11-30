package app.hononeko.miru.webhook

import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.service.is4kResolution
import app.hononeko.miru.session.SessionEvent
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val MILLIS_PER_SECOND = 1_000L
private const val MAX_BUFFERING_RETENTION_MS = WebhookTargetRecord.MAX_BUFFERING_WINDOW_SECONDS * MILLIS_PER_SECOND

internal fun isVideoTranscoding(session: ActiveSessionRecord): Boolean {
    if (session.state.equals("stopped", ignoreCase = true)) return false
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
 * `transcode.started`, `stream.concurrent_limit`, `stream.buffering_spike`, and `playback.watched`
 * events onto [emitter].
 */
class SessionWebhookSource(
    private val emitter: WebhookEmitter,
    private val watchedThresholdPercent: Int = SessionConfig().watchedThresholdPercent,
    private val onConcurrentStreamsChanged: (userId: String, streamCount: Int, isStop: Boolean) -> Unit = { _, _, _ -> },
) {
    constructor(
        rail: WebhookRail,
        watchedThresholdPercent: Int = SessionConfig().watchedThresholdPercent,
    ) : this(
        emitter = rail,
        watchedThresholdPercent = watchedThresholdPercent,
        onConcurrentStreamsChanged = { userId, count, isStop ->
            rail.syncConcurrentStreams(userId = userId, streamCount = count, isStop = isStop)
        },
    )

    init {
        require(watchedThresholdPercent in 1..100) { "watchedThresholdPercent must be in 1..100" }
    }

    private val mutex = Mutex()
    private val transcodingSessions = hashSetOf<ActiveSessionKey>()
    private val bufferingTimestamps = linkedMapOf<ActiveSessionKey, ArrayDeque<Long>>()
    private val elevatedConcurrentUsers = hashSetOf<String>()

    suspend fun onSessionEvent(
        event: SessionEvent,
        activeSessions: List<ActiveSessionRecord>,
    ) {
        mutex.withLock {
            when (event) {
                is SessionEvent.SessionStopped -> {
                    cleanupStoppedSessionLocked(event, activeSessions)
                    emitPlaybackWatchedIfNeededLocked(event)
                }

                is SessionEvent.SessionStarted -> {
                    detectTranscodeStartedLocked(event.session, event.timestampMs)
                    detectConcurrentLimitLocked(event.session, activeSessions, event.timestampMs)
                    if (event.session.state.equals("buffering", ignoreCase = true)) {
                        detectBufferingSpikeLocked(event.session, event.timestampMs)
                    }
                }

                is SessionEvent.SessionUpdated -> {
                    detectTranscodeStartedLocked(event.session, event.timestampMs)
                    detectConcurrentLimitLocked(event.session, activeSessions, event.timestampMs)
                    val transitionedToBuffering =
                        event.session.state.equals("buffering", ignoreCase = true) &&
                            !event.previousState.equals("buffering", ignoreCase = true)
                    if (transitionedToBuffering) {
                        detectBufferingSpikeLocked(event.session, event.timestampMs)
                    }
                }
            }
        }
    }

    private fun detectTranscodeStartedLocked(
        session: ActiveSessionRecord,
        nowMs: Long,
    ) {
        val nowTranscoding = isVideoTranscoding(session)
        val wasTranscoding = session.key in transcodingSessions
        if (!nowTranscoding) {
            transcodingSessions.remove(session.key)
            return
        }
        transcodingSessions.add(session.key)
        if (wasTranscoding) return

        val is4k = is4kResolution(session.streamTech.videoResolution)
        emitter.emit(WebhookEvent.TranscodeStarted.fromSession(session = session, is4k = is4k, timestampMs = nowMs))
    }

    private fun detectConcurrentLimitLocked(
        session: ActiveSessionRecord,
        activeSessions: List<ActiveSessionRecord>,
        nowMs: Long,
    ) {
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

    private fun detectBufferingSpikeLocked(
        session: ActiveSessionRecord,
        nowMs: Long,
    ) {
        val timestamps = bufferingTimestamps.getOrPut(session.key) { ArrayDeque() }
        timestamps.addLast(nowMs)
        val retentionCutoff = nowMs - MAX_BUFFERING_RETENTION_MS
        while (timestamps.isNotEmpty() && timestamps.first() < retentionCutoff) {
            timestamps.removeFirst()
        }
        if (timestamps.size < WebhookTargetRecord.MIN_BUFFERING_SPIKE_THRESHOLD) return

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
}
