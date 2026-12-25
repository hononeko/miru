package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerExternalUrl
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.MediaRatingKey
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaPlayMatchCriteria
import app.hononeko.miru.persistence.model.MediaPlaySummary
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.ResolvedLibraryAccess
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.ViewerIdentityResolver.withShownName
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure

data class MediaRecentPlayEntry(
    val record: PlaybackHistoryRecord,
    val user: UserRecord?,
)

data class ResolvedMediaTargetEntry(
    val serverId: String,
    val serverSlug: String?,
    val serverName: String?,
    val serverType: String?,
    val ratingKey: String,
    val sectionKey: String?,
    val available: Boolean,
    val thumbPath: String?,
    val externalUrl: String?,
)

data class ResolvedMediaEntityEntry(
    val mediaType: String,
    val title: String,
    val year: Int?,
    val available: Boolean,
    val guids: List<String>,
    val targets: List<ResolvedMediaTargetEntry>,
)

data class MediaResolveResult(
    val guid: String,
    val matches: List<ResolvedMediaEntityEntry>,
)

data class MediaChildrenResult(
    val serverId: String?,
    val server: MediaServerRecord? = null,
    val parentRatingKey: String,
    val allLeaves: Boolean,
    val children: List<MediaItemDetails>,
)

data class MediaStatsWindowEntry(
    val days: Int,
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
)

data class MediaStatsUserEntry(
    val userId: String,
    val externalUserId: String? = null,
    val username: String? = null,
    val displayName: String? = null,
    val avatarUrl: String? = null,
    val userDeactivated: Boolean = false,
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
    val lastWatchedAtMs: Long,
)

data class MediaStatsResult(
    val serverId: String?,
    val server: MediaServerRecord? = null,
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val windows: List<MediaStatsWindowEntry>,
    val users: List<MediaStatsUserEntry>,
    val removedFromServer: Boolean = false,
)

sealed interface MediaDetailsResult {
    val serverId: String?
    val ratingKey: String
    val mediaType: String
    val title: String
    val playSummary: MediaPlaySummary
    val seriesPlaySummary: MediaPlaySummary?
    val recentPlays: List<MediaRecentPlayEntry>
    val removedFromServer: Boolean
    val seerr: MediaSeerrContext?

    data class Live(
        val details: MediaItemDetails,
        override val playSummary: MediaPlaySummary,
        override val seriesPlaySummary: MediaPlaySummary? = null,
        override val recentPlays: List<MediaRecentPlayEntry> = emptyList(),
        val server: MediaServerRecord? = null,
        val externalUrl: String? = null,
        override val seerr: MediaSeerrContext? = null,
    ) : MediaDetailsResult {
        override val serverId: String? get() = server?.id
        override val ratingKey: String get() = details.ratingKey
        override val mediaType: String get() = details.mediaType.name.lowercase()
        override val title: String get() = details.title
        override val removedFromServer: Boolean get() = false
    }

    data class Archived(
        override val serverId: String,
        val server: MediaServerRecord? = null,
        override val ratingKey: String,
        override val mediaType: String,
        override val title: String,
        val year: Int? = null,
        val durationMs: Long? = null,
        val librarySectionKey: String? = null,
        val librarySectionTitle: String? = null,
        val parentTitle: String? = null,
        val grandparentTitle: String? = null,
        val parentIndex: Int? = null,
        val mediaIndex: Int? = null,
        override val playSummary: MediaPlaySummary,
        override val seriesPlaySummary: MediaPlaySummary? = null,
        override val recentPlays: List<MediaRecentPlayEntry> = emptyList(),
        override val seerr: MediaSeerrContext? = null,
    ) : MediaDetailsResult {
        override val removedFromServer: Boolean get() = true
    }
}

