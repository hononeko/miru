package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaDetailsCapability
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerExternalUrl
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.MediaRatingKey
import app.hononeko.miru.domain.TenantScope
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaPlayMatchCriteria
import app.hononeko.miru.persistence.model.MediaPlaySummary
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.ResolvedLibraryAccess
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryAccessRepository
import app.hononeko.miru.persistence.repository.LibraryCatalogRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.identity.ViewerIdentityResolver
import app.hononeko.miru.identity.ViewerIdentityResolver.withShownName
import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import arrow.core.raise.ensure
import app.hononeko.miru.access.MediaSectionAccessChecker
import app.hononeko.miru.persistence.repository.resolveOptionalServerId

internal const val MEDIA_SERVER_RESOURCE = "Media server"
private const val MEDIA_ITEM_RESOURCE = "Media item"
private const val NOT_AVAILABLE_MESSAGE = "This media item is no longer available on the server."
private const val RECENT_PLAYS_LIMIT = 5

/**
 * Lightweight resolved media item target after RBAC/section access checks and archived fallback,
 * before computing expensive play summaries, recent plays, series rollups, or Seerr provenance.
 */
sealed interface AccessibleMediaTarget {
    val serverId: String?
    val server: MediaServerRecord?
    val ratingKey: String
    val mediaType: String
    val title: String
    val removedFromServer: Boolean

    data class Live(
        val resolvedServerId: String?,
        override val server: MediaServerRecord?,
        val details: MediaItemDetails,
    ) : AccessibleMediaTarget {
        override val serverId: String? get() = server?.id
        override val ratingKey: String get() = details.ratingKey
        override val mediaType: String get() = details.mediaType.name.lowercase()
        override val title: String get() = details.title
        override val removedFromServer: Boolean get() = false
    }

    data class Archived(
        val latest: PlaybackHistoryRecord,
        override val server: MediaServerRecord?,
        val preloadedAccess: ResolvedLibraryAccess?,
        private val fallbackRatingKey: String,
    ) : AccessibleMediaTarget {
        override val serverId: String get() = latest.serverId
        override val ratingKey: String get() = latest.media.ratingKey.ifBlank { fallbackRatingKey }
        override val mediaType: String get() = latest.media.mediaType.lowercase()
        override val title: String get() = latest.media.title
        override val removedFromServer: Boolean get() = true
    }
}

/**
 * Resolves live and archived media item details enriched with RBAC-scoped playback summaries,
 * recent plays, series context, and optional Seerr context.
 */
