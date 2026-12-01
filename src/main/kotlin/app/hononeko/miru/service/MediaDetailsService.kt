package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.MediaDetailsResponse
import app.hononeko.miru.http.normalizedDisplayName
import app.hononeko.miru.http.toDto
import app.hononeko.miru.http.toResponse
import app.hononeko.miru.persistence.model.MediaPlaySummary
import app.hononeko.miru.persistence.model.ResolvedLibraryAccess
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure

/**
 * Application service serving rich media item details (including series and season context)
 * combined with RBAC-scoped Miru playback history summaries.
 */
@Suppress("LongParameterList")
class MediaDetailsService(
    private val mediaServerAdapter: MediaServerAdapter,
    private val playbackHistoryRepository: PlaybackHistoryRepository,
    private val libraryRepository: LibraryRepository,
    private val sectionAccessChecker: MediaSectionAccessChecker =
        MediaSectionAccessChecker(libraryRepository = libraryRepository, adapter = mediaServerAdapter),
    private val adapterForServer: (suspend (String?) -> MediaServerAdapter?)? = null,
    private val allServerAdaptersProvider: (suspend () -> List<Pair<String?, MediaServerAdapter>>)? = null,
    private val mediaServerRepository: MediaServerRepository? = null,
    /** With [authAccountRepository], names who watched last the way the rest of Miru names them. */
    private val userRepository: UserRepository? = null,
    private val authAccountRepository: AuthAccountRepository? = null,
) {
    suspend fun getMediaDetails(
        principal: MiruPrincipal,
        ratingKey: String,
        serverId: String? = null,
    ): Either<MiruError, MediaDetailsResponse> =
        either {
            ensure(RATING_KEY_REGEX.matches(ratingKey)) {
                MiruError.ValidationError(
                    message = "Invalid media ratingKey",
                    fieldErrors = mapOf("ratingKey" to "must match ^[A-Za-z0-9_-]+$"),
                )
            }

            val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            val preloadedAccess =
                sectionAccessChecker.requireAnyLibraryAccess(principal = principal, ratingKey = ratingKey).bind()
            val fetched =
                fetchDetailsAcrossServers(ratingKey = ratingKey, requestedServerId = normalizedServerId)
            val (resolvedServerId, details) =
                when (fetched) {
                    is Either.Right -> fetched.value
                    is Either.Left -> {
                        val error = fetched.value
                        if (error is MiruError.NotFound && error.resource != MEDIA_SERVER_RESOURCE) {
                            return@either buildArchivedFallback(
                                principal = principal,
                                ratingKey = ratingKey,
                                requestedServerId = normalizedServerId,
                                preloadedAccess = preloadedAccess,
                            ).bind()
                        }
                        raise(error)
                    }
                }

            sectionAccessChecker
                .requireAccessForKnownSection(
                    principal = principal,
                    ratingKey = ratingKey,
                    sectionKey = details.librarySectionId,
                    preloadedAccess = preloadedAccess,
                    serverId = resolvedServerId,
                ).bind()
            val allowedUserIds = principal.scopedMediaUserIds()

            val playSummary =
                playbackHistoryRepository
                    .summarizeByRatingKey(
                        ratingKey = details.ratingKey.ifBlank { ratingKey },
                        allowedUserIds = allowedUserIds,
                        serverId = resolvedServerId,
                    ).bind()
                    .withShownLastWatcher()

            val seriesPlaySummary =
                details.series
                    ?.title
                    ?.takeIf { it.isNotBlank() }
                    ?.let { seriesTitle ->
                        playbackHistoryRepository
                            .summarizeSeriesByTitle(
                                seriesTitle = seriesTitle,
                                allowedUserIds = allowedUserIds,
                                serverId = resolvedServerId,
                            ).bind()
                            .withShownLastWatcher()
                    }

            val effectivePlaySummary =
                if (details.mediaType == MediaType.SHOW && playSummary.totalPlays == 0L && seriesPlaySummary != null) {
                    seriesPlaySummary
                } else {
                    playSummary
                }

            val serverRecord = resolvedServerId?.let { mediaServerRepository?.findById(it)?.getOrNull() }
            details.toResponse(
                playSummary = effectivePlaySummary,
                seriesPlaySummary = seriesPlaySummary,
                server = serverRecord,
            )
        }

    private suspend fun buildArchivedFallback(
        principal: MiruPrincipal,
        ratingKey: String,
        requestedServerId: String?,
        preloadedAccess: ResolvedLibraryAccess?,
    ): Either<MiruError, MediaDetailsResponse> =
        either {
            val allowedUserIds = principal.scopedMediaUserIds()
            val latest =
                playbackHistoryRepository
                    .findLatestByRatingKey(
                        ratingKey = ratingKey,
                        allowedUserIds = allowedUserIds,
                        serverId = requestedServerId,
                    ).bind()
                    ?: raise(
                        MiruError.NotFound(
                            resource = MEDIA_ITEM_RESOURCE,
                            id = ratingKey,
                            message = NOT_AVAILABLE_MESSAGE,
                        ),
                    )

            sectionAccessChecker
                .requireAccessForKnownSection(
                    principal = principal,
                    ratingKey = ratingKey,
                    sectionKey = latest.media.librarySectionKey,
                    preloadedAccess = preloadedAccess,
                    serverId = latest.serverId,
                ).bind()

            val playSummary =
                playbackHistoryRepository
                    .summarizeByRatingKey(
                        ratingKey = latest.media.ratingKey.ifBlank { ratingKey },
                        allowedUserIds = allowedUserIds,
                        serverId = latest.serverId,
                    ).bind()
                    .withShownLastWatcher()

            val seriesPlaySummary =
                if (latest.media.mediaType.equals("episode", ignoreCase = true)) {
                    latest.media.grandparentTitle
                        ?.takeIf { it.isNotBlank() }
                        ?.let { seriesTitle ->
                            playbackHistoryRepository
                                .summarizeSeriesByTitle(
                                    seriesTitle = seriesTitle,
                                    allowedUserIds = allowedUserIds,
                                    serverId = latest.serverId,
                                ).bind()
                                .withShownLastWatcher()
                        }
                } else {
                    null
                }

            val serverRecord = mediaServerRepository?.findById(latest.serverId)?.getOrNull()
            val sectionTitle =
                latest.media.librarySectionKey
                    ?.takeIf { it.isNotBlank() }
                    ?.let { libraryRepository.findSection(latest.serverId, it).getOrNull()?.title }

            MediaDetailsResponse(
                serverId = latest.serverId,
                serverName = serverRecord?.name?.normalizedDisplayName(),
                serverType = serverRecord?.serverType?.lowercase(),
                ratingKey = latest.media.ratingKey.ifBlank { ratingKey },
                mediaType = latest.media.mediaType.lowercase(),
                title = latest.media.title,
                year = latest.media.year,
                durationMs = latest.media.durationMs.takeIf { it > 0L },
                librarySectionKey = latest.media.librarySectionKey,
                librarySectionTitle = sectionTitle,
                parentTitle = latest.media.parentTitle,
                grandparentTitle = latest.media.grandparentTitle,
                parentIndex = latest.media.parentIndex,
                mediaIndex = latest.media.mediaIndex,
                playSummary = playSummary.toDto(),
                seriesPlaySummary = seriesPlaySummary?.toDto(),
                removedFromServer = true,
            )
        }

    private suspend fun fetchDetailsAcrossServers(
        ratingKey: String,
        requestedServerId: String?,
    ): Either<MiruError, Pair<String?, MediaItemDetails>> =
        either {
            if (requestedServerId != null) {
                val adapter =
                    if (adapterForServer != null) {
                        adapterForServer(requestedServerId)
                            ?: raise(MiruError.NotFound(resource = MEDIA_SERVER_RESOURCE, id = requestedServerId))
                    } else {
                        mediaServerAdapter
                    }
                return@either requestedServerId to adapter.fetchMediaDetails(ratingKey).bind()
            }

            if (adapterForServer != null) {
                val dbServerIds =
                    libraryRepository
                        .findSectionKeysByRatingKey(ratingKey)
                        .getOrNull()
                        .orEmpty()
                        .map { it.first }
                        .distinct()
                for (dbServerId in dbServerIds) {
                    val candidateAdapter = adapterForServer(dbServerId) ?: continue
                    val result = candidateAdapter.fetchMediaDetails(ratingKey)
                    if (result is Either.Right) {
                        return@either dbServerId to result.value
                    }
                }
            }

            val candidates =
                allServerAdaptersProvider?.invoke()?.takeIf { it.isNotEmpty() }
                    ?: listOf(null to mediaServerAdapter)
            var lastError: MiruError? = null
            var nonNotFoundError: MiruError? = null
            for ((candidateServerId, candidateAdapter) in candidates) {
                when (val result = candidateAdapter.fetchMediaDetails(ratingKey)) {
                    is Either.Right -> return@either candidateServerId to result.value
                    is Either.Left -> {
                        lastError = result.value
                        if (result.value !is MiruError.NotFound && nonNotFoundError == null) {
                            nonNotFoundError = result.value
                        }
                    }
                }
            }
            raise(nonNotFoundError ?: lastError ?: MiruError.NotFound(resource = MEDIA_ITEM_RESOURCE, id = ratingKey))
        }

    /** Names who watched last by their person's name; the repository's own name stays when that lookup fails. */
    private suspend fun MediaPlaySummary.withShownLastWatcher(): MediaPlaySummary {
        val userId = lastWatchedUserId ?: return this
        val users = userRepository ?: return this
        val shownName =
            ViewerIdentityResolver
                .resolveShownNames(users, authAccountRepository, listOf(userId))
                .getOrNull()
                ?.get(userId)
                ?: return this
        return copy(lastWatchedUsername = shownName)
    }

    companion object {
        private val RATING_KEY_REGEX = Regex("^[A-Za-z0-9_-]+$")
        private const val MEDIA_SERVER_RESOURCE = "Media server"
        private const val MEDIA_ITEM_RESOURCE = "Media item"
        private const val NOT_AVAILABLE_MESSAGE = "This media item is no longer available on the server."
    }
}
