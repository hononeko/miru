package app.hononeko.miru.persistence.model

import app.hononeko.miru.domain.TranscodeCauseClassification
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.TranscodeCauseClassifier
import app.hononeko.miru.domain.TranscodeCauseInput
import java.nio.charset.StandardCharsets
import java.util.Base64

data class MediaServerRecord(
    val id: String,
    val name: String,
    val serverType: String,
    val machineId: String,
    val baseUrl: String,
    val encryptedToken: String? = null,
    val clientIdentifier: String? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val externalUrl: String? = null,
    val slug: String = "",
    val pollIntervalSeconds: Int? = null,
    val websocketEnabled: Boolean? = null,
) {
    override fun toString(): String =
        "MediaServerRecord(id=$id, slug=$slug, name=$name, serverType=$serverType, machineId=$machineId, baseUrl=$baseUrl, " +
            "externalUrl=$externalUrl, encryptedToken=${if (encryptedToken != null) "***" else "null"}, " +
            "clientIdentifier=$clientIdentifier, pollIntervalSeconds=$pollIntervalSeconds, " +
            "websocketEnabled=$websocketEnabled, createdAtMs=$createdAtMs, updatedAtMs=$updatedAtMs)"
}

sealed interface ExternalUrlUpdate {
    data object Unchanged : ExternalUrlUpdate

    data class Set(
        val value: String?,
    ) : ExternalUrlUpdate
}

sealed interface SlugUpdate {
    data object Unchanged : SlugUpdate

    data class Set(
        val value: String,
    ) : SlugUpdate
}

sealed interface NameUpdate {
    data object Unchanged : NameUpdate

    data class Set(
        val value: String,
    ) : NameUpdate
}

/**
 * Selects the active stored credential row for [serverType], preferring the most recently updated
 * row with a non-blank [MediaServerRecord.encryptedToken] when multiple historical rows exist.
 */
fun Iterable<MediaServerRecord>.findActiveStoredServer(serverType: String): MediaServerRecord? =
    filter { it.serverType.equals(serverType, ignoreCase = true) && !it.encryptedToken.isNullOrBlank() }
        .maxWithOrNull(
            compareBy<MediaServerRecord> { it.updatedAtMs }
                .thenBy { it.createdAtMs }
                .thenBy { it.id },
        )

data class UserRecord(
    val id: String,
    val serverId: String,
    val externalUserId: String,
    val username: String,
    val displayName: String? = null,
    val email: String? = null,
    val thumbUrl: String? = null,
    val isAdmin: Boolean = false,
    val lastSeenAtMs: Long? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    /**
     * When the user lost access to the server, or null while they have access. A deactivated user keeps their history
     * but is hidden from user lists; history shows them as deactivated.
     */
    val deactivatedAtMs: Long? = null,
    /**
     * The name an admin gave this person in Miru, while they have no Miru account; [displayName] is the name the media
     * server has for them and changes with every user sync. Once linked to an account, a person goes by the account's
     * name, so linking moves the alias there (see `AuthAccountRepository.replaceLinkedMediaUserIds`).
     */
    val alias: String? = null,
    /**
     * Admin-managed tracking opt-out flag (MRU-319). When `true`, Miru drops live sessions for this media user ahead
     * of `SessionStateEngine` (suppressing Live Activity, playback history, playback webhooks, live metrics, and
     * stream guardrails) while keeping historical plays intact. Orthogonal to `auth_accounts.disabled` and
     * [deactivatedAtMs]; preserved across upstream user syncs.
     */
    val trackingIgnored: Boolean = false,
) {
    val isDeactivated: Boolean get() = deactivatedAtMs != null

    /** The name Miru shows for this media user: its alias, else its name from the server; null when it has neither. */
    val shownName: String?
        get() = alias?.trim()?.takeIf { it.isNotEmpty() } ?: displayName?.trim()?.takeIf { it.isNotEmpty() }
}

data class MediaMetadataRecord(
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val parentTitle: String? = null,
    val grandparentTitle: String? = null,
    val parentIndex: Int? = null,
    val mediaIndex: Int? = null,
    val year: Int? = null,
    val thumbPath: String? = null,
    val librarySectionKey: String? = null,
    val durationMs: Long,
    val providerGuid: String? = null,
    val grandparentProviderGuid: String? = null,
)