/**
 * Application service serving rich media item details (including series and season context)
 * combined with RBAC-scoped Miru playback history summaries.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class MediaDetailsService(
    private val adapterResolver: ServerAdapterResolver,
    private val playbackHistoryRepository: HistoryReadRepository,
    private val libraryRepository: LibraryRepository,
    private val sectionAccessChecker: MediaSectionAccessChecker =
        MediaSectionAccessChecker(libraryRepository = libraryRepository, adapterResolver = adapterResolver),
    private val mediaServerRepository: MediaServerRepository? = null,
    /** With [authAccountRepository], names who watched last the way the rest of Miru names them. */
    private val userRepository: UserRepository? = null,
    private val authAccountRepository: AuthAccountRepository? = null,
    private val seerrContextResolver: MediaSeerrContextResolver? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.ALL_ENABLED,
) {
    @Suppress("LongParameterList")
    constructor(
        mediaServerAdapter: MediaServerAdapter,
        playbackHistoryRepository: HistoryReadRepository,
        libraryRepository: LibraryRepository,
        sectionAccessChecker: MediaSectionAccessChecker =
            MediaSectionAccessChecker(libraryRepository = libraryRepository, adapter = mediaServerAdapter),
        mediaServerRepository: MediaServerRepository? = null,
        userRepository: UserRepository? = null,
        authAccountRepository: AuthAccountRepository? = null,
        seerrContextResolver: MediaSeerrContextResolver? = null,
        clock: () -> Long = System::currentTimeMillis,
        featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.ALL_ENABLED,
    ) : this(
        adapterResolver = ServerAdapterResolver.single(mediaServerAdapter),
        playbackHistoryRepository = playbackHistoryRepository,
        libraryRepository = libraryRepository,
        sectionAccessChecker = sectionAccessChecker,
        mediaServerRepository = mediaServerRepository,
        userRepository = userRepository,
        authAccountRepository = authAccountRepository,
        seerrContextResolver = seerrContextResolver,
        clock = clock,
        featurePolicy = featurePolicy,
    )
    suspend fun getMediaDetails(
        principal: MiruPrincipal,
        ratingKey: String,
        serverId: String? = null,
        archivedOnly: Boolean = false,
    ): Either<MiruError, MediaDetailsResult> =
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
                                    tryArchivedFallbackWithoutLiveAccess(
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
            tryEarlyArchivedOrRejectServer(
                principal = principal,
                ratingKey = ratingKey,
                requestedServerId = normalizedServerId,
                archivedOnly = archivedOnly,
                preloadedAccess = preloadedAccess,
            ).bind()?.let { return@either it }

            val fetched =
                fetchDetailsAcrossServers(
                    principal = principal,
                    ratingKey = ratingKey,
                    requestedServerId = normalizedServerId,
                    preloadedAccess = preloadedAccess,
                )
            val (resolvedServerId, details) =
                when (fetched) {
                    is Either.Right -> fetched.value
                    is Either.Left ->
                        return@either handleFetchDetailsError(
                            error = fetched.value,
                            principal = principal,
                            ratingKey = ratingKey,
                            requestedServerId = normalizedServerId,
                            preloadedAccess = preloadedAccess,
                        ).bind()
                }

            val recycledFallback =
                maybeArchivedFallbackForRecycledKey(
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
            buildLiveMediaDetailsResult(
                principal = principal,
                ratingKey = ratingKey,
                resolvedServerId = resolvedServerId,
                details = details,
            ).bind()
        }

    private suspend fun buildLiveMediaDetailsResult(
        principal: MiruPrincipal,
        ratingKey: String,
        resolvedServerId: String?,
        details: MediaItemDetails,
    ): Either<MiruError, MediaDetailsResult.Live> =
        either {
            val allowedUserIds = principal.scopedMediaUserIds()
            val matchCriteria = buildMatchCriteria(details = details, fallbackRatingKey = ratingKey)
            val playResult =
                playbackHistoryRepository
                    .summarizeAndListRecent(
                        criteria = matchCriteria,
                        allowedUserIds = allowedUserIds,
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
                                    allowedUserIds = allowedUserIds,
                                    serverId = resolvedServerId,
                                ).bind()
                                .withShownLastWatcher(recentPlayUsers)
                        }
                }

            val serverRecord = resolvedServerId?.let { mediaServerRepository?.findById(it)?.getOrNull() }
            val seerrContext =
                seerrContextResolver?.resolveForLive(
                    principal = principal,
                    serverId = resolvedServerId,
                    details = details,
                    fallbackRatingKey = ratingKey,
                )
            MediaDetailsResult.Live(
                details = details,
                playSummary = effectivePlaySummary,
                seriesPlaySummary = seriesPlaySummary,
                recentPlays = recentPlays,
                server = serverRecord,
                externalUrl = resolveExternalUrl(serverRecord, details.ratingKey),
                seerr = seerrContext,
            )
        }

    suspend fun resolveMediaByGuid(
        principal: MiruPrincipal,
        guidRaw: String?,
        mediaTypeRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, MediaResolveResult> =
        either {
            val fieldErrors = linkedMapOf<String, String>()
            val canonicalGuid = MediaProviderGuid.parseLookupInput(guidRaw)
            if (canonicalGuid == null) {
                fieldErrors["guid"] = "must be a valid external provider GUID (tmdb://, tvdb://, imdb://, mbid://)"
            }
            val normalizedMediaType =
                mediaTypeRaw?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.also { candidate ->
                    if (candidate !in RESOLVABLE_MEDIA_TYPES) {
                        fieldErrors["mediaType"] = "must be one of: ${RESOLVABLE_MEDIA_TYPES.joinToString(", ")}"
                    }
                }
            ensure(fieldErrors.isEmpty()) {
                MiruError.ValidationError("Invalid media resolve query parameters", fieldErrors)
            }

            val resolvedGuid =
                canonicalGuid ?: raise(MiruError.ValidationError("Invalid media resolve query parameters", fieldErrors))
            if (normalizedMediaType != null) {
                parseMediaTypeOrNull(normalizedMediaType)?.let { requestedType ->
                    if (!featurePolicy.isSessionMediaTypeAllowed(requestedType)) {
                        raise(disabledMediaTypeConflict(requestedType))
                    }
                }
            }
            if (!principal.isAdmin() && principal.linkedMediaUserIds.isEmpty()) {
                return@either MediaResolveResult(guid = resolvedGuid, matches = emptyList())
            }

            val resolvedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            val rawMatches =
                libraryRepository
                    .findMediaByExternalGuid(
                        providerGuid = resolvedGuid,
                        mediaType = normalizedMediaType,
                        serverId = resolvedServerId,
                    ).bind()
            if (rawMatches.isEmpty()) {
                return@either MediaResolveResult(guid = resolvedGuid, matches = emptyList())
            }

            val access =
                if (principal.isAdmin()) {
                    null
                } else {
                    sectionAccessChecker.resolveEffectiveLibraryAccess(principal.linkedMediaUserIds).bind()
                }
            val serversById =
                mediaServerRepository
                    ?.findAll()
                    ?.getOrNull()
                    .orEmpty()
                    .associateBy { it.id }

            val visibleMatches =
                rawMatches.mapNotNull { match ->
                    val matchMediaType = parseMediaTypeOrNull(match.mediaType)
                    if (matchMediaType != null && !featurePolicy.isSessionMediaTypeAllowed(matchMediaType)) {
                        return@mapNotNull null
                    }
                    val visibleTargets =
                        match.targets.filter { target ->
                            access == null || (target.sectionKey != null && access.canAccess(target.serverId, target.sectionKey))
                        }
                    if (visibleTargets.isEmpty()) {
                        return@mapNotNull null
                    }
                    val targetEntries =
                        visibleTargets.map { target ->
                            val serverRecord = serversById[target.serverId]
                            ResolvedMediaTargetEntry(
                                serverId = target.serverId,
                                serverSlug = serverRecord?.slug?.takeIf { it.isNotBlank() },
                                serverName = serverRecord?.name?.trim()?.takeIf { it.isNotEmpty() },
                                serverType = serverRecord?.serverType?.lowercase(),
                                ratingKey = target.ratingKey,
                                sectionKey = target.sectionKey,
                                available = target.isLive,
                                thumbPath = target.thumbPath,
                                externalUrl = if (target.isLive) resolveExternalUrl(serverRecord, target.ratingKey) else null,
                            )
                        }
                    ResolvedMediaEntityEntry(
                        mediaType = match.mediaType,
                        title = match.title,
                        year = match.year,
                        available = targetEntries.any { it.available },
                        guids = match.guids,
                        targets = targetEntries,
                    )
                }

            MediaResolveResult(guid = resolvedGuid, matches = visibleMatches)
        }

    suspend fun getMediaChildren(
        principal: MiruPrincipal,
        ratingKey: String,
        serverId: String? = null,
        allLeaves: Boolean = false,
    ): Either<MiruError, MediaChildrenResult> =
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
                sectionAccessChecker.requireAnyLibraryAccess(principal = principal, ratingKey = ratingKey).bind()
            if (preloadedAccess != null && normalizedServerId != null && !preloadedAccess.hasAnyAccessToServer(normalizedServerId)) {
                raise(MiruError.Forbidden("Access to media '$ratingKey' is forbidden"))
            }
            if (normalizedServerId != null) {
                val capabilities = adapterResolver.capabilitiesForServer(normalizedServerId)
                if (!capabilities.supportsMediaChildren && !(allLeaves && capabilities.supportsLibraries)) {
                    raise(unsupportedChildrenConflict(capabilities, allLeaves))
                }
            }

            val (resolvedServerId, parentDetails) =
                fetchDetailsAcrossServers(
                    principal = principal,
                    ratingKey = ratingKey,
                    requestedServerId = normalizedServerId,
                    preloadedAccess = preloadedAccess,
                ).bind()
            sectionAccessChecker
                .requireAccessForKnownSection(
                    principal = principal,
                    ratingKey = ratingKey,
                    sectionKey = parentDetails.librarySectionId,
                    preloadedAccess = preloadedAccess,
                    serverId = resolvedServerId,
                ).bind()
            if (!featurePolicy.isSessionMediaTypeAllowed(parentDetails.mediaType)) {
                raise(disabledMediaTypeConflict(parentDetails.mediaType))
            }

            val resolvedCapabilities = adapterResolver.capabilitiesForServer(resolvedServerId)
            val parentRatingKey = parentDetails.ratingKey.ifBlank { ratingKey }
            val children =
                if (resolvedCapabilities.supportsMediaChildren) {
                    val adapter =
                        if (resolvedServerId != null) {
                            adapterResolver.adapterForServer(resolvedServerId)
                        } else {
                            adapterResolver.activeServerAdapters().firstOrNull()?.second
                        } ?: raise(MiruError.NotFound(resource = MEDIA_SERVER_RESOURCE, id = resolvedServerId ?: "default"))
                    adapter.fetchMediaChildren(ratingKey = ratingKey, allLeaves = allLeaves).bind()
                } else {
                    if (!allLeaves || !resolvedCapabilities.supportsLibraries) {
                        raise(unsupportedChildrenConflict(resolvedCapabilities, allLeaves))
                    }
                    fetchSyncedLeafChildren(
                        resolvedServerId = resolvedServerId,
                        parentRatingKey = parentRatingKey,
                        parentDetails = parentDetails,
                        preloadedAccess = preloadedAccess,
                    ).bind()
                }
            val serverRecord = resolvedServerId?.let { mediaServerRepository?.findById(it)?.getOrNull() }
            MediaChildrenResult(
                serverId = resolvedServerId,
                server = serverRecord,
                parentRatingKey = parentRatingKey,
                allLeaves = allLeaves,
                children = children,
            )
        }

    private fun unsupportedChildrenConflict(
        capabilities: MediaServerCapabilities,
        allLeaves: Boolean,
    ): MiruError.Conflict =
        if (capabilities.supportsLibraries && !allLeaves) {
            MiruError.Conflict(
                "Media server does not support listing direct media children; pass allLeaves=true to list synced leaf items",
            )
        } else {
            MiruError.Conflict("Media server does not support listing media children")
        }

    private suspend fun fetchSyncedLeafChildren(
        resolvedServerId: String?,
        parentRatingKey: String,
        parentDetails: MediaItemDetails,
        preloadedAccess: ResolvedLibraryAccess?,
    ): Either<MiruError, List<MediaItemDetails>> =
        either {
            val serverId =
                resolvedServerId?.trim()?.takeIf { it.isNotEmpty() }
                    ?: raise(MiruError.Conflict("Media server does not support listing media children"))
            val expectedLeafMediaType =
                when (parentDetails.mediaType) {
                    MediaType.SHOW -> "episode"
                    MediaType.ARTIST -> "track"
                    else ->
                        raise(
                            MiruError.Conflict(
                                "Synced leaf children listing is only supported for shows and artists on this media server",
                            ),
                        )
                }
            val parentSectionKey =
                parentDetails.librarySectionId?.trim()?.takeIf { it.isNotEmpty() }
                    ?: libraryRepository.findSectionKeyForRatingKey(serverId, parentRatingKey).bind()
                    ?: raise(
                        MiruError.Conflict(
                            "Unable to verify a synced library section for media item '$parentRatingKey'",
                        ),
                    )
            requireCompletedDeepSyncForSection(serverId, parentSectionKey).bind()

            val allowedSectionKeys = resolveAllowedSectionKeysForServer(preloadedAccess, serverId)
            val cachedRows =
                libraryRepository
                    .findCachedChildrenByGrandparent(
                        serverId = serverId,
                        grandparentRatingKey = parentRatingKey,
                        mediaType = expectedLeafMediaType,
                        allowedSectionKeys = allowedSectionKeys,
                        limit = MAX_SYNCED_MEDIA_CHILDREN + 1,
                    ).bind()
            val otherSectionKeys = cachedRows.mapTo(linkedSetOf()) { it.sectionKey }.apply { remove(parentSectionKey) }
            for (otherSectionKey in otherSectionKeys) {
                requireCompletedDeepSyncForSection(serverId, otherSectionKey).bind()
            }
            ensure(cachedRows.size <= MAX_SYNCED_MEDIA_CHILDREN) {
                MiruError.ValidationError(
                    message =
                        "Media container has more than $MAX_SYNCED_MEDIA_CHILDREN child items; " +
                            "narrow your query to a smaller container",
                    fieldErrors = mapOf("ratingKey" to "exceeds maximum child item limit ($MAX_SYNCED_MEDIA_CHILDREN)"),
                )
            }
            cachedRows.map { it.toSyncedChildDetails(parentRatingKey = parentRatingKey, parentDetails = parentDetails) }
        }

    private suspend fun requireCompletedDeepSyncForSection(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError, Unit> =
        either {
            val section = libraryRepository.findSection(serverId, sectionKey).bind()
            ensure(section != null) {
                MiruError.Conflict(
                    "Library section '$sectionKey' is excluded or has not been synced; " +
                        "run a deep library sync before listing children",
                )
            }
            val snapshots = libraryRepository.findSnapshots(serverId, sectionKey, limit = 1).bind()
            ensure(snapshots.isNotEmpty()) {
                MiruError.Conflict(
                    "Library section '$sectionKey' has not completed a deep library sync; " +
                        "run a deep library sync before listing children",
                )
            }
        }

    private fun resolveAllowedSectionKeysForServer(
        preloadedAccess: ResolvedLibraryAccess?,
        serverId: String,
    ): Set<String>? =
        when {
            preloadedAccess == null -> null
            serverId in preloadedAccess.allLibrariesServerIds -> null
            else ->
                preloadedAccess.allowedSections
                    .asSequence()
                    .filter { it.first == serverId }
                    .map { it.second }
                    .toSet()
        }

    private fun MediaItemCacheRecord.toSyncedChildDetails(
        parentRatingKey: String,
        parentDetails: MediaItemDetails,
    ): MediaItemDetails =
        MediaItemDetails(
            ratingKey = ratingKey,
            mediaType = parseCachedMediaType(mediaType),
            title = title,
            year = year,
            durationMs = durationMs,
            librarySectionId = sectionKey,
            addedAtEpochSeconds = addedAtMs.takeIf { it > 0L }?.div(MILLIS_PER_SECOND),
            grandparentRatingKey = grandparentRatingKey ?: parentRatingKey,
            parentTitle = parentTitle,
            grandparentTitle = grandparentTitle ?: parentDetails.title.takeIf { it.isNotBlank() },
            parentIndex = parentIndex,
            index = mediaIndex,
            thumbPath = thumbPath,
        )

    private fun parseCachedMediaType(raw: String): MediaType =
        when (raw.trim().lowercase()) {
            "episode" -> MediaType.EPISODE
            "track" -> MediaType.TRACK
            else -> MediaType.UNKNOWN
        }

    suspend fun getMediaStats(
        principal: MiruPrincipal,
        ratingKey: String,
        serverId: String? = null,
        daysRaw: String? = null,
    ): Either<MiruError, MediaStatsResult> =
        either {
            val windowDays = parseStatsDays(daysRaw).bind()
            val detailsResult =
                getMediaDetails(
                    principal = principal,
                    ratingKey = ratingKey,
                    serverId = serverId,
                ).bind()
            val matchCriteria =
                when (detailsResult) {
                    is MediaDetailsResult.Live ->
                        buildMatchCriteria(details = detailsResult.details, fallbackRatingKey = ratingKey)
                    is MediaDetailsResult.Archived ->
                        buildArchivedResultMatchCriteria(archived = detailsResult, fallbackRatingKey = ratingKey)
                }
            val serverRecord =
                when (detailsResult) {
                    is MediaDetailsResult.Live -> detailsResult.server
                    is MediaDetailsResult.Archived -> detailsResult.server
                }
            val detailedStats =
                playbackHistoryRepository
                    .summarizeMediaDetailedStats(
                        criteria = matchCriteria,
                        windowDays = windowDays,
                        nowMs = clock(),
                        allowedUserIds = principal.scopedMediaUserIds(),
                        serverId = detailsResult.serverId,
                    ).bind()

            val identities =
                if (userRepository != null && detailedStats.users.isNotEmpty()) {
                    ViewerIdentityResolver
                        .resolveMediaUserIdentities(
                            userRepository = userRepository,
                            authAccountRepository = authAccountRepository,
                            mediaUserIds = detailedStats.users.map { it.userId }.distinct(),
                        ).bind()
                } else {
                    emptyMap()
                }

            val userEntries =
                detailedStats.users.map { stat ->
                    val identity = identities[stat.userId]
                    val user = identity?.user
                    val shown = user?.withShownName(identity.displayName)
                    val deactivated =
                        if (identity?.accountId != null) {
                            false
                        } else {
                            shown?.isDeactivated == true
                        }
                    MediaStatsUserEntry(
                        userId = stat.userId,
                        externalUserId = user?.externalUserId,
                        username = user?.username,
                        displayName = shown?.shownName ?: identity?.displayName,
                        avatarUrl = identity?.avatarUrl,
                        userDeactivated = deactivated,
                        totalPlays = stat.totalPlays,
                        totalWatchDurationSec = stat.totalWatchDurationSec,
                        lastWatchedAtMs = stat.lastWatchedAtMs,
                    )
                }

            MediaStatsResult(
                serverId = detailsResult.serverId,
                server = serverRecord,
                ratingKey = detailsResult.ratingKey,
                mediaType = detailsResult.mediaType,
                title = detailsResult.title,
                windows =
                    detailedStats.windows.map { window ->
                        MediaStatsWindowEntry(
                            days = window.days,
                            totalPlays = window.totalPlays,
                            totalWatchDurationSec = window.totalWatchDurationSec,
                        )
                    },
                users = userEntries,
                removedFromServer = detailsResult.removedFromServer,
            )
        }

    private fun parseStatsDays(daysRaw: String?): Either<MiruError.ValidationError, List<Int>> =
        either {
            val trimmed = daysRaw?.trim()?.takeIf { it.isNotEmpty() } ?: return@either DEFAULT_STATS_DAYS
            val parts = trimmed.split(',')
            ensure(parts.size <= MAX_STATS_WINDOWS) {
                MiruError.ValidationError(
                    message = "Invalid days parameter",
                    fieldErrors = mapOf("days" to "must contain at most $MAX_STATS_WINDOWS window values"),
                )
            }
            val parsed =
                parts.map { raw ->
                    val value = raw.trim().toIntOrNull()
                    ensure(value != null && value in 0..MAX_STATS_DAYS) {
                        MiruError.ValidationError(
                            message = "Invalid days parameter",
                            fieldErrors = mapOf("days" to "each window must be an integer between 0 and $MAX_STATS_DAYS"),
                        )
                    }
                    value
                }
            parsed.distinct()
        }

    private fun buildArchivedResultMatchCriteria(
        archived: MediaDetailsResult.Archived,
        fallbackRatingKey: String,
    ): MediaPlayMatchCriteria {
        val resolvedKey = archived.ratingKey.ifBlank { fallbackRatingKey }
        return when (archived.mediaType.trim().lowercase()) {
            "show" ->
                MediaPlayMatchCriteria.Show(
                    showRatingKey = resolvedKey,
                    seriesTitle = archived.title,
                )
            "season" ->
                MediaPlayMatchCriteria.Season(
                    seasonRatingKey = resolvedKey,
                    seriesTitle = archived.grandparentTitle ?: archived.parentTitle,
                    seasonIndex = archived.parentIndex ?: archived.mediaIndex,
                    seasonTitle = archived.title,
                )
            "album" ->
                MediaPlayMatchCriteria.Album(
                    albumRatingKey = resolvedKey,
                    albumTitle = archived.title,
                    artistName = archived.parentTitle ?: archived.grandparentTitle,
                )
            "artist" ->
                MediaPlayMatchCriteria.Artist(
                    artistRatingKey = resolvedKey,
                    artistName = archived.title,
                )
            else -> MediaPlayMatchCriteria.ExactItem(ratingKey = resolvedKey)
        }
    }

    private fun resolveExternalUrl(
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

    /**
     * Serves a linked viewer's own archived watch stats when they have no current live library shares
     * (e.g. revoked shares or missing access sync), without touching upstream servers or exposing an
     * existence oracle for items they have not watched.
     */
    private suspend fun tryArchivedFallbackWithoutLiveAccess(
        principal: MiruPrincipal,
        ratingKey: String,
        requestedServerId: String?,
    ): Either<MiruError, MediaDetailsResult?> =
        either {
            val allowedUserIds = principal.scopedMediaUserIds()
            val latest =
                playbackHistoryRepository
                    .findLatestByRatingKey(
                        ratingKey = ratingKey,
                        allowedUserIds = allowedUserIds,
                        serverId = requestedServerId,
                    ).bind()
                    ?: return@either null

            val knownMissing =
                libraryRepository
                    .findMediaAvailability(setOf(latest.serverId to ratingKey))
                    .bind()[latest.serverId to ratingKey] == false
            if (!knownMissing) {
                return@either null
            }

            buildArchivedResponse(
                principal = principal,
                ratingKey = ratingKey,
                latest = latest,
                allowedUserIds = allowedUserIds,
                preloadedAccess = ResolvedLibraryAccess.EMPTY,
            ).bind()
        }

    private suspend fun maybeArchivedFallbackForRecycledKey(
        principal: MiruPrincipal,
        ratingKey: String,
        resolvedServerId: String?,
        details: MediaItemDetails,
        preloadedAccess: ResolvedLibraryAccess?,
    ): Either<MiruError, MediaDetailsResult?> =
        either {
            val allowedUserIds = principal.scopedMediaUserIds()
            if (details.mediaType == MediaType.CLIP || details.mediaType == MediaType.UNKNOWN) {
                val latest =
                    playbackHistoryRepository
                        .findLatestByRatingKey(
                            ratingKey = ratingKey,
                            allowedUserIds = allowedUserIds,
                            serverId = resolvedServerId,
                        ).bind()
                if (latest != null && !latest.media.mediaType.equals("clip", ignoreCase = true)) {
                    return@either buildArchivedResponse(
                        principal = principal,
                        ratingKey = ratingKey,
                        latest = latest,
                        allowedUserIds = allowedUserIds,
                        preloadedAccess = preloadedAccess,
                    ).bind()
                }
                return@either null
            }

            val knownMissing =
                libraryRepository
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
                        allowedUserIds = allowedUserIds,
                        serverId = resolvedServerId,
                    ).bind()
            if (latest != null && !isCompatibleMediaType(latest.media.mediaType, details.mediaType)) {
                return@either buildArchivedResponse(
                    principal = principal,
                    ratingKey = ratingKey,
                    latest = latest,
                    allowedUserIds = allowedUserIds,
                    preloadedAccess = preloadedAccess,
                ).bind()
            }
            null
        }

    private fun disabledMediaTypeConflict(mediaType: MediaType): MiruError.Conflict =
        when (mediaType) {
            MediaType.ARTIST, MediaType.ALBUM, MediaType.TRACK -> MiruError.Conflict("Music is disabled")
            MediaType.LIVE_TV -> MiruError.Conflict("Live TV is disabled")
            else -> MiruError.Conflict("Media type '${mediaType.name.lowercase()}' is disabled")
        }

    private fun parseMediaTypeOrNull(raw: String): MediaType? =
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
    ): Boolean =
        when (historyMediaType.trim().lowercase()) {
            "movie" -> liveMediaType == MediaType.MOVIE
            "episode" -> liveMediaType == MediaType.EPISODE
            "show" -> liveMediaType == MediaType.SHOW
            "season" -> liveMediaType == MediaType.SEASON
            "artist" -> liveMediaType == MediaType.ARTIST
            "album" -> liveMediaType == MediaType.ALBUM
            "track" -> liveMediaType == MediaType.TRACK
            "clip" -> liveMediaType == MediaType.CLIP
            "live_tv" -> liveMediaType == MediaType.LIVE_TV
            else -> false
        }

    private suspend fun buildArchivedFallback(
        principal: MiruPrincipal,
        ratingKey: String,
        requestedServerId: String?,
        preloadedAccess: ResolvedLibraryAccess?,
    ): Either<MiruError, MediaDetailsResult> =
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

            buildArchivedResponse(
                principal = principal,
                ratingKey = ratingKey,
                latest = latest,
                allowedUserIds = allowedUserIds,
                preloadedAccess = preloadedAccess,
            ).bind()
        }

    private suspend fun buildArchivedResponse(
        principal: MiruPrincipal,
        ratingKey: String,
        latest: PlaybackHistoryRecord,
        allowedUserIds: Set<String>?,
        preloadedAccess: ResolvedLibraryAccess?,
    ): Either<MiruError, MediaDetailsResult> =
        either {
            val matchCriteria = buildArchivedMatchCriteria(latest = latest, fallbackRatingKey = ratingKey)
            val playResult =
                playbackHistoryRepository
                    .summarizeAndListRecent(
                        criteria = matchCriteria,
                        allowedUserIds = allowedUserIds,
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
                                    allowedUserIds = allowedUserIds,
                                    serverId = latest.serverId,
                                ).bind()
                                .withShownLastWatcher(recentPlayUsers)
                        }
                } else {
                    null
                }

            val serverRecord = mediaServerRepository?.findById(latest.serverId)?.getOrNull()
            val rawSectionKey = latest.media.librarySectionKey?.trim()?.takeIf { it.isNotEmpty() }
            val canSeeSectionMeta =
                rawSectionKey != null &&
                    (principal.isAdmin() || preloadedAccess?.canAccess(latest.serverId, rawSectionKey) == true)
            val sectionTitle =
                if (canSeeSectionMeta) {
                    libraryRepository.findSection(latest.serverId, rawSectionKey).getOrNull()?.title
                } else {
                    null
                }

            val seerrContext =
                seerrContextResolver?.resolveForArchived(
                    principal = principal,
                    latest = latest,
                    fallbackRatingKey = ratingKey,
                )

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
            )
        }

    private suspend fun tryEarlyArchivedOrRejectServer(
        principal: MiruPrincipal,
        ratingKey: String,
        requestedServerId: String?,
        archivedOnly: Boolean,
        preloadedAccess: ResolvedLibraryAccess?,
    ): Either<MiruError, MediaDetailsResult?> =
        either {
            if (archivedOnly) {
                return@either buildArchivedFallback(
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
                tryArchivedFallbackWithoutLiveAccess(
                    principal = principal,
                    ratingKey = ratingKey,
                    requestedServerId = requestedServerId,
                ).bind()
            archived ?: raise(MiruError.Forbidden("Access to media '$ratingKey' is forbidden"))
        }

    private suspend fun handleFetchDetailsError(
        error: MiruError,
        principal: MiruPrincipal,
        ratingKey: String,
        requestedServerId: String?,
        preloadedAccess: ResolvedLibraryAccess?,
    ): Either<MiruError, MediaDetailsResult> =
        either {
            if (error is MiruError.NotFound && error.resource != MEDIA_SERVER_RESOURCE) {
                return@either buildArchivedFallback(
                    principal = principal,
                    ratingKey = ratingKey,
                    requestedServerId = requestedServerId,
                    preloadedAccess = preloadedAccess,
                ).bind()
            }
            if (error is MiruError.Conflict) {
                val archived =
                    buildArchivedFallback(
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
                    tryArchivedFallbackWithoutLiveAccess(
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

    private suspend fun fetchDetailsForExplicitServer(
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
            if (!adapter.capabilities.supportsMediaDetails) {
                raise(MiruError.Conflict("Media server does not support media item details"))
            }
            requestedServerId to adapter.fetchMediaDetails(ratingKey).bind()
        }

    private suspend fun isDetailsSectionAllowed(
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

    private suspend fun fetchDetailsAcrossServers(
        principal: MiruPrincipal,
        ratingKey: String,
        requestedServerId: String?,
        preloadedAccess: ResolvedLibraryAccess? = null,
    ): Either<MiruError, Pair<String?, MediaItemDetails>> =
        either {
            if (requestedServerId != null) {
                return@either fetchDetailsForExplicitServer(ratingKey, requestedServerId).bind()
            }

            val dbPairs =
                libraryRepository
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
                if (!candidateAdapter.capabilities.supportsMediaDetails) continue
                val result = candidateAdapter.fetchMediaDetails(ratingKey)
                if (result is Either.Right) {
                    if (isDetailsSectionAllowed(principal, ratingKey, preloadedAccess, result.value.librarySectionId, dbServerId)) {
                        return@either dbServerId to result.value
                    }
                    if (forbiddenCandidate == null) {
                        forbiddenCandidate = dbServerId to result.value
                    }
                }
            }

            val allCandidates = adapterResolver.activeServerAdapters()
            val candidates =
                allCandidates.filter { (candidateServerId, candidateAdapter) ->
                    candidateAdapter.capabilities.supportsMediaDetails &&
                        (candidateServerId == null || candidateServerId !in triedServerIds) &&
                        (
                            preloadedAccess == null ||
                                candidateServerId == null ||
                                preloadedAccess.hasAnyAccessToServer(candidateServerId) ||
                                sectionAccessChecker.hasOwnLiveTvAccess(principal, ratingKey, candidateServerId)
                        )
                }
            var lastError: MiruError? = null
            var nonNotFoundError: MiruError? = null
            for ((candidateServerId, candidateAdapter) in candidates) {
                when (val result = candidateAdapter.fetchMediaDetails(ratingKey)) {
                    is Either.Right -> {
                        val allowed =
                            isDetailsSectionAllowed(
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

    private fun buildMatchCriteria(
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

    private fun buildArchivedMatchCriteria(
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

    companion object {
        private const val RECENT_PLAYS_LIMIT = 5
        private const val MAX_STATS_WINDOWS = 20
        private const val MAX_STATS_DAYS = 36_500
        private const val MAX_SYNCED_MEDIA_CHILDREN = 5_000
        private const val MILLIS_PER_SECOND = 1_000L
        private val DEFAULT_STATS_DAYS = listOf(1, 7, 30, 0)
        private val RESOLVABLE_MEDIA_TYPES = setOf("movie", "show", "episode", "artist", "album", "track")
        private const val MEDIA_SERVER_RESOURCE = "Media server"
        private const val MEDIA_ITEM_RESOURCE = "Media item"
        private const val NOT_AVAILABLE_MESSAGE = "This media item is no longer available on the server."
    }
}
