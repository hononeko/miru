package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import app.hononeko.miru.access.MediaSectionAccessChecker
import app.hononeko.miru.persistence.repository.resolveOptionalServerId

private val RESOLVABLE_MEDIA_TYPES = setOf("movie", "show", "episode", "artist", "album", "track")

/**
 * Resolves external provider GUIDs (`tmdb://`, `tvdb://`, `imdb://`, `mbid://`) to canonical
 * Miru media entities and RBAC-filtered server targets.
 */
class MediaGuidResolveService(
    private val adapterResolver: ServerAdapterResolver,
    private val mediaGraphReadRepository: MediaGraphReadRepository,
    private val sectionAccessChecker: MediaSectionAccessChecker,
    private val mediaServerRepository: MediaServerRepository? = null,
    private val featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
) {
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
                mediaGraphReadRepository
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
                            val sectionKey = target.sectionKey
                            access == null || (sectionKey != null && access.canAccess(target.serverId, sectionKey))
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
                                externalUrl =
                                    if (target.isLive) {
                                        resolveMediaExternalUrl(adapterResolver, serverRecord, target.ratingKey)
                                    } else {
                                        null
                                    },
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
}