data class StreamTechRecord(
    val streamDecision: String,
    val videoDecision: String? = null,
    val audioDecision: String? = null,
    val hwTranscode: Boolean = false,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val videoResolution: String? = null,
    val bandwidthKbps: Int? = null,
    /** Video codec the server transcoded to; null when video was not transcoded or not reported. */
    val transcodeVideoCodec: String? = null,
    /** Audio codec the server transcoded to; null when audio was not transcoded or not reported. */
    val transcodeAudioCodec: String? = null,
    /** The file's container; null when unknown. */
    val container: String? = null,
    /** Container the server streamed in when it remuxed or transcoded. */
    val transcodeContainer: String? = null,
    /** Subtitle handling reported by the server (`burn`, `copy`, `transcode`). */
    val subtitleDecision: String? = null,
    /** Normalized lowercase subtitle codec (`pgs`, `ass`, `vobsub`, `srt`, `dvbsub`, etc.). */
    val subtitleCodec: String? = null,
    /** Output video resolution when video is transcoded (e.g. `1080p`, `720p`). */
    val transcodeVideoResolution: String? = null,
    /** Source audio channel count (e.g. `6`, `8`, `2`). */
    val audioChannels: Int? = null,
    /** Output audio channel count when audio is transcoded. */
    val transcodeAudioChannels: Int? = null,
    /** Whether HDR/Dolby Vision source video was tone-mapped to SDR during transcoding. */
    val hdrToneMapped: Boolean = false,
    /** Normalized comma-separated upstream transcode reason tokens (e.g. Jellyfin `TranscodeReasons`). */
    val serverTranscodeReasons: String? = null,
)

data class PlayerRecord(
    val playerName: String? = null,
    val playerPlatform: String? = null,
    val playerProduct: String? = null,
    val playerMachineId: String? = null,
    val ipAddress: String? = null,
    val location: String? = null,
)

data class ActiveSessionKey(
    val serverId: String,
    val sessionKey: String,
    val ratingKey: String,
)

data class ActiveSessionRecord(
    val serverId: String,
    val sessionKey: String,
    val sessionId: String? = null,
    val userId: String,
    val media: MediaMetadataRecord,
    val initialViewOffsetMs: Long? = null,
    val viewOffsetMs: Long,
    val state: String,
    val streamTech: StreamTechRecord,
    val player: PlayerRecord,
    val startedAtMs: Long,
    val lastSeenAtMs: Long,
    val pausedDurationSec: Int = 0,
    val pausedAtMs: Long? = null,
    val missedPolls: Int = 0,
) {
    val key: ActiveSessionKey
        get() = ActiveSessionKey(serverId = serverId, sessionKey = sessionKey, ratingKey = media.ratingKey)
}

data class PlaybackHistoryRecord(
    val id: String,
    val serverId: String,
    val userId: String,
    val externalImportKey: String? = null,
    val media: MediaMetadataRecord,
    val viewOffsetMs: Long,
    val watchedDurationSec: Int,
    val pausedDurationSec: Int = 0,
    val completionPercent: Double,
    val isWatched: Boolean,
    val streamTech: StreamTechRecord,
    val player: PlayerRecord,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
    val liveSessionKey: String? = null,
    val primaryTranscodeCause: String? = null,
    val transcodeCauses: String? = null,
)

data class SessionFinalizationRequest(
    val session: ActiveSessionRecord,
    val watchedDurationSec: Int,
    val pausedDurationSec: Int,
    val completionPercent: Double,
    val isWatched: Boolean,
    val peakStreamTech: StreamTechRecord,
    val stoppedAtMs: Long,
    val minPlayDurationSeconds: Int,
    val resumeMergeWindowSeconds: Int,
    val continuationMergeWindowSeconds: Int = 0,
    val watchedThresholdPercent: Int,
)

sealed interface SessionFinalizationOutcome {
    data object AlreadyFinalized : SessionFinalizationOutcome

    data object BelowMinDuration : SessionFinalizationOutcome

    data class Inserted(
        val record: PlaybackHistoryRecord,
    ) : SessionFinalizationOutcome

    data class Merged(
        val record: PlaybackHistoryRecord,
        val wasPreviouslyWatched: Boolean,
    ) : SessionFinalizationOutcome
}

private const val COMPLETION_PERCENT_SCALE = 100.0
private const val CONVERSION_RANK_DIRECT_PLAY = 0
private const val CONVERSION_RANK_DIRECT_STREAM = 1
private const val CONVERSION_RANK_AUDIO_TRANSCODE = 2
private const val CONVERSION_RANK_VIDEO_TRANSCODE = 3

private val DIRECT_PLAY_DECISION_VALUES = setOf("direct_play", "directplay")
private val DIRECT_STREAM_DECISION_VALUES = setOf("direct_stream", "directstream", "copy")
private val DIRECT_STREAM_TRACK_DECISION_VALUES = DIRECT_PLAY_DECISION_VALUES + DIRECT_STREAM_DECISION_VALUES

fun TranscodeCauseClassifier.classify(
    streamTech: StreamTechRecord,
    mediaType: String? = null,
): TranscodeCauseClassification =
    classify(
        TranscodeCauseInput(
            streamDecision = streamTech.streamDecision,
            videoDecision = streamTech.videoDecision,
            audioDecision = streamTech.audioDecision,
            subtitleDecision = streamTech.subtitleDecision,
            subtitleCodec = streamTech.subtitleCodec,
            videoCodec = streamTech.videoCodec,
            transcodeVideoCodec = streamTech.transcodeVideoCodec,
            videoResolution = streamTech.videoResolution,
            transcodeVideoResolution = streamTech.transcodeVideoResolution,
            audioCodec = streamTech.audioCodec,
            transcodeAudioCodec = streamTech.transcodeAudioCodec,
            audioChannels = streamTech.audioChannels,
            transcodeAudioChannels = streamTech.transcodeAudioChannels,
            container = streamTech.container,
            transcodeContainer = streamTech.transcodeContainer,
            hdrToneMapped = streamTech.hdrToneMapped,
            serverTranscodeReasons = parseServerTranscodeReasons(streamTech.serverTranscodeReasons),
            mediaType = mediaType,
            hwTranscode = streamTech.hwTranscode,
        ),
    )

