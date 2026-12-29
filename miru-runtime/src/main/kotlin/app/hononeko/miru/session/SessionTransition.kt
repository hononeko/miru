package app.hononeko.miru.session

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.TranscodeCauseClassifier
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.session.event.SessionEvent

internal const val SESSION_MILLIS_PER_SECOND = 1_000L
private const val STARTUP_SEEK_GRACE_MS = 60_000L
private const val STARTUP_SEEK_JUMP_BUFFER_MS = 15_000L
internal val SESSION_PLAYING_STATE = PlaybackState.PLAYING.name.lowercase()
internal val SESSION_BUFFERING_STATE = PlaybackState.BUFFERING.name.lowercase()
internal val SESSION_PAUSED_STATE = PlaybackState.PAUSED.name.lowercase()
internal val SESSION_STOPPED_STATE = PlaybackState.STOPPED.name.lowercase()

internal data class TrackedSession(
    val record: ActiveSessionRecord,
    val pausedDurationMs: Long = record.pausedDurationSec * SESSION_MILLIS_PER_SECOND,
    val fromCrashRecovery: Boolean = false,
    val peakStreamTech: StreamTechRecord = record.streamTech,
    val lastPersistedAtMs: Long = record.lastSeenAtMs,
    val lastFullReconcileAtMs: Long = record.lastSeenAtMs,
)

/**
 * Input variants handled by the single pure [computeOngoingSessionTransition] function, unifying
 * full snapshot reconciliation, crash-recovery continuation, progress-only fast reconciliation,
 * and WebSocket `PlayingEvent` updates onto identical pause/offset/persistence semantics.
 */
internal sealed interface OngoingSessionInput {
    val nowMs: Long

    data class PlayingEventUpdate(
        val event: MediaServerEvent.PlayingEvent,
        override val nowMs: Long,
        val liveTechnical: StreamTechnicalInfo?,
    ) : OngoingSessionInput

    data class SnapshotUpdate(
        val snapshot: ActiveStreamSnapshot,
        override val nowMs: Long,
    ) : OngoingSessionInput
}

internal data class OngoingSessionTransition(
    val nextRecord: ActiveSessionRecord,
    val nextTracked: TrackedSession,
    val nextLiveTechnical: StreamTechnicalInfo?,
    val shouldPersistSession: Boolean,
    val event: SessionEvent.SessionUpdated,
)

internal fun accumulatePauseDurationMs(
    prev: TrackedSession,
    nowMs: Long,
): Long =
    if (prev.record.state == SESSION_PAUSED_STATE) {
        prev.pausedDurationMs + (nowMs - prev.record.lastSeenAtMs).coerceAtLeast(0L)
    } else {
        prev.pausedDurationMs
    }

internal fun resolvePausedAtMs(
    prev: TrackedSession,
    nextState: String,
    nowMs: Long,
): Long? =
    when {
        nextState != SESSION_PAUSED_STATE -> null
        prev.record.state != SESSION_PAUSED_STATE -> nowMs
        else -> prev.record.pausedAtMs ?: prev.record.lastSeenAtMs
    }

internal fun requiresActiveSessionPersist(
    prev: TrackedSession,
    updated: ActiveSessionRecord,
    nowMs: Long,
    activeSessionPersistThrottleMs: Long,
): Boolean {
    if (activeSessionPersistThrottleMs <= 0L || prev.fromCrashRecovery) return true
    if (nowMs - prev.lastPersistedAtMs >= activeSessionPersistThrottleMs) return true
    return prev.record.state != updated.state ||
        prev.record.initialViewOffsetMs != updated.initialViewOffsetMs ||
        prev.record.pausedDurationSec != updated.pausedDurationSec ||
        prev.record.pausedAtMs != updated.pausedAtMs ||
        prev.record.missedPolls != updated.missedPolls ||
        prev.record.streamTech != updated.streamTech ||
        prev.record.media != updated.media ||
        prev.record.player != updated.player
}

