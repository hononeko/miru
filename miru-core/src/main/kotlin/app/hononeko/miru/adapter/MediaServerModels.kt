package app.hononeko.miru.adapter

import java.util.Locale

enum class MediaType {
    MOVIE,
    EPISODE,
    SEASON,
    SHOW,
    ARTIST,
    ALBUM,
    TRACK,
    CLIP,
    LIVE_TV,
    UNKNOWN,
}

enum class StreamDecision {
    DIRECT_PLAY,
    DIRECT_STREAM,
    TRANSCODE,
}

enum class PlaybackState {
    PLAYING,
    PAUSED,
    BUFFERING,
    STOPPED,
}

enum class StreamLocation {
    LAN,
    WAN,
}

enum class LibrarySectionType {
    MOVIE,
    SHOW,
    ARTIST,
    PHOTO,
    OTHER,
}

enum class LibraryItemType {
    MOVIE,
    SHOW,
    SEASON,
    EPISODE,
    ARTIST,
    ALBUM,
    TRACK,
}

data class ServerIdentity(
    val machineIdentifier: String,
    val friendlyName: String,
    val version: String,
    val platform: String? = null,
)

/** Minimal server identity and optional public URL exposed by media server runtimes and the registry. */
data class ServerSummary(
    val id: String,
    val name: String? = null,
    val externalUrl: String? = null,
)

/** Outcome of a single active-session reconciliation poll against a media server. */
data class ReconcileHealthSignal(
    val reachable: Boolean,
    val errorMessage: String? = null,
    val timestampMs: Long,
    val serverId: String? = null,
)

/** WebSocket / real-time connection state signal emitted by a media server runtime. */
data class RealtimeConnectionSignal(
    val connected: Boolean,
    val stateLabel: String,
    val timestampMs: Long,
    val serverId: String? = null,
    val reconnectAttempt: Int = 0,
)

data class StreamMedia(
    val ratingKey: String,
    val mediaType: MediaType,
    val title: String,
    val parentTitle: String? = null,
    val grandparentTitle: String? = null,
    val parentIndex: Int? = null,
    val index: Int? = null,
    val year: Int? = null,
    val durationMs: Long? = null,
    val thumbPath: String? = null,
    val grandparentThumbPath: String? = null,
    val artPath: String? = null,
    val librarySectionId: String? = null,
    val providerGuid: String? = null,
    val externalGuids: List<String> = emptyList(),
    val grandparentProviderGuid: String? = null,
    val grandparentExternalGuids: List<String> = emptyList(),
)

/**
 * Explicit identity model distinguishing an authenticated media-server user from an anonymous
 * Live TV / proxy client stream (such as Dispatcharr viewers identified only by player/IP metadata).
 */
sealed interface ViewerIdentity {
    val storageExternalId: String
    val displayName: String
    val thumbUrl: String?

    data class Authenticated(
        val externalUserId: String,
        val username: String,
        override val thumbUrl: String? = null,
    ) : ViewerIdentity {
        override val storageExternalId: String
            get() = externalUserId

        override val displayName: String
            get() = username
    }

    data class AnonymousClient(
        val clientKey: String,
        val displayLabel: String,
    ) : ViewerIdentity {
        override val storageExternalId: String
            get() = "$ANONYMOUS_EXTERNAL_ID_PREFIX$clientKey"

        override val displayName: String
            get() = displayLabel

        override val thumbUrl: String?
            get() = null
    }