private fun streamConversionRank(tech: StreamTechRecord): Int {
    val normStream = tech.streamDecision.trim().lowercase()
    if (normStream in DIRECT_PLAY_DECISION_VALUES) return CONVERSION_RANK_DIRECT_PLAY
    if (normStream in DIRECT_STREAM_DECISION_VALUES) return CONVERSION_RANK_DIRECT_STREAM
    val normVideo = tech.videoDecision?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    val normAudio = tech.audioDecision?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    return when {
        normVideo == "transcode" -> CONVERSION_RANK_VIDEO_TRANSCODE
        normAudio == "transcode" && (normVideo == null || normVideo in DIRECT_STREAM_TRACK_DECISION_VALUES) ->
            CONVERSION_RANK_AUDIO_TRANSCODE
        else -> CONVERSION_RANK_VIDEO_TRANSCODE
    }
}

fun moreConvertedStreamTech(
    earlier: StreamTechRecord,
    later: StreamTechRecord,
): StreamTechRecord {
    val earlierRank = streamConversionRank(earlier)
    val laterRank = streamConversionRank(later)
    return when {
        earlierRank > laterRank -> earlier
        laterRank > earlierRank -> later
        else ->
            later.copy(
                subtitleCodec = later.subtitleCodec ?: earlier.subtitleCodec,
                transcodeVideoResolution = later.transcodeVideoResolution ?: earlier.transcodeVideoResolution,
                audioChannels = later.audioChannels ?: earlier.audioChannels,
                transcodeAudioChannels = later.transcodeAudioChannels ?: earlier.transcodeAudioChannels,
                hdrToneMapped = later.hdrToneMapped || earlier.hdrToneMapped,
                serverTranscodeReasons = later.serverTranscodeReasons ?: earlier.serverTranscodeReasons,
            )
    }
}

fun calculateCompletionPercent(
    viewOffsetMs: Long,
    durationMs: Long,
): Double =
    if (durationMs > 0L) {
        ((viewOffsetMs.toDouble() / durationMs.toDouble()) * COMPLETION_PERCENT_SCALE).coerceIn(0.0, COMPLETION_PERCENT_SCALE)
    } else {
        0.0
    }

fun mergeHistoryCandidate(
    candidate: PlaybackHistoryRecord,
    request: SessionFinalizationRequest,
): Pair<PlaybackHistoryRecord, Boolean> {
    val record = request.session
    val mergedViewOffsetMs =
        if (record.viewOffsetMs > 0L) {
            maxOf(candidate.viewOffsetMs, record.viewOffsetMs)
        } else {
            candidate.viewOffsetMs
        }
    val mergedMedia = if (record.media.durationMs > 0L) record.media else candidate.media
    val mergedWatchedDurationSec = candidate.watchedDurationSec + request.watchedDurationSec
    val effectiveMergedOffsetMs =
        if (mergedMedia.mediaType.equals("track", ignoreCase = true) && mergedMedia.durationMs > 0L) {
            maxOf(mergedViewOffsetMs, mergedWatchedDurationSec.toLong() * 1_000L).coerceAtMost(mergedMedia.durationMs)
        } else {
            mergedViewOffsetMs
        }
    val mergedCompletion =
        when {
            !MediaPlaybackSemantics.supportsCompletionPercent(mergedMedia.mediaType) -> 0.0
            mergedMedia.durationMs > 0L -> calculateCompletionPercent(effectiveMergedOffsetMs, mergedMedia.durationMs)
            else -> candidate.completionPercent
        }
    val wasPreviouslyWatched = candidate.isWatched
    val mergedIsWatched =
        wasPreviouslyWatched ||
            request.isWatched ||
            if (MediaPlaybackSemantics.usesDurationThresholdForWatched(mergedMedia.mediaType)) {
                mergedWatchedDurationSec >= request.minPlayDurationSeconds
            } else {
                mergedCompletion >= request.watchedThresholdPercent.toDouble()
            }
    val mergedStreamTech = moreConvertedStreamTech(candidate.streamTech, request.peakStreamTech)
    val interSessionGapSec = (record.startedAtMs - candidate.stoppedAtMs).coerceAtLeast(0L) / 1_000L
    val mergedPausedDurationSec =
        (candidate.pausedDurationSec.toLong() + request.pausedDurationSec.toLong() + interSessionGapSec)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
    val merged =
        PlaybackWriteEnricher.enrich(
            candidate.copy(
                media = mergedMedia,
                viewOffsetMs = mergedViewOffsetMs,
                watchedDurationSec = mergedWatchedDurationSec,
                pausedDurationSec = mergedPausedDurationSec,
                completionPercent = mergedCompletion,
                isWatched = mergedIsWatched,
                streamTech = mergedStreamTech,
                player = record.player,
                startedAtMs = candidate.startedAtMs,
                stoppedAtMs = maxOf(candidate.stoppedAtMs, request.stoppedAtMs),
            ),
        )
    return merged to wasPreviouslyWatched
}