/**
 * Pure state-transition function computing the next [ActiveSessionRecord], [TrackedSession],
 * persistence decision, and [SessionEvent.SessionUpdated] for an ongoing session across all update
 * sources (poll reconcile, crash-recovery resume, and WebSocket playing events).
 */
internal fun computeOngoingSessionTransition(
    prev: TrackedSession,
    input: OngoingSessionInput,
    activeSessionPersistThrottleMs: Long,
): OngoingSessionTransition {
    val nowMs = input.nowMs
    val totalPausedMs = accumulatePauseDurationMs(prev, nowMs)
    val pausedSec = (totalPausedMs / SESSION_MILLIS_PER_SECOND).toInt()

    val (updated, nextLiveTech, clearsCrashRecovery, updatesFullReconcile) =
        when (input) {
            is OngoingSessionInput.PlayingEventUpdate -> {
                val nextState = input.event.state.name.lowercase()
                val nextViewOffsetMs =
                    resolveEffectiveViewOffsetMs(
                        mediaType = prev.record.media.mediaType,
                        previousOffsetMs = prev.record.viewOffsetMs,
                        incomingOffsetMs = input.event.viewOffsetMs,
                    )
                val record =
                    prev.record.copy(
                        state = nextState,
                        initialViewOffsetMs = resolveNextInitialViewOffsetMs(prev.record, nextViewOffsetMs, nowMs, totalPausedMs),
                        viewOffsetMs = nextViewOffsetMs,
                        lastSeenAtMs = nowMs,
                        pausedDurationSec = pausedSec,
                        pausedAtMs = resolvePausedAtMs(prev, nextState, nowMs),
                        missedPolls = 0,
                    )
                TransitionTuple(
                    record = record,
                    liveTech = input.liveTechnical,
                    clearsCrashRecovery = false,
                    updatesFullReconcile = false,
                )
            }

            is OngoingSessionInput.SnapshotUpdate -> {
                val snapshot = input.snapshot
                val nextState = snapshot.state.name.lowercase()
                val nextViewOffsetMs =
                    resolveEffectiveViewOffsetMs(
                        mediaType = snapshot.media.mediaType.name.lowercase(),
                        previousOffsetMs = prev.record.viewOffsetMs,
                        incomingOffsetMs = snapshot.viewOffsetMs,
                    )
                val record =
                    buildActiveSessionRecord(
                        serverId = prev.record.serverId,
                        key = prev.record.key,
                        userId = prev.record.userId,
                        snapshot = snapshot.copy(viewOffsetMs = nextViewOffsetMs),
                        initialViewOffsetMs = resolveNextInitialViewOffsetMs(prev.record, nextViewOffsetMs, nowMs, totalPausedMs),
                        startedAtMs = prev.record.startedAtMs,
                        lastSeenAtMs = nowMs,
                        pausedDurationSec = pausedSec,
                        pausedAtMs = resolvePausedAtMs(prev, nextState, nowMs),
                        fallbackDurationMs = prev.record.media.durationMs,
                    )
                TransitionTuple(
                    record = record,
                    liveTech = snapshot.technical,
                    clearsCrashRecovery = true,
                    updatesFullReconcile = true,
                )
            }
        }

    val shouldPersist =
        requiresActiveSessionPersist(
            prev = prev,
            updated = updated,
            nowMs = nowMs,
            activeSessionPersistThrottleMs = activeSessionPersistThrottleMs,
        )
    val nextTracked =
        TrackedSession(
            record = updated,
            pausedDurationMs = totalPausedMs,
            fromCrashRecovery = if (clearsCrashRecovery) false else prev.fromCrashRecovery,
            peakStreamTech = moreConverted(prev.peakStreamTech, updated.streamTech),
            lastPersistedAtMs = if (shouldPersist) nowMs else prev.lastPersistedAtMs,
            lastFullReconcileAtMs = if (updatesFullReconcile) nowMs else prev.lastFullReconcileAtMs,
        )
    val event =
        SessionEvent.SessionUpdated(
            serverId = prev.record.serverId,
            key = prev.record.key,
            timestampMs = nowMs,
            session = updated,
            previousState = prev.record.state,
            previousStreamDecision = prev.record.streamTech.streamDecision,
            streamDecisionChanged = prev.record.streamTech.streamDecision != updated.streamTech.streamDecision,
            liveTechnical = nextLiveTech,
        )
    return OngoingSessionTransition(
        nextRecord = updated,
        nextTracked = nextTracked,
        nextLiveTechnical = nextLiveTech,
        shouldPersistSession = shouldPersist,
        event = event,
    )
}

