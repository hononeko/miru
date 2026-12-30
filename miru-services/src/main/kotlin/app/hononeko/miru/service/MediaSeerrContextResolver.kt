package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.domain.normalizedDisplayName
import app.hononeko.miru.integration.ExternalMediaAvailabilityStatus
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.ExternalRequestStatus
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.integration.SeerrConfigJson
import app.hononeko.miru.integration.SeerrDeepLinkUrl
import app.hononeko.miru.persistence.model.AuthAccountProfileRecord
import app.hononeko.miru.persistence.model.MediaRequestProvenanceRecord
import app.hononeko.miru.persistence.model.MediaSeerrLookupInput
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.activeRequestSourceKeys
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import app.hononeko.miru.requests.CanonicalRequestStatus
import java.util.Locale
import app.hononeko.miru.identity.ResolvedMediaUserIdentity
import app.hononeko.miru.identity.ViewerIdentityResolver

/**
 * RBAC-filtered Seerr request entry attached to a media item's details response (MRU-264).
 */
data class MediaSeerrRequestEntry(
    val requestId: Long,
    val id: String? = null,
    val sourceType: String? = null,
    val sourceDisplayName: String? = null,
    val externalRequestId: String? = null,
    val externalUrl: String? = null,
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
 * Resolves optional browser deep-links and RBAC-safe request provenance for movies and TV
 * items (resolving seasons and episodes to their parent show) across canonical request sources.
 *
 * Skips all database reads when no request sources are configured or for non-movie/TV media types.
 */
class MediaSeerrContextResolver(
    private val externalIntegrationRepository: ExternalIntegrationRepository,
    private val mediaRequestRepository: MediaRequestRepository,
    private val canonicalRequestSourceRegistry: CanonicalRequestSourceRegistry,
    private val userRepository: UserRepository? = null,
    private val authAccountRepository: AuthAccountRepository? = null,
    private val seerrIntegrationEnabled: Boolean = true,
    private val externalIntegrationService: ExternalIntegrationService? = null,
    private val mediaRequestsEnabled: Boolean = true,
    private val reportedIssuesEnabled: Boolean = true,
) {
    suspend fun resolveForLive(
        principal: MiruPrincipal,
        serverId: String?,
        details: MediaItemDetails,
        fallbackRatingKey: String,
    ): MediaSeerrContext? {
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
        val seerrSummary =
            if (seerrIntegrationEnabled) {
                externalIntegrationService?.get(IntegrationType.SEERR)?.getOrNull()
                    ?: externalIntegrationRepository.findByType(IntegrationType.SEERR).getOrNull()?.let { rec ->
                        app.hononeko.miru.integration.ExternalIntegrationSummary(
                            id = rec.id,
                            type = rec.integrationType,
                            baseUrl = rec.baseUrl,
                            enabled = rec.enabled,
                            hasSecret = !rec.encryptedSecret.isNullOrBlank(),
                            configJson = rec.configJson,
                            createdAtMs = rec.createdAtMs,
                            updatedAtMs = rec.updatedAtMs,
                            envManaged = false,
                        )
                    }
            } else {
                null
            }
        val seerrSettings =
            seerrSummary?.let { SeerrConfigJson.parse(it.configJson, recordEnabled = it.enabled) }
        val activeSeerrSettings = seerrSettings?.takeIf { seerrSummary.enabled }
        val seerrRequestsActive = mediaRequestsEnabled && activeSeerrSettings?.requestsEnabled == true
        val seerrIssuesActive = reportedIssuesEnabled && activeSeerrSettings?.issuesEnabled == true
        val seerrAnyFeatureActive = seerrRequestsActive || seerrIssuesActive

        val providers =
            if (mediaRequestsEnabled) {
                canonicalRequestSourceRegistry.listSources().getOrNull().orEmpty()
            } else {
                emptyList()
            }
        val sourceSettings =
            if (mediaRequestsEnabled && providers.isNotEmpty()) {
                mediaRequestRepository.findAllSourceSettings().getOrNull().orEmpty()
            } else {
                emptyList()
            }
        val activeRequestSources =
            if (mediaRequestsEnabled) {
                activeRequestSourceKeys(providers, sourceSettings)
            } else {
                emptySet()
            }

        if (activeRequestSources.isEmpty() && !seerrAnyFeatureActive) {
            return null
        }

        val contextRecord =
            mediaRequestRepository
                .findMediaRequestContext(input.copy(activeSources = activeRequestSources))
                .getOrNull()
                ?: return null
        val providersByKey =
            providers.associateBy { it.source.providerType.lowercase(Locale.ROOT) to it.source.instanceId }

        val canSeeSeerrUrl =
            when {
                !seerrAnyFeatureActive -> false
                principal.isAdmin() -> true
                else -> seerrRequestsActive && seerrSettings.showExternalUrlToViewers
            }
        val seerrUrl =
            if (seerrSettings != null && canSeeSeerrUrl) {
                SeerrDeepLinkUrl.buildTitleUrl(
                    externalUrl = seerrSettings.externalUrl,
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
                contextRecord.requests.filter { isViewerUnifiedRequest(principal, it) }
            }

        if (seerrUrl == null && visibleRecords.isEmpty()) {
            return null
        }

        val canonicalMediaType =
            if (input.mediaType == ExternalMediaType.TV) {
                CanonicalRequestMediaType.TV
            } else {
                CanonicalRequestMediaType.MOVIE
            }

        val sourceSettingsByKey =
            sourceSettings.associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }

        val entries =
            if (principal.isAdmin()) {
                mapUnifiedAdminEntries(principal, visibleRecords, providersByKey, canonicalMediaType, contextRecord.tmdbId)
            } else {
                mapUnifiedViewerEntries(
                    principal = principal,
                    records = visibleRecords,
                    providersByKey = providersByKey,
                    sourceSettingsByKey = sourceSettingsByKey,
                    canonicalMediaType = canonicalMediaType,
                    contextTmdbId = contextRecord.tmdbId,
                    canSeeSeerrUrl = canSeeSeerrUrl,
                )
            }

        return MediaSeerrContext(
            seerrUrl = seerrUrl,
            tmdbId = contextRecord.tmdbId,
            requests = entries,
        )
    }

    private suspend fun mapUnifiedAdminEntries(
        principal: MiruPrincipal,
        records: List<MediaRequestProvenanceRecord>,
        providersByKey: Map<Pair<String, String>, app.hononeko.miru.requests.CanonicalRequestProvider>,
        canonicalMediaType: CanonicalRequestMediaType,
        contextTmdbId: Long?,
    ): List<MediaSeerrRequestEntry> {
        if (records.isEmpty()) return emptyList()
        val identities = loadAdminIdentities(records)
        return records.map { rec ->
            val srcType = rec.sourceType.lowercase(Locale.ROOT)
            val provider = providersByKey[srcType to rec.sourceInstanceId]
            val externalUrl =
                provider?.buildDeepLinkUrl(
                    externalRequestId = rec.externalRequestId,
                    mediaType = canonicalMediaType,
                    tmdbId = rec.tmdbId ?: contextTmdbId,
                )
            MediaSeerrRequestEntry(
                requestId = rec.legacyRequestId,
                id = rec.id,
                sourceType = srcType,
                sourceDisplayName =
                    provider?.source?.displayName
                        ?: srcType.replaceFirstChar { it.titlecase(Locale.ROOT) },
                externalRequestId = rec.externalRequestId,
                externalUrl = externalUrl,
                is4k = rec.is4k,
                requestStatus = rec.requestStatus.toExternalRequestStatus(),
                mediaStatus = rec.mediaStatus.toExternalMediaAvailabilityStatus(),
                requesterDisplayName = resolveAdminDisplayName(rec, identities),
                miruUserId = rec.miruUserId,
                miruAccountId = rec.miruAccountId,
                requesterMatched = rec.miruAccountId != null || rec.miruUserId != null,
                requestedByViewer = isViewerUnifiedRequest(principal, rec),
                requestedAtMs = rec.requestedAtMs,
                availableAtMs = rec.availableAtMs,
            )
        }
    }

    private fun mapUnifiedViewerEntries(
        principal: MiruPrincipal,
        records: List<MediaRequestProvenanceRecord>,
        providersByKey: Map<Pair<String, String>, app.hononeko.miru.requests.CanonicalRequestProvider>,
        sourceSettingsByKey: Map<Pair<String, String>, app.hononeko.miru.persistence.model.MediaRequestSourceSettingsRecord>,
        canonicalMediaType: CanonicalRequestMediaType,
        contextTmdbId: Long?,
        canSeeSeerrUrl: Boolean,
    ): List<MediaSeerrRequestEntry> {
        if (records.isEmpty()) return emptyList()
        val selfLabel =
            principal.displayName.normalizedDisplayName()
                ?: principal.username.normalizedDisplayName()
                ?: SELF_REQUESTER_LABEL
        return records.map { rec ->
            val srcType = rec.sourceType.lowercase(Locale.ROOT)
            val provider = providersByKey[srcType to rec.sourceInstanceId]
            val canSeeSourceUrl =
                if (srcType == IntegrationType.SEERR.wireValue) {
                    canSeeSeerrUrl
                } else {
                    sourceSettingsByKey[srcType to rec.sourceInstanceId]?.showExternalUrlToViewers == true
                }
            val externalUrl =
                if (canSeeSourceUrl) {
                    provider?.buildDeepLinkUrl(
                        externalRequestId = rec.externalRequestId,
                        mediaType = canonicalMediaType,
                        tmdbId = rec.tmdbId ?: contextTmdbId,
                        forAdmin = false,
                    )
                } else {
                    null
                }
            MediaSeerrRequestEntry(
                requestId = rec.legacyRequestId,
                id = rec.id,
                sourceType = srcType,
                sourceDisplayName =
                    provider?.source?.displayName
                        ?: srcType.replaceFirstChar { it.titlecase(Locale.ROOT) },
                externalRequestId = rec.externalRequestId,
                externalUrl = externalUrl,
                is4k = rec.is4k,
                requestStatus = rec.requestStatus.toExternalRequestStatus(),
                mediaStatus = rec.mediaStatus.toExternalMediaAvailabilityStatus(),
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

    private fun isViewerUnifiedRequest(
        principal: MiruPrincipal,
        record: MediaRequestProvenanceRecord,
    ): Boolean {
        val matchesAccount = principal.accountId.isNotBlank() && record.miruAccountId == principal.accountId
        val matchesMediaUser = record.miruUserId != null && record.miruUserId in principal.linkedMediaUserIds
        return matchesAccount || matchesMediaUser
    }

    private fun CanonicalRequestStatus.toExternalRequestStatus(): ExternalRequestStatus =
        when (this) {
            CanonicalRequestStatus.PENDING -> ExternalRequestStatus.PENDING
            CanonicalRequestStatus.APPROVED,
            CanonicalRequestStatus.QUEUED,
            CanonicalRequestStatus.DOWNLOADING,
            -> ExternalRequestStatus.APPROVED
            CanonicalRequestStatus.COMPLETED -> ExternalRequestStatus.COMPLETED
            CanonicalRequestStatus.DECLINED,
            CanonicalRequestStatus.CANCELLED,
            -> ExternalRequestStatus.DECLINED
            CanonicalRequestStatus.FAILED -> ExternalRequestStatus.FAILED
            CanonicalRequestStatus.UNKNOWN -> ExternalRequestStatus.UNKNOWN
        }

    private fun CanonicalMediaAvailabilityStatus.toExternalMediaAvailabilityStatus(): ExternalMediaAvailabilityStatus =
        when (this) {
            CanonicalMediaAvailabilityStatus.PENDING -> ExternalMediaAvailabilityStatus.PENDING
            CanonicalMediaAvailabilityStatus.PROCESSING -> ExternalMediaAvailabilityStatus.PROCESSING
            CanonicalMediaAvailabilityStatus.PARTIALLY_AVAILABLE -> ExternalMediaAvailabilityStatus.PARTIALLY_AVAILABLE
            CanonicalMediaAvailabilityStatus.AVAILABLE -> ExternalMediaAvailabilityStatus.AVAILABLE
            CanonicalMediaAvailabilityStatus.DELETED -> ExternalMediaAvailabilityStatus.DELETED
            CanonicalMediaAvailabilityStatus.UNKNOWN -> ExternalMediaAvailabilityStatus.UNKNOWN
        }

    private suspend fun loadAdminIdentities(records: List<MediaRequestProvenanceRecord>): AdminIdentityBundle {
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
        record: MediaRequestProvenanceRecord,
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

    private data class AdminIdentityBundle(
        val mediaIdentities: Map<String, ResolvedMediaUserIdentity>,
        val accountProfiles: Map<String, AuthAccountProfileRecord>,
    )

    companion object {
        private const val UNKNOWN_REQUESTER_LABEL = "Unknown requester"
        private const val SELF_REQUESTER_LABEL = "You"
    }
}