    companion object {
        const val ANONYMOUS_EXTERNAL_ID_PREFIX = "client:"
        private val NON_SLUG_CHARS_REGEX = Regex("""[^a-z0-9]+""")

        fun isAnonymousStorageId(externalUserId: String): Boolean =
            externalUserId.startsWith(ANONYMOUS_EXTERNAL_ID_PREFIX)

        fun fromStorage(
            externalUserId: String,
            username: String,
            thumbUrl: String? = null,
        ): ViewerIdentity =
            if (isAnonymousStorageId(externalUserId)) {
                AnonymousClient(
                    clientKey = externalUserId.removePrefix(ANONYMOUS_EXTERNAL_ID_PREFIX).ifBlank { "unknown" },
                    displayLabel = username,
                )
            } else {
                Authenticated(
                    externalUserId = externalUserId,
                    username = username,
                    thumbUrl = thumbUrl,
                )
            }

        fun fromClientProduct(product: String): AnonymousClient {
            val label = product.trim().ifEmpty { "IPTV Client" }
            val slug =
                NON_SLUG_CHARS_REGEX
                    .replace(label.lowercase(Locale.ROOT), "_")
                    .trim('_')
                    .ifEmpty { "unknown" }
            return AnonymousClient(clientKey = slug, displayLabel = label)
        }
    }
}

data class StreamUser(
    val externalId: String,
    val username: String,
    val thumbUrl: String? = null,
    val identity: ViewerIdentity = ViewerIdentity.fromStorage(externalId, username, thumbUrl),
) {
    val isAnonymous: Boolean
        get() = identity is ViewerIdentity.AnonymousClient

    companion object {
        fun fromIdentity(identity: ViewerIdentity): StreamUser =
            StreamUser(
                externalId = identity.storageExternalId,
                username = identity.displayName,
                thumbUrl = identity.thumbUrl,
                identity = identity,
            )
    }
}

data class StreamPlayer(
    val machineIdentifier: String,
    val product: String,
    val platform: String? = null,
    val device: String? = null,
    val title: String? = null,
    val address: String? = null,
    val location: StreamLocation,
    val isLocal: Boolean,
)

data class StreamTechnicalInfo(
    val decision: StreamDecision,
    val videoDecision: StreamDecision? = null,
    val audioDecision: StreamDecision? = null,
    val isHwTranscode: Boolean = false,
    val videoCodec: String? = null,
    val transcodeVideoCodec: String? = null,
    val audioCodec: String? = null,
    val transcodeAudioCodec: String? = null,
    val container: String? = null,
    val transcodeContainer: String? = null,
    val subtitleDecision: String? = null,
    val subtitleCodec: String? = null,
    val videoResolution: String? = null,
    val transcodeVideoResolution: String? = null,
    val audioChannels: Int? = null,
    val transcodeAudioChannels: Int? = null,
    val hdrToneMapped: Boolean = false,
    val serverTranscodeReasons: List<String> = emptyList(),
    val bitrateKbps: Int? = null,
    val transcodeProgress: Double? = null,
    val transcodeSpeed: Double? = null,
)

/**
 * A stream as currently listed by the media server.
 *
 * [sessionId] is the server's own ID of the playback session, the only one it accepts to terminate the stream.
 * It is null when the server does not report one; [sessionKey] is never a substitute for it.
 */
data class ActiveStreamSnapshot(
    val sessionId: String? = null,
    val sessionKey: String? = null,
    val state: PlaybackState,
    val viewOffsetMs: Long,
    val media: StreamMedia,
    val user: StreamUser,
    val player: StreamPlayer,
    val technical: StreamTechnicalInfo,
) {
    val viewer: ViewerIdentity
        get() = user.identity
}

data class MediaUser(
    val externalId: String,
    val username: String,
    val displayName: String,
    val email: String? = null,
    val thumbUrl: String? = null,
    val isAdmin: Boolean = false,
)

/**
 * Users returned by [MediaServerAdapter.fetchUserRoster]. [complete] is true when everyone who has access to the server is
 * in [users], so a known user who is missing has lost access.
 */
data class MediaUserRoster(
    val users: List<MediaUser>,
    val complete: Boolean,
)

data class MediaUserLibraryAccess(
    val externalUserId: String,
    val allLibraries: Boolean,
    val sectionKeys: Set<String> = emptySet(),
)

data class LibrarySectionInfo(
    val sectionKey: String,
    val title: String,
    val type: LibrarySectionType,
    val count: Int? = null,
)

