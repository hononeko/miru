package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.normalizedDisplayName
import app.hononeko.miru.integration.ExternalMediaAvailabilityStatus
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.ExternalRequestStatus
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.integration.SeerrConfigJson
import app.hononeko.miru.integration.SeerrDeepLinkUrl
import app.hononeko.miru.persistence.model.AuthAccountProfileRecord
import app.hononeko.miru.persistence.model.MediaSeerrLookupInput
import app.hononeko.miru.persistence.model.MediaSeerrRequestRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository
import app.hononeko.miru.persistence.repository.SeerrRequestRepository
import app.hononeko.miru.persistence.repository.UserRepository

/**
 * RBAC-filtered Seerr request entry attached to a media item's details response (MRU-264).
 */
data class MediaSeerrRequestEntry(
    val requestId: Long,
    val is4k: Boolean,
    val requestStatus: ExternalRequestStatus,
    val mediaStatus: ExternalMediaAvailabilityStatus,
    val requesterDisplayName: String,
    val miruUserId: String? = null,
    val miruAccountId: String? = null,
    val requesterMatched: Boolean = false,
    val requestedByViewer: Boolean = false,
    val requestedAtMs: Long,
    val availableAtMs: Long? = null,
)

/**
 * RBAC-filtered Seerr browser deep-link and request provenance for a media item (MRU-264).
 */
data class MediaSeerrContext(
    val seerrUrl: String? = null,
    val tmdbId: Long? = null,
    val requests: List<MediaSeerrRequestEntry> = emptyList(),
)

/**
 * Resolves optional Seerr browser deep-links and RBAC-safe request provenance for movies and TV
 * items (resolving seasons and episodes to their parent show).
 *
 * Completely gated on [seerrIntegrationEnabled] and configured Seerr integration — skips all
 * database reads when disabled, unconfigured, or for non-movie/TV media types.
 */