fun buildFinalizedHistoryRecord(
    request: SessionFinalizationRequest,
    historyId: String,
): PlaybackHistoryRecord {
    val record = request.session
    return PlaybackWriteEnricher.enrich(
        PlaybackHistoryRecord(
            id = historyId,
            serverId = record.serverId,
            userId = record.userId,
            externalImportKey = null,
            media = record.media,
            viewOffsetMs = record.viewOffsetMs,
            watchedDurationSec = request.watchedDurationSec,
            pausedDurationSec = request.pausedDurationSec,
            completionPercent = request.completionPercent,
            isWatched = request.isWatched,
            streamTech = request.peakStreamTech,
            player = record.player,
            startedAtMs = record.startedAtMs,
            stoppedAtMs = request.stoppedAtMs,
            liveSessionKey = record.sessionKey,
        ),
    )
}

enum class HistorySortField {
    STOPPED_AT,
    STARTED_AT,
    WATCHED_DURATION,
    COMPLETION_PERCENT,
    TITLE,
}

enum class HistorySortDirection {
    ASC,
    DESC,
}

data class HistoryFilter(
    val serverId: String? = null,
    val userId: String? = null,
    val userIds: Set<String>? = null,
    val mediaType: String? = null,
    val librarySectionKey: String? = null,
    val streamDecision: String? = null,
    val fromMs: Long? = null,
    val toMs: Long? = null,
    val q: String? = null,
    val sortBy: HistorySortField = HistorySortField.STOPPED_AT,
    val sortDir: HistorySortDirection = HistorySortDirection.DESC,
    val limit: Int = 50,
    val offset: Int = 0,
    val ratingKeys: Set<String>? = null,
    /**
     * Grandparent container `rating_key` values (e.g. show or artist) matched directly against
     * `playback_history.rating_key` OR via `media_items_cache.grandparent_rating_key` (correlated by `server_id`).
     */
    val grandparentRatingKeys: Set<String>? = null,
    /**
     * Optional extra leaf `rating_key` values resolved via live server fallback for uncached
     * [grandparentRatingKeys], OR'd into the [grandparentRatingKeys] match predicate.
     */
    val grandparentExtraRatingKeys: Set<String>? = null,
    val librarySectionKeys: Set<String>? = null,
    val mediaTypes: Set<String>? = null,
    /** Plays started at or after this time. */
    val startedFromMs: Long? = null,
    /** Plays started before this time. */
    val startedBeforeMs: Long? = null,
    /** Multi-value effective stream decisions matched with OR. */
    val streamDecisions: Set<String>? = null,
    /** Canonical transcode root-cause code filter (e.g. `subtitle_burn_in`). */
    val transcodeCause: String? = null,
    /** Multi-value canonical transcode root-cause codes matched with OR. */
    val transcodeCauses: Set<String>? = null,
    /** Normalized player display name filter (consistent with `ClientStatsAccumulator`). */
    val player: String? = null,
    /** Multi-value normalized player display names matched with OR. */
    val players: Set<String>? = null,
    /** Normalized platform filter (consistent with `PlayerPlatformNormalizer`). */
    val platform: String? = null,
    /** Multi-value normalized platforms matched with OR. */
    val platforms: Set<String>? = null,
    /** Optional keyset pagination cursor on `(stopped_at_ms, id)` for `sortBy == STOPPED_AT`. */
    val cursor: HistoryCursor? = null,
    /** When `false`, skips `COUNT(*)` / full post-filter tally so peek queries only fetch the requested slice. */
    val includeTotal: Boolean = true,
)

/**
 * Opaque keyset pagination cursor positioned at a `(stopped_at_ms, id)` boundary for
 * `HistorySortField.STOPPED_AT` queries.
 */
data class HistoryCursor(
    val stoppedAtMs: Long,
    val id: String,
) {
    fun encode(): String {
        val payload = "$CURSOR_VERSION:$stoppedAtMs:$id"
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray(StandardCharsets.UTF_8))
    }

    companion object {
        private const val CURSOR_VERSION = "v1"
        private const val MAX_CURSOR_LENGTH = 512

        fun decode(raw: String): HistoryCursor? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_CURSOR_LENGTH) return null
            val decodedBytes =
                try {
                    Base64.getUrlDecoder().decode(trimmed)
                } catch (_: IllegalArgumentException) {
                    return null
                }
            val payload = String(decodedBytes, StandardCharsets.UTF_8)
            val parts = payload.split(":", limit = 3)
            if (parts.size != 3 || parts[0] != CURSOR_VERSION) return null
            val stoppedAtMs = parts[1].toLongOrNull() ?: return null
            if (stoppedAtMs.toString() != parts[1]) return null
            val id = parts[2]
            if (id.isBlank()) return null
            return HistoryCursor(stoppedAtMs = stoppedAtMs, id = id)
        }
    }
}

