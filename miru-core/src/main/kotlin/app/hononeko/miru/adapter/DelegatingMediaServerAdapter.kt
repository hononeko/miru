package app.hononeko.miru.adapter

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.atomic.AtomicReference

/**
 * Thread-safe delegating [MediaServerAdapter] with a stable [events] flow so downstream consumers
 * ([app.hononeko.miru.session.SessionStateEngine], [app.hononeko.miru.library.LibraryStatsCollector],
 * SSE routes) stay subscribed across hot-reloads.
 */
class DelegatingMediaServerAdapter(
    initialDelegate: MediaServerAdapter? = null,
    override val serverType: String = DEFAULT_SERVER_TYPE,
    private val defaultCapabilities: MediaServerCapabilities = MediaServerCapabilities.FULL,
) : MediaServerAdapter {
    private val delegateRef = AtomicReference<MediaServerAdapter?>(initialDelegate)

    override val capabilities: MediaServerCapabilities
        get() = delegateRef.get()?.capabilities ?: defaultCapabilities
    private val _events =
        MutableSharedFlow<MediaServerEvent>(
            extraBufferCapacity = EVENT_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    fun setDelegate(adapter: MediaServerAdapter?) {
        delegateRef.set(adapter)
    }

    fun currentDelegate(): MediaServerAdapter? = delegateRef.get()

    suspend fun emitEvent(event: MediaServerEvent) {
        _events.emit(event)
    }

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        withDelegate { it.checkHealth() }

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
        withDelegate { it.fetchActiveSessions() }

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> =
        withDelegate { it.fetchUsers() }

    override suspend fun fetchUserRoster(): Either<MiruError, MediaUserRoster> =
        withDelegate { it.fetchUserRoster() }

    override suspend fun fetchUserLibraryAccess(): Either<MiruError, List<MediaUserLibraryAccess>> =
        withDelegate { it.fetchUserLibraryAccess() }

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> =
        withDelegate { it.fetchLibrarySections() }

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> =
        withDelegate { it.fetchLibraryCount(sectionKey, itemType) }

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> =
        withDelegate { it.fetchLibraryItems(sectionKey, start, size, itemType) }

    override suspend fun fetchRecentLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> =
        withDelegate { it.fetchRecentLibraryItems(sectionKey, start, size, itemType) }

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
        withDelegate { it.fetchMediaDetails(ratingKey) }

    override suspend fun fetchMediaChildren(
        ratingKey: String,
        allLeaves: Boolean,
    ): Either<MiruError, List<MediaItemDetails>> =
        withDelegate { it.fetchMediaChildren(ratingKey, allLeaves) }

    override suspend fun fetchMediaSectionKey(ratingKey: String): Either<MiruError, String?> =
        withDelegate { it.fetchMediaSectionKey(ratingKey) }

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = delegateRef.get()?.mediaArtworkPath(ratingKey, isBackdrop)

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> =
        withDelegate { it.fetchArtwork(path, width, height) }

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
        options: ArtworkFetchOptions,
    ): Either<MiruError, ArtworkData> =
        withDelegate { it.fetchArtwork(path, width, height, options) }

    override suspend fun fetchScaledImage(
        source: String,
        maxDimension: Int,
    ): Either<MiruError, ArtworkData> = withDelegate { it.fetchScaledImage(source, maxDimension) }

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> =
        withDelegate { it.terminateSession(sessionId, reason) }

    override suspend fun probePlaybackHistoryAvailability(): Either<MiruError, Unit> =
        withDelegate { it.probePlaybackHistoryAvailability() }

    override suspend fun fetchPlaybackHistory(
        cursor: String?,
        pageSize: Int,
        sinceMs: Long?,
        excludedSectionKeys: Set<String>,
        allowedExternalUserIds: Set<String>?,
    ): Either<MiruError, MediaServerHistoryPage> =
        withDelegate {
            it.fetchPlaybackHistory(
                cursor = cursor,
                pageSize = pageSize,
                sinceMs = sinceMs,
                excludedSectionKeys = excludedSectionKeys,
                allowedExternalUserIds = allowedExternalUserIds,
            )
        }

    override fun events(): Flow<MediaServerEvent> = _events.asSharedFlow()

    private inline fun <T> withDelegate(block: (MediaServerAdapter) -> Either<MiruError, T>): Either<MiruError, T> {
        val current = delegateRef.get() ?: return notConfiguredError().left()
        return block(current)
    }

    private fun notConfiguredError(): MiruError.UpstreamUnavailable =
        MiruError.UpstreamUnavailable(
            provider = serverType,
            message =
                if (serverType == DEFAULT_SERVER_TYPE) {
                    "Plex server is not configured"
                } else {
                    "Media server ($serverType) is not configured"
                },
        )

    private companion object {
        const val DEFAULT_SERVER_TYPE = "plex"
        const val EVENT_BUFFER_CAPACITY = 256
    }
}