class MediaSeerrContextResolver(
    private val externalIntegrationRepository: ExternalIntegrationRepository,
    private val seerrRequestRepository: SeerrRequestRepository,
    private val userRepository: UserRepository? = null,
    private val authAccountRepository: AuthAccountRepository? = null,
    private val seerrIntegrationEnabled: Boolean = true,
) {
    suspend fun resolveForLive(
        principal: MiruPrincipal,
        serverId: String?,
        details: MediaItemDetails,
        fallbackRatingKey: String,
    ): MediaSeerrContext? {
        if (!seerrIntegrationEnabled) return null
        val itemKey = details.ratingKey.ifBlank { fallbackRatingKey }
        val input =
            when (details.mediaType) {
                MediaType.MOVIE ->
                    MediaSeerrLookupInput(
                        mediaType = ExternalMediaType.MOVIE,
                        serverId = serverId,
                        rootRatingKey = itemKey,
                        itemRatingKey = itemKey,
                        liveTmdbId = SeerrDeepLinkUrl.extractTmdbId(details.externalGuids),
                    )

                MediaType.SHOW ->
                    MediaSeerrLookupInput(
                        mediaType = ExternalMediaType.TV,
                        serverId = serverId,
                        rootRatingKey = itemKey,
                        itemRatingKey = itemKey,
                        liveTmdbId =
                            SeerrDeepLinkUrl.extractTmdbId(details.externalGuids)
                                ?: SeerrDeepLinkUrl.extractTmdbId(details.series?.externalGuids.orEmpty()),
                        showTitleFallback = details.series?.title?.takeIf(String::isNotBlank) ?: details.title,
                    )

                MediaType.SEASON ->
                    MediaSeerrLookupInput(
                        mediaType = ExternalMediaType.TV,
                        serverId = serverId,
                        rootRatingKey =
                            details.series?.ratingKey?.takeIf(String::isNotBlank)
                                ?: details.parentRatingKey?.takeIf(String::isNotBlank),
                        itemRatingKey = itemKey,
                        liveTmdbId = SeerrDeepLinkUrl.extractTmdbId(details.series?.externalGuids.orEmpty()),
                        showTitleFallback = details.series?.title?.takeIf(String::isNotBlank) ?: details.parentTitle,
                    )

                MediaType.EPISODE ->
                    MediaSeerrLookupInput(
                        mediaType = ExternalMediaType.TV,
                        serverId = serverId,
                        rootRatingKey =
                            details.series?.ratingKey?.takeIf(String::isNotBlank)
                                ?: details.grandparentRatingKey?.takeIf(String::isNotBlank),
                        itemRatingKey = itemKey,
                        liveTmdbId = SeerrDeepLinkUrl.extractTmdbId(details.series?.externalGuids.orEmpty()),
                        showTitleFallback = details.series?.title?.takeIf(String::isNotBlank) ?: details.grandparentTitle,
                    )

                else -> return null
            }
        return resolve(principal = principal, input = input)
    }

    suspend fun resolveForArchived(
        principal: MiruPrincipal,
        latest: PlaybackHistoryRecord,
        fallbackRatingKey: String,
    ): MediaSeerrContext? {
        if (!seerrIntegrationEnabled) return null
        val itemKey = latest.media.ratingKey.ifBlank { fallbackRatingKey }
        val input =
            when (latest.media.mediaType.trim().lowercase()) {
                "movie" ->
                    MediaSeerrLookupInput(
                        mediaType = ExternalMediaType.MOVIE,
                        serverId = latest.serverId,
                        rootRatingKey = itemKey,
                        itemRatingKey = itemKey,
                    )

                "show" ->
                    MediaSeerrLookupInput(
                        mediaType = ExternalMediaType.TV,
                        serverId = latest.serverId,
                        rootRatingKey = itemKey,
                        itemRatingKey = itemKey,
                        showTitleFallback = latest.media.title,
                    )

                "season" ->
                    MediaSeerrLookupInput(
                        mediaType = ExternalMediaType.TV,
                        serverId = latest.serverId,
                        rootRatingKey = null,
                        itemRatingKey = itemKey,
                        showTitleFallback = latest.media.grandparentTitle ?: latest.media.parentTitle,
                    )

                "episode" ->
                    MediaSeerrLookupInput(
                        mediaType = ExternalMediaType.TV,
                        serverId = latest.serverId,
                        rootRatingKey = null,
                        itemRatingKey = itemKey,
                        showTitleFallback = latest.media.grandparentTitle,
                    )

                else -> return null
            }
        return resolve(principal = principal, input = input)
    }

    private suspend fun resolve(
        principal: MiruPrincipal,
        input: MediaSeerrLookupInput,
    ): MediaSeerrContext? {
        val integration = externalIntegrationRepository.findByType(IntegrationType.SEERR).getOrNull() ?: return null
        val settings = SeerrConfigJson.parse(integration.configJson)
        val contextRecord = seerrRequestRepository.findMediaSeerrContext(input).getOrNull() ?: return null

        val canSeeSeerrUrl = principal.isAdmin() || settings.showExternalUrlToViewers
        val seerrUrl =
            if (canSeeSeerrUrl) {
                SeerrDeepLinkUrl.buildTitleUrl(
                    externalUrl = settings.externalUrl,
                    mediaType = input.mediaType,
                    tmdbId = contextRecord.tmdbId,
                )
            } else {
                null
            }

        val visibleRecords =
            if (principal.isAdmin()) {
                contextRecord.requests
            } else {
                contextRecord.requests.filter { isViewerRequest(principal, it) }
            }

        if (seerrUrl == null && visibleRecords.isEmpty()) {
            return null
        }

        val entries =
            if (principal.isAdmin()) {
                mapAdminEntries(principal = principal, records = visibleRecords)
            } else {
                mapViewerEntries(principal = principal, records = visibleRecords)
            }

        return MediaSeerrContext(
            seerrUrl = seerrUrl,
            tmdbId = contextRecord.tmdbId,
            requests = entries,
        )
    }

    private suspend fun mapAdminEntries(
        principal: MiruPrincipal,
        records: List<MediaSeerrRequestRecord>,
    ): List<MediaSeerrRequestEntry> {
        if (records.isEmpty()) return emptyList()
        val identities = loadAdminIdentities(records)
        return records.map { rec ->
            MediaSeerrRequestEntry(
                requestId = rec.requestId,
                is4k = rec.is4k,
                requestStatus = rec.requestStatus,
                mediaStatus = rec.mediaStatus,
                requesterDisplayName = resolveAdminDisplayName(rec, identities),
                miruUserId = rec.miruUserId,
                miruAccountId = rec.miruAccountId,
                requesterMatched = rec.miruAccountId != null || rec.miruUserId != null,
                requestedByViewer = isViewerRequest(principal, rec),
                requestedAtMs = rec.requestedAtMs,
                availableAtMs = rec.availableAtMs,
            )
        }
    }

    private fun mapViewerEntries(
        principal: MiruPrincipal,
        records: List<MediaSeerrRequestRecord>,
    ): List<MediaSeerrRequestEntry> {
        if (records.isEmpty()) return emptyList()
        val selfLabel =
            principal.displayName.normalizedDisplayName()
                ?: principal.username.normalizedDisplayName()
                ?: SELF_REQUESTER_LABEL
        return records.map { rec ->
            MediaSeerrRequestEntry(
                requestId = rec.requestId,
                is4k = rec.is4k,
                requestStatus = rec.requestStatus,
                mediaStatus = rec.mediaStatus,
                requesterDisplayName = selfLabel,
                miruUserId = null,
                miruAccountId = null,
                requesterMatched = true,
                requestedByViewer = true,
                requestedAtMs = rec.requestedAtMs,
                availableAtMs = rec.availableAtMs,
            )
        }
    }

    private suspend fun loadAdminIdentities(records: List<MediaSeerrRequestRecord>): AdminIdentityBundle {
        val mediaUserIds = records.mapNotNullTo(LinkedHashSet()) { it.miruUserId }
        val accountIds = records.mapNotNullTo(LinkedHashSet()) { it.miruAccountId }
        val mediaIdentities =
            if (userRepository != null && mediaUserIds.isNotEmpty()) {
                ViewerIdentityResolver
                    .resolveMediaUserIdentities(
                        userRepository = userRepository,
                        authAccountRepository = authAccountRepository,
                        mediaUserIds = mediaUserIds,
                    ).getOrNull()
                    .orEmpty()
            } else {
                emptyMap()
            }
        val accountProfiles =
            if (authAccountRepository != null && accountIds.isNotEmpty()) {
                authAccountRepository.findProfilesByIds(accountIds).getOrNull().orEmpty()
            } else {
                emptyMap()
            }
        return AdminIdentityBundle(
            mediaIdentities = mediaIdentities,
            accountProfiles = accountProfiles,
        )
    }

    private fun resolveAdminDisplayName(
        record: MediaSeerrRequestRecord,
        identities: AdminIdentityBundle,
    ): String {
        val accountProfile = record.miruAccountId?.let { identities.accountProfiles[it] }
        val mediaIdentity = record.miruUserId?.let { identities.mediaIdentities[it] }
        return accountProfile?.displayName.normalizedDisplayName()
            ?: mediaIdentity?.displayName.normalizedDisplayName()
            ?: accountProfile?.username.normalizedDisplayName()
            ?: mediaIdentity?.user?.username.normalizedDisplayName()
            ?: record.requesterDisplayName.normalizedDisplayName()
            ?: UNKNOWN_REQUESTER_LABEL
    }

    private fun isViewerRequest(
        principal: MiruPrincipal,
        record: MediaSeerrRequestRecord,
    ): Boolean {
        val matchesAccount = principal.accountId.isNotBlank() && record.miruAccountId == principal.accountId
        val matchesMediaUser = record.miruUserId != null && record.miruUserId in principal.linkedMediaUserIds
        return matchesAccount || matchesMediaUser
    }

    private data class AdminIdentityBundle(
        val mediaIdentities: Map<String, ResolvedMediaUserIdentity>,
        val accountProfiles: Map<String, AuthAccountProfileRecord>,
    )

    companion object {
        private const val UNKNOWN_REQUESTER_LABEL = "Unknown requester"
        private const val SELF_REQUESTER_LABEL = "You"
    }
}
