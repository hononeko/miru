package app.hononeko.miru.adapter.subsonic

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.StreamUser
import java.util.Locale

/**
 * Normalizes Subsonic `getNowPlaying` entries into [ActiveStreamSnapshot]s while filtering stale
 * entries retained past track completion (`minutesAgo` vs `duration` + grace window) so finished
 * plays finalize promptly in [app.hononeko.miru.session.SessionStateEngine].
 */
class SubsonicNowPlayingNormalizer(
    private val staleGraceSeconds: Long = DEFAULT_STALE_GRACE_SECONDS,
    private val unknownDurationMaxMinutesAgo: Int = DEFAULT_UNKNOWN_DURATION_MAX_MINUTES_AGO,
) {
    fun normalize(
        entries: List<SubsonicNowPlayingEntryDto>,
        supportsPlaybackReport: Boolean = false,
        defaultSectionKey: String? = null,
    ): List<ActiveStreamSnapshot> =
        entries
            .filter { entry -> entry.id.isNotBlank() && entry.username.isNotBlank() && !isStale(entry) }
            .map { entry -> toSnapshot(entry, supportsPlaybackReport, defaultSectionKey) }

    fun isStale(entry: SubsonicNowPlayingEntryDto): Boolean {
        val minutesAgo = entry.minutesAgo ?: return false
        if (minutesAgo <= 0) return false
        val durationSec = entry.duration
        return if (durationSec != null && durationSec > 0) {
            minutesAgo.toLong() * SECONDS_PER_MINUTE > durationSec.toLong() + staleGraceSeconds
        } else {
            minutesAgo > unknownDurationMaxMinutesAgo
        }
    }

    private fun toSnapshot(
        entry: SubsonicNowPlayingEntryDto,
        supportsPlaybackReport: Boolean,
        defaultSectionKey: String?,
    ): ActiveStreamSnapshot {
        val username = entry.username.trim()
        val playerLabel = entry.playerName?.trim()?.takeIf { it.isNotEmpty() } ?: "Subsonic Client"
        val playerIdentifier =
            entry.playerId?.let { "subsonic-$it" }
                ?: "subsonic-${playerLabel.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-").trim('-')}"
        val sessionKey = "subsonic:$username:$playerIdentifier"
        val media = SubsonicMapper.toStreamMedia(entry, sectionKey = defaultSectionKey)
        val durationMs = media.durationMs

        val state =
            if (supportsPlaybackReport) {
                when (entry.state?.trim()?.lowercase(Locale.ROOT)) {
                    "paused" -> PlaybackState.PAUSED
                    "buffering" -> PlaybackState.BUFFERING
                    "stopped" -> PlaybackState.STOPPED
                    else -> PlaybackState.PLAYING
                }
            } else {
                PlaybackState.PLAYING
            }

        val viewOffsetMs =
            if (supportsPlaybackReport && entry.position != null && entry.position >= 0L) {
                val rawPos = entry.position
                if (durationMs != null && durationMs > 0L) rawPos.coerceAtMost(durationMs) else rawPos
            } else {
                0L
            }

        val isTranscode =
            !entry.transcodedContentType.isNullOrBlank() || !entry.transcodedSuffix.isNullOrBlank()
        val decision = if (isTranscode) StreamDecision.TRANSCODE else StreamDecision.DIRECT_PLAY
        val sourceCodec = entry.suffix?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val transcodeCodec = entry.transcodedSuffix?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

        return ActiveStreamSnapshot(
            sessionId = null,
            sessionKey = sessionKey,
            state = state,
            viewOffsetMs = viewOffsetMs,
            media = media,
            user = StreamUser(externalId = username, username = username),
            player =
                StreamPlayer(
                    machineIdentifier = playerIdentifier,
                    product = playerLabel,
                    platform = "Subsonic",
                    device = playerLabel,
                    title = playerLabel,
                    location = StreamLocation.LAN,
                    isLocal = true,
                ),
            technical =
                StreamTechnicalInfo(
                    decision = decision,
                    audioDecision = decision,
                    audioCodec = sourceCodec,
                    transcodeAudioCodec = transcodeCodec,
                    container = sourceCodec,
                    transcodeContainer = transcodeCodec,
                    audioChannels = entry.channelCount?.takeIf { it > 0 },
                    bitrateKbps = entry.bitRate?.takeIf { it > 0 },
                ),
        )
    }

    companion object {
        const val DEFAULT_STALE_GRACE_SECONDS = 90L
        const val DEFAULT_UNKNOWN_DURATION_MAX_MINUTES_AGO = 10
        private const val SECONDS_PER_MINUTE = 60L
    }
}