data class LibraryItemInfo(
    val ratingKey: String,
    val sectionKey: String,
    val mediaType: MediaType,
    val title: String,
    val parentTitle: String? = null,
    val grandparentTitle: String? = null,
    val year: Int? = null,
    val thumbPath: String? = null,
    val durationMs: Long? = null,
    val fileSizeBytes: Long? = null,
    val videoResolution: String? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val addedAtEpochSeconds: Long? = null,
    /** The show of an episode, or the artist of a track. */
    val grandparentRatingKey: String? = null,
    val genres: List<String> = emptyList(),
    val directors: List<String> = emptyList(),
    val cast: List<String> = emptyList(),
    val studio: String? = null,
    val providerGuid: String? = null,
    val externalGuids: List<String> = emptyList(),
    val grandparentProviderGuid: String? = null,
    val grandparentExternalGuids: List<String> = emptyList(),
    val parentIndex: Int? = null,
    val index: Int? = null,
)

data class LibraryItemsPage(
    val totalSize: Int,
    val offset: Int,
    val items: List<LibraryItemInfo>,
)

/**
 * One page of catalog items returned by [LibraryCatalogCapability.fetchLibraryItemsPage] or
 * [LibraryCatalogCapability.fetchRecentLibraryItemsPage].
 *
 * [nextCursor] is an opaque adapter-owned token for sequential iteration, or `null` when no more
 * pages remain. [totalSize] is populated when the upstream server exposes an exact count cheaply
 * and `null` on cursor-native servers.
 */
data class LibraryCursorPage(
    val items: List<LibraryItemInfo>,
    val nextCursor: String? = null,
    val totalSize: Int? = null,
)

/**
 * Section item/child/leaf counts (`movies`, `shows/seasons/episodes`, or `artists/albums/tracks`).
 */
data class LibrarySectionCounts(
    val itemCount: Int,
    val childCount: Int,
    val leafCount: Int,
) {
    val isNonEmpty: Boolean
        get() = itemCount > 0 || childCount > 0 || leafCount > 0
}

data class MediaTechnicalSpecs(
    val videoResolution: String? = null,
    val videoCodec: String? = null,
    val videoProfile: String? = null,
    val audioCodec: String? = null,
    val audioChannels: Int? = null,
    val container: String? = null,
    val bitrateKbps: Int? = null,
    val fileSizeBytes: Long? = null,
    val subtitleLanguages: List<String> = emptyList(),
    val isHdr: Boolean = false,
)

data class SeriesOverviewInfo(
    val ratingKey: String,
    val title: String,
    val year: Int? = null,
    val studio: String? = null,
    val contentRating: String? = null,
    val summary: String? = null,
    val genres: List<String> = emptyList(),
    val seasonCount: Int? = null,
    val episodeCount: Int? = null,
    val hasThumb: Boolean = false,
    val externalGuids: List<String> = emptyList(),
)

data class SeasonDetailsInfo(
    val ratingKey: String,
    val title: String,
    val seasonIndex: Int? = null,
    val year: Int? = null,
    val summary: String? = null,
    val episodeCount: Int? = null,
    val currentEpisodeIndex: Int? = null,
    val hasThumb: Boolean = false,
)

data class MediaItemDetails(
    val ratingKey: String,
    val mediaType: MediaType,
    val title: String,
    val year: Int? = null,
    val originallyAvailableAt: String? = null,
    val durationMs: Long? = null,
    val contentRating: String? = null,
    val studio: String? = null,
    val summary: String? = null,
    val genres: List<String> = emptyList(),
    val directors: List<String> = emptyList(),
    val librarySectionId: String? = null,
    val librarySectionTitle: String? = null,
    val addedAtEpochSeconds: Long? = null,
    val parentRatingKey: String? = null,
    val grandparentRatingKey: String? = null,
    val parentTitle: String? = null,
    val grandparentTitle: String? = null,
    val parentIndex: Int? = null,
    val index: Int? = null,
    val childCount: Int? = null,
    val leafCount: Int? = null,
    val viewedLeafCount: Int? = null,
    val thumbPath: String? = null,
    val artPath: String? = null,
    val technical: MediaTechnicalSpecs? = null,
    val series: SeriesOverviewInfo? = null,
    val season: SeasonDetailsInfo? = null,
    val externalGuids: List<String> = emptyList(),
)