class MediaDetailsQueryService(
    private val adapterResolver: ServerAdapterResolver,
    private val playbackHistoryRepository: HistoryReadRepository,
    private val libraryCatalogRepository: LibraryCatalogRepository,
    private val libraryAccessRepository: LibraryAccessRepository,
    private val mediaGraphReadRepository: MediaGraphReadRepository,
    private val sectionAccessChecker: MediaSectionAccessChecker,
    private val mediaServerRepository: MediaServerRepository? = null,
    private val userRepository: UserRepository? = null,
    private val authAccountRepository: AuthAccountRepository? = null,
    private val seerrContextResolver: MediaSeerrContextResolver? = null,
    private val reportedIssueQueryService: ReportedIssueQueryService? = null,
    private val featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
) {
    /**
     * Resolves an accessible live or archived media target (including RBAC section checks,
     * recycled-key fallback, and media feature gating) without loading recent plays, series
     * rollups, or Seerr context. Used directly by [MediaItemStatsService].
     */
    suspend fun resolveAccessibleMediaTarget(
        principal: MiruPrincipal,
        ratingKey: String,
        serverId: String? = null,
        archivedOnly: Boolean = false,
    ): Either<MiruError, AccessibleMediaTarget> =
        either {
            ensure(MediaRatingKey.isValid(ratingKey)) {
                MiruError.ValidationError(
                    message = "Invalid media ratingKey",
                    fieldErrors = mapOf("ratingKey" to MediaRatingKey.VALIDATION_HINT),
                )
            }

            val normalizedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            if (!principal.isAdmin() && principal.linkedMediaUserIds.isEmpty()) {
                raise(MiruError.Forbidden("Access to media '$ratingKey' is forbidden"))
            }

            val preloadedAccess =
                when (val accessResult = sectionAccessChecker.requireAnyLibraryAccess(principal = principal, ratingKey = ratingKey)) {
                    is Either.Right -> accessResult.value
                    is Either.Left -> {
                        if (accessResult.value is MiruError.Forbidden) {
                            if (sectionAccessChecker.hasOwnLiveTvAccess(principal, ratingKey, normalizedServerId)) {
                                ResolvedLibraryAccess.EMPTY
                            } else {
                                val archived =
                                    tryArchivedTargetWithoutLiveAccess(
                                        principal = principal,
                                        ratingKey = ratingKey,
                                        requestedServerId = normalizedServerId,
                                    ).bind()
                                if (archived != null) {
                                    return@either archived
                                }
                                raise(accessResult.value)
                            }
                        } else {
                            raise(accessResult.value)
                        }
                    }
                }
            tryEarlyArchivedTargetOrRejectServer(
                principal = principal,
                ratingKey = ratingKey,
                requestedServerId = normalizedServerId,
                archivedOnly = archivedOnly,
                preloadedAccess = preloadedAccess,
            ).bind()?.let { return@either it }

            val fetched =
                fetchMediaDetailsAcrossServers(
                    adapterResolver = adapterResolver,
                    libraryAccessRepository = libraryAccessRepository,
                    sectionAccessChecker = sectionAccessChecker,
                    mediaServerRepository = mediaServerRepository,
                    principal = principal,
                    ratingKey = ratingKey,
                    requestedServerId = normalizedServerId,
                    preloadedAccess = preloadedAccess,
                )
            val (resolvedServerId, details) =
                when (fetched) {
                    is Either.Right -> fetched.value
                    is Either.Left ->
                        return@either handleFetchTargetError(
                            error = fetched.value,
                            principal = principal,
                            ratingKey = ratingKey,
                            requestedServerId = normalizedServerId,
                            preloadedAccess = preloadedAccess,
                        ).bind()
                }

            val recycledFallback =
                maybeArchivedTargetForRecycledKey(
                    principal = principal,
                    ratingKey = ratingKey,
                    resolvedServerId = resolvedServerId,
                    details = details,
                    preloadedAccess = preloadedAccess,
                ).bind()
            if (recycledFallback != null) {
                return@either recycledFallback
            }

            sectionAccessChecker
                .requireAccessForKnownSection(
                    principal = principal,
                    ratingKey = ratingKey,
                    sectionKey = details.librarySectionId,
                    preloadedAccess = preloadedAccess,
                    serverId = resolvedServerId,
                ).bind()
            if (!featurePolicy.isSessionMediaTypeAllowed(details.mediaType)) {
                raise(disabledMediaTypeConflict(details.mediaType))
            }
            val serverRecord = resolvedServerId?.let { mediaServerRepository?.findById(it)?.getOrNull() }
            AccessibleMediaTarget.Live(
                resolvedServerId = resolvedServerId,
                server = serverRecord,
                details = details,
            )
        }

    suspend fun getMediaDetails(
        principal: MiruPrincipal,
        ratingKey: String,
        serverId: String? = null,
        archivedOnly: Boolean = false,
    ): Either<MiruError, MediaDetailsResult> =
        either {
            when (
                val target =
                    resolveAccessibleMediaTarget(
                        principal = principal,
                        ratingKey = ratingKey,
                        serverId = serverId,
                        archivedOnly = archivedOnly,
                    ).bind()
            ) {
                is AccessibleMediaTarget.Live ->
                    buildLiveMediaDetailsResult(
                        principal = principal,
                        ratingKey = ratingKey,
                        resolvedServerId = target.resolvedServerId,
                        details = target.details,
                        serverRecord = target.server,
                    ).bind()

                is AccessibleMediaTarget.Archived ->
                    buildArchivedResponse(
                        principal = principal,
                        ratingKey = ratingKey,
                        latest = target.latest,
                        tenantScope = principal.tenantScope(),
                        preloadedAccess = target.preloadedAccess,
                        serverRecord = target.server,
                    ).bind()
            }
        }

    private suspend fun buildLiveMediaDetailsResult(
        principal: MiruPrincipal,
        ratingKey: String,
        resolvedServerId: String?,
        details: MediaItemDetails,
        serverRecord: MediaServerRecord?,
    ): Either<MiruError, MediaDetailsResult.Live> =
        either {
            val tenantScope = principal.tenantScope()
            val matchCriteria = buildLiveMediaMatchCriteria(details = details, fallbackRatingKey = ratingKey)
            val playResult =
                playbackHistoryRepository
                    .summarizeAndListRecent(
                        criteria = matchCriteria,
                        tenantScope = tenantScope,
                        serverId = resolvedServerId,
                        recentLimit = RECENT_PLAYS_LIMIT,
                    ).bind()

            val recentPlayUsers = resolveRecentPlayUsers(playResult.recentPlays).bind()
            val effectivePlaySummary = playResult.summary.withShownLastWatcher(recentPlayUsers)
            val recentPlays =
                playResult.recentPlays.map { record ->
                    MediaRecentPlayEntry(record = record, user = recentPlayUsers[record.userId])
                }

            val seriesPlaySummary =
                if (details.mediaType == MediaType.SHOW) {
                    details.series?.title?.takeIf { it.isNotBlank() }?.let { effectivePlaySummary }
                } else {
                    details.series
                        ?.title
                        ?.takeIf { it.isNotBlank() }
                        ?.let { seriesTitle ->
                            playbackHistoryRepository
                                .summarizeSeriesByTitle(
                                    seriesTitle = seriesTitle,
                                    tenantScope = tenantScope,
                                    serverId = resolvedServerId,
                                ).bind()
                                .withShownLastWatcher(recentPlayUsers)
                        }
                }

            val seerrContext =
                seerrContextResolver?.resolveForLive(
                    principal = principal,
                    serverId = resolvedServerId,
                    details = details,
                    fallbackRatingKey = ratingKey,
                )
            val reportedIssuesContext =
                if (principal.isAdmin()) {
                    reportedIssueQueryService?.findOpenIssuesForLiveMedia(
                        principal = principal,
                        serverId = resolvedServerId,
                        details = details,
                        fallbackRatingKey = ratingKey,
                    )
                } else {
                    null
                }
            MediaDetailsResult.Live(
                details = details,
                playSummary = effectivePlaySummary,
                seriesPlaySummary = seriesPlaySummary,
                recentPlays = recentPlays,
                server = serverRecord,
                externalUrl = resolveMediaExternalUrl(adapterResolver, serverRecord, details.ratingKey),
                seerr = seerrContext,
                reportedIssues = reportedIssuesContext,
            )
        }

    /**
     * Serves a linked viewer's own archived watch stats when they have no current live library shares
     * (e.g. revoked shares or missing access sync), without touching upstream servers or exposing an
     * existence oracle for items they have not watched.
     */
    private suspend fun tryArchivedTargetWithoutLiveAccess(
        principal: MiruPrincipal,
        ratingKey: String,
        requestedServerId: String?,
    ): Either<MiruError, AccessibleMediaTarget.Archived?> =
        either {
            val tenantScope = principal.tenantScope()
            val latest =
                playbackHistoryRepository
                    .findLatestByRatingKey(
                        ratingKey = ratingKey,
                        tenantScope = tenantScope,
                        serverId = requestedServerId,
                    ).bind()
                    ?: return@either null

            val knownMissing =
                mediaGraphReadRepository
                    .findMediaAvailability(setOf(latest.serverId to ratingKey))
                    .bind()[latest.serverId to ratingKey] == false
            if (!knownMissing) {
                return@either null
            }

            toArchivedTarget(
                ratingKey = ratingKey,
                latest = latest,
                preloadedAccess = ResolvedLibraryAccess.EMPTY,
            )
        }

    private suspend fun maybeArchivedTargetForRecycledKey(
        principal: MiruPrincipal,
        ratingKey: String,
        resolvedServerId: String?,
        details: MediaItemDetails,
        preloadedAccess: ResolvedLibraryAccess?,
    ): Either<MiruError, AccessibleMediaTarget.Archived?> =
        either {
            val tenantScope = principal.tenantScope()
            if (details.mediaType == MediaType.CLIP || details.mediaType == MediaType.UNKNOWN) {
                val latest =
                    playbackHistoryRepository
                        .findLatestByRatingKey(
                            ratingKey = ratingKey,
                            tenantScope = tenantScope,
                            serverId = resolvedServerId,
                        ).bind()
                if (latest != null && !latest.media.mediaType.equals("clip", ignoreCase = true)) {
                    return@either toArchivedTarget(
                        ratingKey = ratingKey,
                        latest = latest,
                        preloadedAccess = preloadedAccess,
                    )
                }
                return@either null
            }

            val knownMissing =
                mediaGraphReadRepository
                    .findMediaAvailability(setOf(resolvedServerId to ratingKey))
                    .getOrNull()
                    ?.get(resolvedServerId to ratingKey) == false
            if (!knownMissing) {
                return@either null
            }

            val latest =
                playbackHistoryRepository
                    .findLatestByRatingKey(
                        ratingKey = ratingKey,
                        tenantScope = tenantScope,
                        serverId = resolvedServerId,
                    ).bind()
            if (latest != null && !isCompatibleMediaType(latest.media.mediaType, details.mediaType)) {
                return@either toArchivedTarget(
                    ratingKey = ratingKey,
                    latest = latest,
                    preloadedAccess = preloadedAccess,
                )
            }
            null
        }

    private suspend fun resolveArchivedTargetFallback(
        principal: MiruPrincipal,
        ratingKey: String,
        requestedServerId: String?,
        preloadedAccess: ResolvedLibraryAccess?,
    ): Either<MiruError, AccessibleMediaTarget.Archived> =
        either {
            val tenantScope = principal.tenantScope()
            val latest =
                playbackHistoryRepository
                    .findLatestByRatingKey(
                        ratingKey = ratingKey,
                        tenantScope = tenantScope,
                        serverId = requestedServerId,
                    ).bind()
                    ?: raise(
                        MiruError.NotFound(
                            resource = MEDIA_ITEM_RESOURCE,
                            id = ratingKey,
                            message = NOT_AVAILABLE_MESSAGE,
                        ),
                    )

            toArchivedTarget(
                ratingKey = ratingKey,
                latest = latest,
                preloadedAccess = preloadedAccess,
            )
        }

    private suspend fun Raise<MiruError>.toArchivedTarget(
        ratingKey: String,
        latest: PlaybackHistoryRecord,
        preloadedAccess: ResolvedLibraryAccess?,
    ): AccessibleMediaTarget.Archived {
        if (!featurePolicy.isSessionMediaTypeAllowed(latest.media.mediaType)) {
            val conflict =
                parseMediaTypeOrNull(latest.media.mediaType)?.let(::disabledMediaTypeConflict)
                    ?: MiruError.Conflict("Media type '${latest.media.mediaType.trim().lowercase()}' is disabled")
            raise(conflict)
        }
        return AccessibleMediaTarget.Archived(
            latest = latest,
            server = mediaServerRepository?.findById(latest.serverId)?.getOrNull(),
            preloadedAccess = preloadedAccess,
            fallbackRatingKey = ratingKey,
        )
    }

    private suspend fun buildArchivedResponse(
        principal: MiruPrincipal,
        ratingKey: String,
        latest: PlaybackHistoryRecord,
        tenantScope: TenantScope,
        preloadedAccess: ResolvedLibraryAccess?,
        serverRecord: MediaServerRecord?,
    ): Either<MiruError, MediaDetailsResult> =
        either {
            val matchCriteria = buildArchivedMatchCriteria(latest = latest, fallbackRatingKey = ratingKey)
            val playResult =
                playbackHistoryRepository
                    .summarizeAndListRecent(
                        criteria = matchCriteria,
                        tenantScope = tenantScope,
                        serverId = latest.serverId,
                        recentLimit = RECENT_PLAYS_LIMIT,
                    ).bind()

            val recentPlayUsers = resolveRecentPlayUsers(playResult.recentPlays).bind()
            val playSummary = playResult.summary.withShownLastWatcher(recentPlayUsers)
            val recentPlays =
                playResult.recentPlays.map { record ->
                    MediaRecentPlayEntry(record = record, user = recentPlayUsers[record.userId])
                }

            val seriesPlaySummary =
                if (latest.media.mediaType.equals("episode", ignoreCase = true)) {
                    latest.media.grandparentTitle
                        ?.takeIf { it.isNotBlank() }
                        ?.let { seriesTitle ->
                            playbackHistoryRepository
                                .summarizeSeriesByTitle(
                                    seriesTitle = seriesTitle,
                                    tenantScope = tenantScope,
                                    serverId = latest.serverId,
                                ).bind()
                                .withShownLastWatcher(recentPlayUsers)
                        }
                } else {
                    null
                }

            val rawSectionKey = latest.media.librarySectionKey?.trim()?.takeIf { it.isNotEmpty() }
            val canSeeSectionMeta =
                rawSectionKey != null &&
                    (principal.isAdmin() || preloadedAccess?.canAccess(latest.serverId, rawSectionKey) == true)
            val sectionTitle =
                if (canSeeSectionMeta) {
                    libraryCatalogRepository.findSection(latest.serverId, rawSectionKey).getOrNull()?.title
                } else {
                    null
                }

            val seerrContext =
                seerrContextResolver?.resolveForArchived(
                    principal = principal,
                    latest = latest,
                    fallbackRatingKey = ratingKey,
                )
            val reportedIssuesContext =
                if (principal.isAdmin()) {
                    reportedIssueQueryService?.findOpenIssuesForArchivedMedia(
                        principal = principal,
                        latest = latest,
                        fallbackRatingKey = ratingKey,
                    )
                } else {
                    null
                }

            MediaDetailsResult.Archived(
                serverId = latest.serverId,
                server = serverRecord,
                ratingKey = latest.media.ratingKey.ifBlank { ratingKey },
                mediaType = latest.media.mediaType.lowercase(),
                title = latest.media.title,
                year = latest.media.year,
                durationMs = latest.media.durationMs.takeIf { it > 0L },
                librarySectionKey = if (canSeeSectionMeta) rawSectionKey else null,
                librarySectionTitle = sectionTitle,
                parentTitle = latest.media.parentTitle,
                grandparentTitle = latest.media.grandparentTitle,
                parentIndex = latest.media.parentIndex,
                mediaIndex = latest.media.mediaIndex,
                playSummary = playSummary,
                seriesPlaySummary = seriesPlaySummary,
                recentPlays = recentPlays,
                seerr = seerrContext,
                reportedIssues = reportedIssuesContext,
            )
        }

    private suspend fun tryEarlyArchivedTargetOrRejectServer(
        principal: MiruPrincipal,
        ratingKey: String,
        requestedServerId: String?,
        archivedOnly: Boolean,
        preloadedAccess: ResolvedLibraryAccess?,
    ): Either<MiruError, AccessibleMediaTarget.Archived?> =
        either {
            if (archivedOnly) {
                return@either resolveArchivedTargetFallback(
                    principal = principal,
                    ratingKey = ratingKey,
                    requestedServerId = requestedServerId,
                    preloadedAccess = preloadedAccess,
                ).bind()
            }
            if (preloadedAccess == null || requestedServerId == null || preloadedAccess.hasAnyAccessToServer(requestedServerId)) {
                return@either null
            }
            if (sectionAccessChecker.hasOwnLiveTvAccess(principal, ratingKey, requestedServerId)) {
                return@either null
            }
            val archived =
                tryArchivedTargetWithoutLiveAccess(
                    principal = principal,
                    ratingKey = ratingKey,
                    requestedServerId = requestedServerId,
                ).bind()
            archived ?: raise(MiruError.Forbidden("Access to media '$ratingKey' is forbidden"))
        }

    private suspend fun handleFetchTargetError(
        error: MiruError,
        principal: MiruPrincipal,
        ratingKey: String,
        requestedServerId: String?,
        preloadedAccess: ResolvedLibraryAccess?,
    ): Either<MiruError, AccessibleMediaTarget> =
        either {
            if (error is MiruError.NotFound && error.resource != MEDIA_SERVER_RESOURCE) {
                return@either resolveArchivedTargetFallback(
                    principal = principal,
                    ratingKey = ratingKey,
                    requestedServerId = requestedServerId,
                    preloadedAccess = preloadedAccess,
                ).bind()
            }
            if (error is MiruError.Conflict) {
                val archived =
                    resolveArchivedTargetFallback(
                        principal = principal,
                        ratingKey = ratingKey,
                        requestedServerId = requestedServerId,
                        preloadedAccess = preloadedAccess,
                    )
                if (archived is Either.Right) {
                    return@either archived.value
                }
            }
            if (error is MiruError.Forbidden) {
                val archived =
                    tryArchivedTargetWithoutLiveAccess(
                        principal = principal,
                        ratingKey = ratingKey,
                        requestedServerId = requestedServerId,
                    ).bind()
                if (archived != null) {
                    return@either archived
                }
            }
            raise(error)
        }

    private suspend fun resolveRecentPlayUsers(
        records: List<PlaybackHistoryRecord>,
    ): Either<MiruError, Map<String, UserRecord>> =
        either {
            val users = userRepository ?: return@either emptyMap()
            val userIds = records.map { it.userId }.distinct()
            if (userIds.isEmpty()) return@either emptyMap()
            val identities =
                ViewerIdentityResolver
                    .resolveMediaUserIdentities(
                        userRepository = users,
                        authAccountRepository = authAccountRepository,
                        mediaUserIds = userIds,
                    ).bind()
            identities
                .mapNotNull { (uid, identity) ->
                    identity.user?.let { user ->
                        val shown = user.withShownName(identity.displayName)
                        // Only users whose user page is hidden (unlinked & deactivated) carry userDeactivated=true.
                        uid to if (identity.accountId != null && shown.isDeactivated) shown.copy(deactivatedAtMs = null) else shown
                    }
                }.toMap()
        }

    /** Names who watched last by their person's name; the repository's own name stays when that lookup fails. */
    private suspend fun MediaPlaySummary.withShownLastWatcher(
        resolvedUsers: Map<String, UserRecord> = emptyMap(),
    ): MediaPlaySummary {
        val userId = lastWatchedUserId ?: return this
        resolvedUsers[userId]?.shownName?.let { return copy(lastWatchedUsername = it) }
        val users = userRepository ?: return this
        val shownName =
            ViewerIdentityResolver
                .resolveShownNames(users, authAccountRepository, listOf(userId))
                .getOrNull()
                ?.get(userId)
                ?: return this
        return copy(lastWatchedUsername = shownName)
    }
}