data class HistoryPage(
    val items: List<PlaybackHistoryRecord>,
    val totalCount: Long,
    val limit: Int,
    val offset: Int,
    val nextCursor: HistoryCursor? = null,
)

data class UserPlaybackSummary(
    val userId: String,
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
)

/** Per-library-section playback history totals and latest play details for a single server. */
data class LibrarySectionPlaySummary(
    val sectionKey: String,
    val plays: Long,
    val durationSec: Long,
    val lastStartedAtMs: Long,
    val lastRatingKey: String,
    val lastMediaType: String,
    val lastTitle: String,
    val lastGrandparentTitle: String?,
)

/**
 * The plays of a user that share one combination of stored values, as recorded and before any labelling, so
 * callers can group them the way they need without loading the plays themselves.
 */
data class UserPlaybackBreakdownRow(
    /** The player product, or the player name when the product is unknown. */
    val clientName: String?,
    val playerPlatform: String?,
    val streamDecision: String,
    val hwTranscode: Boolean,
    val librarySectionKey: String?,
    val playCount: Long,
    val watchDurationSec: Long,
    val playerProduct: String? = null,
    val playerName: String? = null,
    val mediaType: String? = null,
    val videoDecision: String? = null,
    val audioDecision: String? = null,
    val serverId: String? = null,
)

data class MediaPlaySummary(
    val totalPlays: Long,
    val uniqueUsers: Int,
    val lastWatchedAtMs: Long? = null,
    val lastWatchedUserId: String? = null,
    val lastWatchedUsername: String? = null,
    val avgCompletionPercent: Double? = null,
    val directPlayCount: Long,
    val directStreamCount: Long,
    val transcodeCount: Long,
    val hwTranscodeCount: Long = 0L,
    val swTranscodeCount: Long = 0L,
    val audioTranscodeCount: Long = 0L,
    val totalWatchDurationSec: Long,
) {
    companion object {
        val EMPTY =
            MediaPlaySummary(
                totalPlays = 0L,
                uniqueUsers = 0,
                lastWatchedAtMs = null,
                lastWatchedUserId = null,
                lastWatchedUsername = null,
                avgCompletionPercent = null,
                directPlayCount = 0L,
                directStreamCount = 0L,
                transcodeCount = 0L,
                hwTranscodeCount = 0L,
                swTranscodeCount = 0L,
                audioTranscodeCount = 0L,
                totalWatchDurationSec = 0L,
            )
    }
}

/**
 * Criteria for matching playback history rows belonging to a media item or container (show, season, album, artist).
 */
sealed interface MediaPlayMatchCriteria {
    data class ExactItem(
        val ratingKey: String,
    ) : MediaPlayMatchCriteria

    data class Show(
        val showRatingKey: String,
        val seriesTitle: String? = null,
    ) : MediaPlayMatchCriteria

    data class Season(
        val seasonRatingKey: String,
        val showRatingKey: String? = null,
        val seriesTitle: String? = null,
        val seasonIndex: Int? = null,
        val seasonTitle: String? = null,
    ) : MediaPlayMatchCriteria

    data class Album(
        val albumRatingKey: String,
        val albumTitle: String? = null,
        val artistRatingKey: String? = null,
        val artistName: String? = null,
    ) : MediaPlayMatchCriteria

    data class Artist(
        val artistRatingKey: String,
        val artistName: String? = null,
    ) : MediaPlayMatchCriteria
}

data class MediaPlaySummaryWithRecent(
    val summary: MediaPlaySummary,
    val recentPlays: List<PlaybackHistoryRecord>,
) {
    companion object {
        val EMPTY = MediaPlaySummaryWithRecent(MediaPlaySummary.EMPTY, emptyList())
    }
}

data class MediaWatchWindowStatRecord(
    val days: Int,
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
)

data class MediaUserWatchStatRecord(
    val userId: String,
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
    val lastWatchedAtMs: Long,
)

data class MediaItemDetailedStatsRecord(
    val windows: List<MediaWatchWindowStatRecord>,
    val users: List<MediaUserWatchStatRecord>,
) {
    companion object {
        fun empty(windowDays: List<Int>): MediaItemDetailedStatsRecord =
            MediaItemDetailedStatsRecord(
                windows = windowDays.map { MediaWatchWindowStatRecord(days = it, totalPlays = 0L, totalWatchDurationSec = 0L) },
                users = emptyList(),
            )
    }
}