private data class TransitionTuple(
    val record: ActiveSessionRecord,
    val liveTech: StreamTechnicalInfo?,
    val clearsCrashRecovery: Boolean,
    val updatesFullReconcile: Boolean,
)

private fun resolveEffectiveViewOffsetMs(
    mediaType: String,
    previousOffsetMs: Long,
    incomingOffsetMs: Long?,
): Long =
    when {
        incomingOffsetMs == null -> previousOffsetMs
        MediaPlaybackSemantics.isLiveTv(mediaType) && incomingOffsetMs == 0L && previousOffsetMs > 0L -> previousOffsetMs
        else -> incomingOffsetMs
    }

internal fun resolveNextInitialViewOffsetMs(
    prevRecord: ActiveSessionRecord,
    nextViewOffsetMs: Long,
    nowMs: Long,
    totalPausedMs: Long = 0L,
): Long? {
    val currentInitial = prevRecord.initialViewOffsetMs
    if (currentInitial != 0L || prevRecord.viewOffsetMs > 0L || nextViewOffsetMs <= 0L) {
        return currentInitial
    }
    val activeElapsedMs = ((nowMs - prevRecord.startedAtMs).coerceAtLeast(0L) - totalPausedMs.coerceAtLeast(0L)).coerceAtLeast(0L)
    return if (activeElapsedMs <= STARTUP_SEEK_GRACE_MS && nextViewOffsetMs > activeElapsedMs + STARTUP_SEEK_JUMP_BUFFER_MS) {
        (nextViewOffsetMs - activeElapsedMs).coerceAtLeast(0L)
    } else {
        currentInitial
    }
}

internal fun resolveStoppedInitialViewOffsetMs(
    prevRecord: ActiveSessionRecord,
    stoppedViewOffsetMs: Long,
    nowMs: Long,
    totalPausedMs: Long = 0L,
): Long? {
    val settled = resolveNextInitialViewOffsetMs(prevRecord, stoppedViewOffsetMs, nowMs, totalPausedMs)
    if (settled != 0L || prevRecord.viewOffsetMs > 0L || stoppedViewOffsetMs <= 0L) {
        return settled
    }
    val activeElapsedMs = ((nowMs - prevRecord.startedAtMs).coerceAtLeast(0L) - totalPausedMs.coerceAtLeast(0L)).coerceAtLeast(0L)
    return if (stoppedViewOffsetMs > activeElapsedMs + STARTUP_SEEK_JUMP_BUFFER_MS) null else settled
}

@Suppress("LongParameterList")
internal fun buildActiveSessionRecord(
    serverId: String,
    key: ActiveSessionKey,
    userId: String,
    snapshot: ActiveStreamSnapshot,
    initialViewOffsetMs: Long?,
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
        initialViewOffsetMs = initialViewOffsetMs,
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

internal fun StreamMedia.toMetadataRecord(fallbackDurationMs: Long): MediaMetadataRecord =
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

internal fun StreamTechnicalInfo.toStreamTechRecord(): StreamTechRecord =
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

internal fun StreamPlayer.toPlayerRecord(): PlayerRecord =
    PlayerRecord(
        playerName = title ?: device ?: product,
        playerPlatform = platform,
        playerProduct = product,
        playerMachineId = machineIdentifier,
        ipAddress = address,
        location = location.name.lowercase(),
    )