internal suspend fun fetchMediaDetailsAcrossServers(
    adapterResolver: ServerAdapterResolver,
    libraryAccessRepository: LibraryAccessRepository,
    sectionAccessChecker: MediaSectionAccessChecker,
    mediaServerRepository: MediaServerRepository?,
    principal: MiruPrincipal,
    ratingKey: String,
    requestedServerId: String?,
    preloadedAccess: ResolvedLibraryAccess? = null,
): Either<MiruError, Pair<String?, MediaItemDetails>> =
    either {
        if (requestedServerId != null) {
            return@either fetchDetailsForExplicitServer(
                adapterResolver = adapterResolver,
                mediaServerRepository = mediaServerRepository,
                ratingKey = ratingKey,
                requestedServerId = requestedServerId,
            ).bind()
        }

        val dbPairs =
            libraryAccessRepository
                .findSectionKeysByRatingKey(ratingKey)
                .getOrNull()
                .orEmpty()
        val dbServerIds =
            dbPairs
                .filter { (serverId, sectionKey) ->
                    preloadedAccess == null || preloadedAccess.canAccess(serverId, sectionKey)
                }.map { it.first }
                .distinct()
        val triedServerIds = hashSetOf<String>()
        var forbiddenCandidate: Pair<String?, MediaItemDetails>? = null
        for (dbServerId in dbServerIds) {
            triedServerIds += dbServerId
            val candidateAdapter = adapterResolver.adapterForServer(dbServerId) ?: continue
            val detailsCapability = candidateAdapter.mediaDetails ?: continue
            val result = detailsCapability.fetchMediaDetails(ratingKey)
            if (result is Either.Right) {
                if (
                    isDetailsSectionAllowed(
                        sectionAccessChecker = sectionAccessChecker,
                        principal = principal,
                        ratingKey = ratingKey,
                        preloadedAccess = preloadedAccess,
                        sectionId = result.value.librarySectionId,
                        serverId = dbServerId,
                    )
                ) {
                    return@either dbServerId to result.value
                }
                if (forbiddenCandidate == null) {
                    forbiddenCandidate = dbServerId to result.value
                }
            }
        }

        val candidates =
            findEligibleMediaDetailsCandidates(
                adapterResolver = adapterResolver,
                sectionAccessChecker = sectionAccessChecker,
                principal = principal,
                ratingKey = ratingKey,
                triedServerIds = triedServerIds,
                preloadedAccess = preloadedAccess,
            )
        var lastError: MiruError? = null
        var nonNotFoundError: MiruError? = null
        for ((candidateServerId, detailsCapability) in candidates) {
            when (val result = detailsCapability.fetchMediaDetails(ratingKey)) {
                is Either.Right -> {
                    val allowed =
                        isDetailsSectionAllowed(
                            sectionAccessChecker = sectionAccessChecker,
                            principal = principal,
                            ratingKey = ratingKey,
                            preloadedAccess = preloadedAccess,
                            sectionId = result.value.librarySectionId,
                            serverId = candidateServerId,
                        )
                    if (allowed) {
                        return@either candidateServerId to result.value
                    }
                    if (forbiddenCandidate == null) {
                        forbiddenCandidate = candidateServerId to result.value
                    }
                }
                is Either.Left -> {
                    lastError = result.value
                    if (result.value !is MiruError.NotFound && nonNotFoundError == null) {
                        nonNotFoundError = result.value
                    }
                }
            }
        }
        forbiddenCandidate?.let { return@either it }
        val probedUnscoped = candidates.any { it.first == null }
        val probedServerIds = triedServerIds + candidates.mapNotNull { it.first }
        if (preloadedAccess != null && !probedUnscoped && dbPairs.any { (serverId, _) -> serverId !in probedServerIds }) {
            raise(MiruError.Forbidden("Access to media '$ratingKey' is forbidden"))
        }
        raise(nonNotFoundError ?: lastError ?: MiruError.NotFound(resource = MEDIA_ITEM_RESOURCE, id = ratingKey))
    }