data class PlaybackHistoryStatsRow(
    val userId: String,
    val mediaType: String,
    val ratingKey: String,
    val title: String,
    val parentTitle: String?,
    val grandparentTitle: String?,
    val thumbPath: String?,
    val librarySectionKey: String?,
    val watchedDurationSec: Int,
    val streamDecision: String,
    val hwTranscode: Boolean,
    val playerPlatform: String?,
    val playerProduct: String?,
    val stoppedAtMs: Long,
    val completionPercent: Double = 0.0,
    val isWatched: Boolean = false,
    val videoDecision: String? = null,
    val audioDecision: String? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val videoResolution: String? = null,
    val playerName: String? = null,
    val startedAtMs: Long = 0L,
    val transcodeVideoCodec: String? = null,
    val transcodeAudioCodec: String? = null,
    val container: String? = null,
    val transcodeContainer: String? = null,
    val subtitleDecision: String? = null,
    val subtitleCodec: String? = null,
    val transcodeVideoResolution: String? = null,
    val audioChannels: Int? = null,
    val transcodeAudioChannels: Int? = null,
    val hdrToneMapped: Boolean = false,
    val serverTranscodeReasons: String? = null,
    val primaryTranscodeCause: String? = null,
    val transcodeCauses: String? = null,
    val serverId: String = "",
    val durationMs: Long = 0L,
    val year: Int? = null,
)

data class OverviewStatsRow(
    val userId: String,
    val mediaType: String,
    val ratingKey: String,
    val title: String,
    val grandparentTitle: String?,
    val thumbPath: String?,
    val watchedDurationSec: Int,
    val streamDecision: String,
    val hwTranscode: Boolean,
    val stoppedAtMs: Long,
)

/** A play with the library item it belongs to, as far as the library cache knows it. */
data class MediaPlayRow(
    val userId: String,
    val mediaType: String,
    val ratingKey: String,
    val title: String,
    val grandparentTitle: String?,
    val year: Int?,
    val thumbPath: String?,
    val sectionKey: String?,
    val grandparentRatingKey: String?,
    val watchedDurationSec: Int,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
)

data class ClientStatsRow(
    val watchedDurationSec: Int,
    val streamDecision: String,
    val videoDecision: String?,
    val audioDecision: String?,
    val subtitleDecision: String?,
    val videoCodec: String?,
    val audioCodec: String?,
    val transcodeVideoCodec: String?,
    val transcodeAudioCodec: String?,
    val container: String?,
    val transcodeContainer: String?,
    val playerProduct: String?,
    val playerName: String?,
    val playerPlatform: String?,
    val mediaType: String? = null,
)

enum class StaleMediaSort {
    SIZE_DESC,
    SIZE_ASC,
    AGE_DESC,
    AGE_ASC,
}

data class StaleMediaItemRecord(
    val item: MediaItemCacheRecord,
    val playCount: Long,
    val lastPlayedAtMs: Long?,
)

data class StaleMediaReportRecord(
    val items: List<StaleMediaItemRecord>,
    val totalStaleCount: Int,
    val totalReclaimableBytes: Long,
    val neverPlayedCount: Int,
)

data class SectionStaleSummaryRecord(
    val serverId: String,
    val sectionKey: String,
    val staleCount: Int,
    val reclaimableBytes: Long,
    val neverPlayedCount: Int,
)

/** Aggregate counts and media totals derived from `media_items_cache` for a single section. */
data class CachedSectionStatsRecord(
    val itemCount: Int,
    val childCount: Int,
    val leafCount: Int,
    val totalSizeBytes: Long,
    val totalDurationMs: Long,
)

data class StorageRoiBucketRecord(
    val serverId: String,
    val sectionKey: String,
    val videoResolution: String?,
    val itemCount: Int,
    val totalSizeBytes: Long,
    val activeSizeBytes: Long,
    val archiveSizeBytes: Long,
    val neverPlayedSizeBytes: Long,
    val dormantSizeBytes: Long,
    val playCount: Long,
    val watchDurationSec: Long,
    val videoTranscodePlayCount: Long,
    val downscaledPlayCount: Long,
)

data class LibrarySectionRecord(
    val serverId: String,
    val sectionKey: String,
    val title: String,
    val sectionType: String,
    val itemCount: Int = 0,
    val childCount: Int = 0,
    val leafCount: Int = 0,
    val totalSizeBytes: Long = 0,
    val totalDurationMs: Long = 0,
    val lastSyncedAtMs: Long? = null,
    val updatedAtMs: Long,
)

data class ExcludedLibraryRecord(
    val serverId: String,
    val sectionKey: String,
    val excludedAtMs: Long,
)

data class LibrarySnapshotRecord(
    val id: String,
    val serverId: String,
    val sectionKey: String,
    val capturedAtMs: Long,
    val itemCount: Int,
    val childCount: Int,
    val leafCount: Int,
    val totalSizeBytes: Long,
    val totalDurationMs: Long,
    val aggregatesJson: String? = null,
)

/** Items added to and removed from a library section during one UTC day. */
data class LibraryGrowthDayRecord(
    val epochDay: Long,
    val added: Long,
    val removed: Long,
    val sizeDeltaBytes: Long,
)

data class MediaItemTechRecord(
    val fileSizeBytes: Long? = null,
    val videoResolution: String? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
)