data class ArtworkData(
    val bytes: ByteArray,
    val contentType: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ArtworkData) return false
        return bytes.contentEquals(other.bytes) && contentType == other.contentType
    }

    override fun hashCode(): Int = 31 * bytes.contentHashCode() + contentType.hashCode()

    override fun toString(): String = "ArtworkData(size=${bytes.size}, contentType=$contentType)"
}

sealed interface MediaServerEvent {
    data class PlayingEvent(
        val sessionKey: String,
        val ratingKey: String? = null,
        val state: PlaybackState,
        val viewOffsetMs: Long? = null,
        val clientIdentifier: String? = null,
    ) : MediaServerEvent

    data class TimelineEvent(
        val itemId: String,
        val sectionId: String? = null,
        val itemType: LibraryItemType? = null,
        val title: String? = null,
        val state: Int? = null,
        val metadataState: String? = null,
    ) : MediaServerEvent

    data class ActivityEvent(
        val uuid: String,
        val event: String,
        val type: String? = null,
        val title: String? = null,
        val subtitle: String? = null,
        val progress: Double? = null,
    ) : MediaServerEvent

    /**
     * Signals that active playback sessions may have changed without supplying per-session delta
     * state (e.g., Navidrome's `/api/events` `nowPlayingCount` SSE frame), triggering a debounced
     * reconciliation poll rather than forging synthetic [PlayingEvent]s.
     */
    data class SessionsInvalidated(
        val reason: String? = null,
    ) : MediaServerEvent
}

/**
 * Optional player/client metadata on a [MediaServerHistoryEntry] where network location and device
 * details may be partially unknown (e.g. Plex `/devices`, Silo rows without `route_facts_recorded`).
 */
data class MediaServerHistoryPlayer(
    val name: String? = null,
    val product: String? = null,
    val platform: String? = null,
    val platformVersion: String? = null,
    val machineIdentifier: String? = null,
    val ipAddress: String? = null,
    val location: StreamLocation? = null,
)

/**
 * Single historical play (or skipped timestamp-less played item) returned by
 * [MediaServerAdapter.fetchPlaybackHistory].
 */
data class MediaServerHistoryEntry(
    val sourcePlayId: String? = null,
    val userExternalId: String,
    val userName: String? = null,
    val media: StreamMedia,
    val player: MediaServerHistoryPlayer? = null,
    val technical: StreamTechnicalInfo? = null,
    val startedAtMs: Long? = null,
    val stoppedAtMs: Long? = null,
    val viewOffsetMs: Long = 0L,
    val watchedDurationSec: Int? = null,
    val pausedDurationSec: Int = 0,
    val reportedCompletionPercent: Double? = null,
    val reportedWatched: Boolean? = null,
    val missingTimestamp: Boolean = false,
    /**
     * True when the server actually measured session playback duration (e.g. Silo's
     * `admin_playback_history`), so Miru's `minPlayDurationSeconds` filter can drop accidental
     * 0-second/aborted plays in parity with live tracking. Point-in-time sources (Plex/Jellyfin)
     * leave this `false`.
     */
    val hasMeasuredDuration: Boolean = false,
)

/**
 * One page of historical plays returned by [MediaServerAdapter.fetchPlaybackHistory].
 */
data class MediaServerHistoryPage(
    val items: List<MediaServerHistoryEntry>,
    val nextCursor: String? = null,
    val totalEstimated: Int? = null,
    val skippedExcludedLibrary: Int = 0,
    val skippedUnsupportedMedia: Int = 0,
)