private suspend fun findEligibleMediaDetailsCandidates(
    adapterResolver: ServerAdapterResolver,
    sectionAccessChecker: MediaSectionAccessChecker,
    principal: MiruPrincipal,
    ratingKey: String,
    triedServerIds: Set<String>,
    preloadedAccess: ResolvedLibraryAccess?,
): List<Pair<String?, MediaDetailsCapability>> =
    adapterResolver.activeServerAdapters().mapNotNull { (candidateServerId, candidateAdapter) ->
        val detailsCapability = candidateAdapter.mediaDetails ?: return@mapNotNull null
        val notTriedYet = candidateServerId == null || candidateServerId !in triedServerIds
        val hasAccess =
            preloadedAccess == null ||
                candidateServerId == null ||
                preloadedAccess.hasAnyAccessToServer(candidateServerId) ||
                sectionAccessChecker.hasOwnLiveTvAccess(principal, ratingKey, candidateServerId)
        if (notTriedYet && hasAccess) candidateServerId to detailsCapability else null
    }

private suspend fun fetchDetailsForExplicitServer(
    adapterResolver: ServerAdapterResolver,
    mediaServerRepository: MediaServerRepository?,
    ratingKey: String,
    requestedServerId: String,
): Either<MiruError, Pair<String?, MediaItemDetails>> =
    either {
        val adapter = adapterResolver.adapterForServer(requestedServerId)
        if (adapter == null) {
            val preservedServer = mediaServerRepository?.findById(requestedServerId)?.getOrNull()
            if (preservedServer != null) {
                // Server exists in DB (e.g. disconnected or feature-disabled): allow archived history fallback.
                raise(MiruError.NotFound(resource = MEDIA_ITEM_RESOURCE, id = ratingKey))
            }
            raise(MiruError.NotFound(resource = MEDIA_SERVER_RESOURCE, id = requestedServerId))
        }
        val detailsCapability =
            adapter.mediaDetails
                ?: raise(MiruError.Conflict("Media server does not support media item details"))
        requestedServerId to detailsCapability.fetchMediaDetails(ratingKey).bind()
    }

