package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.MediaRatingKey
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.ResolvedLibraryAccess
import app.hononeko.miru.persistence.repository.LibraryAccessRepository
import app.hononeko.miru.persistence.repository.LibraryCatalogRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import app.hononeko.miru.access.MediaSectionAccessChecker
import app.hononeko.miru.persistence.repository.resolveOptionalServerId

private const val MAX_SYNCED_MEDIA_CHILDREN = 5_000
private const val MILLIS_PER_SECOND = 1_000L

/**
 * Serves capability-gated child item listings for media containers (shows, seasons, artists, albums)
 * with RBAC library-section validation and deep-synced leaf fallback when upstream direct child
 * listing is unsupported.
 */
class MediaChildrenService(
    private val adapterResolver: ServerAdapterResolver,
    private val libraryCatalogRepository: LibraryCatalogRepository,
    private val libraryAccessRepository: LibraryAccessRepository,
    private val mediaGraphReadRepository: MediaGraphReadRepository,
    private val sectionAccessChecker: MediaSectionAccessChecker,
    private val mediaServerRepository: MediaServerRepository? = null,
    private val featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
) {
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
                fetchMediaDetailsAcrossServers(
                    adapterResolver = adapterResolver,
                    libraryAccessRepository = libraryAccessRepository,
                    sectionAccessChecker = sectionAccessChecker,
                    mediaServerRepository = mediaServerRepository,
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
                    val detailsCapability =
                        adapter.mediaDetails
                            ?: raise(unsupportedChildrenConflict(resolvedCapabilities, allLeaves))
                    detailsCapability.fetchMediaChildren(ratingKey = ratingKey, allLeaves = allLeaves).bind()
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
                    ?: libraryAccessRepository.findSectionKeyForRatingKey(serverId, parentRatingKey).bind()
                    ?: raise(
                        MiruError.Conflict(
                            "Unable to verify a synced library section for media item '$parentRatingKey'",
                        ),
                    )
            requireCompletedDeepSyncForSection(serverId, parentSectionKey).bind()

            val allowedSectionKeys = resolveAllowedSectionKeysForServer(preloadedAccess, serverId)
            val cachedRows =
                mediaGraphReadRepository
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
            val section = libraryCatalogRepository.findSection(serverId, sectionKey).bind()
            ensure(section != null) {
                MiruError.Conflict(
                    "Library section '$sectionKey' is excluded or has not been synced; " +
                        "run a deep library sync before listing children",
                )
            }
            val snapshots = libraryCatalogRepository.findSnapshots(serverId, sectionKey, limit = 1).bind()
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
}