data class MediaItemEnrichedMetadataRecord(
    val genres: List<String> = emptyList(),
    val directors: List<String> = emptyList(),
    val cast: List<String> = emptyList(),
    val studio: String? = null,
    val metadataSyncedAtMs: Long? = null,
    val providerGuid: String? = null,
    val externalGuids: List<String> = emptyList(),
)

data class MediaItemCacheRecord(
    val serverId: String,
    val ratingKey: String,
    val sectionKey: String,
    val mediaType: String,
    val title: String,
    val parentTitle: String? = null,
    val grandparentTitle: String? = null,
    val year: Int? = null,
    val thumbPath: String? = null,
    val durationMs: Long? = null,
    val tech: MediaItemTechRecord = MediaItemTechRecord(),
    val addedAtMs: Long,
    val updatedAtMs: Long,
    /** The show of an episode, or the artist of a track. Null until a deep scan has seen the item. */
    val grandparentRatingKey: String? = null,
    val genres: List<String> = emptyList(),
    val directors: List<String> = emptyList(),
    val cast: List<String> = emptyList(),
    val studio: String? = null,
    val metadataSyncedAtMs: Long? = null,
    val providerGuid: String? = null,
    val externalGuids: List<String> = emptyList(),
    val grandparentProviderGuid: String? = null,
    val grandparentExternalGuids: List<String> = emptyList(),
    val parentIndex: Int? = null,
    val mediaIndex: Int? = null,
)

/** A show or artist that has items in the library cache. */
data class GrandparentItemRecord(
    val sectionKey: String,
    val title: String,
    val ratingKey: String,
)

data class ShowTargetLookup(
    val preferredServerId: String?,
    val ratingKey: String,
    val title: String,
)

data class MovieTargetLookup(
    val preferredServerId: String?,
    val ratingKey: String,
    val title: String,
    val year: Int? = null,
)

data class TrackTargetLookup(
    val preferredServerId: String?,
    val ratingKey: String,
    val title: String,
    val artist: String? = null,
)

data class ResolvedMediaTarget(
    val serverId: String,
    val ratingKey: String,
    val hasThumb: Boolean = false,
)

data class UserLibraryAccessRecord(
    val serverId: String,
    val externalUserId: String,
    val allLibraries: Boolean = false,
    val sectionKeys: Set<String> = emptySet(),
    val updatedAtMs: Long,
)

data class ResolvedLibraryAccess(
    val allLibrariesServerIds: Set<String> = emptySet(),
    val allowedSections: Set<Pair<String, String>> = emptySet(),
) {
    fun canAccess(
        serverId: String,
        sectionKey: String,
    ): Boolean = serverId in allLibrariesServerIds || (serverId to sectionKey) in allowedSections

    fun hasAnyAccessToServer(serverId: String): Boolean =
        serverId in allLibrariesServerIds || allowedSections.any { it.first == serverId }

    companion object {
        val EMPTY = ResolvedLibraryAccess()
    }
}

data class ReleaseCheckStateRecord(
    val latestVersion: String,
    val latestTagName: String,
    val latestName: String,
    val latestBody: String,
    val latestHtmlUrl: String,
    val latestPublishedAtMs: Long? = null,
    val checkedAtMs: Long,
    val updatedAtMs: Long = checkedAtMs,
)

data class TelemetryStateRecord(
    val installationId: String,
    val lastSentAtMs: Long? = null,
    val lastSentVersion: String? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long = createdAtMs,
)

data class LibraryBundleMemberRefRecord(
    val serverId: String,
    val sectionKey: String,
)

data class LibraryBundleMemberRecord(
    val bundleId: String,
    val serverId: String,
    val sectionKey: String,
    val createdAtMs: Long,
)