private suspend fun isDetailsSectionAllowed(
    sectionAccessChecker: MediaSectionAccessChecker,
    principal: MiruPrincipal,
    ratingKey: String,
    preloadedAccess: ResolvedLibraryAccess?,
    sectionId: String?,
    serverId: String?,
): Boolean =
    preloadedAccess == null ||
        sectionAccessChecker
            .isSectionAccessibleFor(preloadedAccess, sectionId, serverId)
            .getOrNull() == true ||
        (sectionId.isNullOrBlank() && sectionAccessChecker.hasOwnLiveTvAccess(principal, ratingKey, serverId))

internal fun resolveMediaExternalUrl(
    adapterResolver: ServerAdapterResolver,
    serverRecord: MediaServerRecord?,
    ratingKey: String,
): String? =
    serverRecord?.let { rec ->
        MediaServerExternalUrl.buildMediaItemUrl(
            server = rec,
            ratingKey = ratingKey,
            provider = adapterResolver.providerForType(rec.serverType),
        )
    }

internal fun disabledMediaTypeConflict(mediaType: MediaType): MiruError.Conflict =
    when (mediaType) {
        MediaType.ARTIST, MediaType.ALBUM, MediaType.TRACK -> MiruError.Conflict("Music is disabled")
        MediaType.LIVE_TV -> MiruError.Conflict("Live TV is disabled")
        else -> MiruError.Conflict("Media type '${mediaType.name.lowercase()}' is disabled")
    }

