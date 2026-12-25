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
    private val pausedMaxMinutesAgo: Int = DEFAULT_PAUSED_MAX_MINUTES_AGO,
) {
    fun normalize(
        entries: List<SubsonicNowPlayingEntryDto>,
        supportsPlaybackReport: Boolean = false,
        defaultSectionKey: String? = null,
    ): List<ActiveStreamSnapshot> {
        val deduplicated = LinkedHashMap<Pair<String?, String>, Pair<Int, ActiveStreamSnapshot>>()
        for (entry in entries) {
            if (entry.id.isBlank() || entry.username.isBlank() || isStale(entry, supportsPlaybackReport)) continue
            val snapshot = toSnapshot(entry, supportsPlaybackReport, defaultSectionKey)
            val key = snapshot.sessionKey to snapshot.media.ratingKey
            val freshness = entry.minutesAgo?.coerceAtLeast(0) ?: 0
            val existing = deduplicated[key]
            if (existing == null || freshness < existing.first) {
                deduplicated[key] = freshness to snapshot
            }
        }
        return deduplicated.values.map { it.second }
    }

    fun isStale(
        entry: SubsonicNowPlayingEntryDto,
        supportsPlaybackReport: Boolean = false,
    ): Boolean {
        val minutesAgo = entry.minutesAgo ?: return false
        if (minutesAgo <= 0) return false
        if (supportsPlaybackReport && entry.state?.trim().equals("paused", ignoreCase = true)) {
            return minutesAgo > maxOf(pausedMaxMinutesAgo, unknownDurationMaxMinutesAgo)
        }
        val durationSec = entry.duration
        return if (durationSec != null && durationSec > 0) {
            val effectiveGrace = minOf(staleGraceSeconds, maxOf(MIN_SHORT_TRACK_STALE_GRACE_SECONDS, durationSec.toLong() / 2L))
            minutesAgo.toLong() * SECONDS_PER_MINUTE > durationSec.toLong() + effectiveGrace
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
            entry.playerId?.trim()?.takeIf { it.isNotEmpty() }?.let { "subsonic-id-$it" }
                ?: run {
                    val hasNonAscii = playerLabel.any { it.code > MAX_ASCII_CODE }
                    val slug = playerLabel.lowercase(Locale.ROOT).replace(NON_ASCII_ALNUM_REGEX, "-").trim('-')
                    val suffix =
                        when {
                            slug.isEmpty() -> SubsonicMapper.sha256Hex(playerLabel).take(PLAYER_HASH_LENGTH)
                            hasNonAscii -> "$slug-${SubsonicMapper.sha256Hex(playerLabel).take(PLAYER_HASH_LENGTH)}"
                            else -> slug
                        }
                    "subsonic-name-$suffix"
                }
        val sessionKey = "subsonic:$username:$playerIdentifier"
        val media = SubsonicMapper.toStreamMedia(entry, sectionKey = defaultSectionKey)
        val durationMs = media.durationMs

        val state =
            if (supportsPlaybackReport) {
                when (entry.state?.trim()?.lowercase(Locale.ROOT)) {
                    "paused" -> PlaybackState.PAUSED
                    "buffering", "starting" -> PlaybackState.BUFFERING
                    "stopped" -> PlaybackState.STOPPED
                    else -> PlaybackState.PLAYING
                }
            } else {
                PlaybackState.PLAYING
            }

        val reportedPositionMs = entry.positionMs ?: entry.position
        val viewOffsetMs =
            if (supportsPlaybackReport && reportedPositionMs != null && reportedPositionMs >= 0L) {
                if (durationMs != null && durationMs > 0L) reportedPositionMs.coerceAtMost(durationMs) else reportedPositionMs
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
        const val DEFAULT_PAUSED_MAX_MINUTES_AGO = 60
        private const val MIN_SHORT_TRACK_STALE_GRACE_SECONDS = 30L
        private const val PLAYER_HASH_LENGTH = 8
        private const val SECONDS_PER_MINUTE = 60L
        private const val MAX_ASCII_CODE = 0x7F
        private val NON_ASCII_ALNUM_REGEX = Regex("[^a-z0-9]+")
    }
}