data class LibraryBundleRecord(
    val id: String,
    val name: String,
    val sectionType: String,
    val members: List<LibraryBundleMemberRecord>,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

data class BundledLibrarySummaryRecord(
    val bundleId: String,
    val itemCount: Int,
    val childCount: Int,
    val leafCount: Int,
    val totalSizeBytes: Long,
    val totalDurationMs: Long,
    val unmatchedItemCount: Int,
    val lastSyncedAtMs: Long? = null,
)

data class BundleStorageRoiBucketRecord(
    val videoResolution: String?,
    val itemCount: Int,
    val totalSizeBytes: Long,
    val activeSizeBytes: Long,
    val archiveSizeBytes: Long,
    val neverPlayedSizeBytes: Long,
    val dormantSizeBytes: Long,
    val playCount: Long,
    val watchDurationSec: Long,
    val videoTranscodePlayCount: Long,
    val downscaledPlayCount: Long,
)

data class BundleServerWatchShareRecord(
    val serverId: String,
    val sectionKey: String,
    val playCount: Long,
    val watchDurationSec: Long,
    val itemCount: Int,
    val totalSizeBytes: Long,
)

data class BundleStorageRoiQueryResult(
    val buckets: List<BundleStorageRoiBucketRecord>,
    val serverShares: List<BundleServerWatchShareRecord>,
)

data class BundleHygieneSummaryRecord(
    val bundleId: String,
    val staleCount: Int,
    val reclaimableBytes: Long,
    val neverPlayedCount: Int,
)

data class BundledStaleMediaItemRecord(
    val item: MediaItemCacheRecord,
    val serverIds: List<String>,
    val lastPlayedAtMs: Long?,
    val playCount: Long,
)

data class BundledStaleMediaReportRecord(
    val items: List<BundledStaleMediaItemRecord>,
    val totalStaleCount: Int,
    val totalReclaimableBytes: Long,
    val neverPlayedCount: Int,
)

data class BundledRecentMediaItemRecord(
    val item: MediaItemCacheRecord,
    val bundleId: String?,
    val serverIds: List<String>,
)

data class LibraryBundleOverlapPairRecord(
    val serverIdA: String,
    val sectionKeyA: String,
    val serverIdB: String,
    val sectionKeyB: String,
    val sectionType: String,
    val sharedEntityCount: Int,
    val totalEntitiesA: Int,
    val totalEntitiesB: Int,
)

data class CanonicalMediaGuidTargetRecord(
    val serverId: String,
    val ratingKey: String,
    val sectionKey: String?,
    val isLive: Boolean,
    val thumbPath: String?,
)

data class CanonicalMediaGuidMatchRecord(
    val entityId: Long,
    val mediaType: String,
    val title: String,
    val year: Int?,
    val isAvailable: Boolean,
    val guids: List<String>,
    val targets: List<CanonicalMediaGuidTargetRecord>,
)

/**
 * Compact play window and canonical media identity row loaded for Tier-2 semantic cross-server
 * playback deduplication (ADR-004).
 */
data class SemanticDedupPlayRecord(
    val userId: String,
    val mediaEntityId: Long,
    val mediaType: String,
    val title: String,
    val parentIndex: Int?,
    val mediaIndex: Int?,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
)

/**
 * Input descriptor for non-mutating canonical `media_entity_id` lookup matching
 * `history_media_dim.media_entity_id` semantics (movie -> movie entity, episode -> show entity,
 * track -> track entity).
 */
data class CanonicalMediaEntityLookupInput(
    val serverId: String,
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val grandparentTitle: String? = null,
    val year: Int? = null,
    val providerGuid: String? = null,
    val externalGuids: List<String> = emptyList(),
    val grandparentProviderGuid: String? = null,
    val grandparentExternalGuids: List<String> = emptyList(),
)

/**
 * Compact `media_items_cache` projection loaded in bulk for native media server history import
 * hydration (external GUIDs, durations, episode indices, years, artwork paths, and section keys).
 */
data class MediaItemHistoryHydrationRecord(
    val ratingKey: String,
    val sectionKey: String,
    val durationMs: Long? = null,
    val year: Int? = null,
    val thumbPath: String? = null,
    val providerGuid: String? = null,
    val externalGuids: List<String> = emptyList(),
    val grandparentProviderGuid: String? = null,
    val grandparentExternalGuids: List<String> = emptyList(),
    val parentIndex: Int? = null,
    val mediaIndex: Int? = null,
)

/**
 * Specification to upgrade one existing sparse native `playback_history` row ([targetId]) in place
 * with a richer same-server play ([upgradedRecord]) while keeping all 9 rollup tables in sync (ADR-005).
 */
data class PlaybackHistoryUpgrade(
    val targetId: String,
    val upgradedRecord: PlaybackHistoryRecord,
)

/**
 * Specification to remove one duplicate `playback_history` row ([loserId]) only if its paired
 * surviving [keeperId] still exists inside the same write transaction (ADR-005).
 */
data class DuplicateRemovalSpec(
    val loserId: String,
    val keeperId: String,
)

/**
 * Compact projection of an existing sparse native play (`plex-native:` or `jellyfin-native:`) loaded
 * via `idx_playback_history_sparse_native` for ingest-time upgrade matching (ADR-005).
 */
data class SparseUpgradeCandidateRecord(
    val id: String,
    val serverId: String,
    val userId: String,
    val externalImportKey: String,
    val mediaEntityId: Long,
    val mediaType: String,
    val title: String,
    val parentIndex: Int?,
    val mediaIndex: Int?,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
)

/**
 * Compact Pass-1 candidate row streamed per canonical viewer for bounded-memory duplicate
 * reconciliation (ADR-005 §4.1). Carries only boolean telemetry-presence flags (zero codec/player
 * string allocations) and populates [title] only for episodes needing title-fallback matching.
 */
data class ReconcileCandidateRecord(
    val id: String,
    val serverId: String,
    val userId: String,
    val externalImportKey: String?,
    val mediaEntityId: Long,
    val mediaType: String,
    val title: String,
    val parentIndex: Int?,
    val mediaIndex: Int?,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
    val watchedDurationSec: Int,
    val hasCodec: Boolean,
    val hasExplicitDecision: Boolean,
    val hasEnrichedTech: Boolean,
    val hasResolutionOrChannels: Boolean,
    val hasPlayerIdentity: Boolean,
    val hasPlatformOrOrigin: Boolean,
    val playerPlatform: String? = null,
)