internal fun parseMediaTypeOrNull(raw: String): MediaType? =
    when (raw.trim().lowercase()) {
        "movie" -> MediaType.MOVIE
        "episode" -> MediaType.EPISODE
        "show" -> MediaType.SHOW
        "season" -> MediaType.SEASON
        "artist" -> MediaType.ARTIST
        "album" -> MediaType.ALBUM
        "track" -> MediaType.TRACK
        "clip" -> MediaType.CLIP
        "live_tv" -> MediaType.LIVE_TV
        else -> null
    }

private fun isCompatibleMediaType(
    historyMediaType: String,
    liveMediaType: MediaType,
): Boolean = parseMediaTypeOrNull(historyMediaType) == liveMediaType

internal fun buildLiveMediaMatchCriteria(
    details: MediaItemDetails,
    fallbackRatingKey: String,
): MediaPlayMatchCriteria {
    val resolvedKey = details.ratingKey.ifBlank { fallbackRatingKey }
    return when (details.mediaType) {
        MediaType.SHOW ->
            MediaPlayMatchCriteria.Show(
                showRatingKey = resolvedKey,
                seriesTitle = details.series?.title?.takeIf { it.isNotBlank() } ?: details.title,
            )
        MediaType.SEASON ->
            MediaPlayMatchCriteria.Season(
                seasonRatingKey = resolvedKey,
                showRatingKey = details.series?.ratingKey ?: details.parentRatingKey,
                seriesTitle = details.series?.title ?: details.parentTitle,
                seasonIndex = details.season?.seasonIndex ?: details.index,
                seasonTitle = details.season?.title ?: details.title,
            )
        MediaType.ALBUM ->
            MediaPlayMatchCriteria.Album(
                albumRatingKey = resolvedKey,
                albumTitle = details.title,
                artistRatingKey = details.parentRatingKey,
                artistName = details.parentTitle ?: details.grandparentTitle,
            )
        MediaType.ARTIST ->
            MediaPlayMatchCriteria.Artist(
                artistRatingKey = resolvedKey,
                artistName = details.title,
            )
        else -> MediaPlayMatchCriteria.ExactItem(ratingKey = resolvedKey)
    }
}

internal fun buildArchivedMatchCriteria(
    latest: PlaybackHistoryRecord,
    fallbackRatingKey: String,
): MediaPlayMatchCriteria {
    val resolvedKey = latest.media.ratingKey.ifBlank { fallbackRatingKey }
    return when (latest.media.mediaType.trim().lowercase()) {
        "show" ->
            MediaPlayMatchCriteria.Show(
                showRatingKey = resolvedKey,
                seriesTitle = latest.media.title,
            )
        "season" ->
            MediaPlayMatchCriteria.Season(
                seasonRatingKey = resolvedKey,
                seriesTitle = latest.media.grandparentTitle ?: latest.media.parentTitle,
                seasonIndex = latest.media.parentIndex ?: latest.media.mediaIndex,
                seasonTitle = latest.media.title,
            )
        "album" ->
            MediaPlayMatchCriteria.Album(
                albumRatingKey = resolvedKey,
                albumTitle = latest.media.title,
                artistName = latest.media.parentTitle ?: latest.media.grandparentTitle,
            )
        "artist" ->
            MediaPlayMatchCriteria.Artist(
                artistRatingKey = resolvedKey,
                artistName = latest.media.title,
            )
        else -> MediaPlayMatchCriteria.ExactItem(ratingKey = resolvedKey)
    }
}
