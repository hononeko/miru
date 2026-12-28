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
import app.hononeko.miru.persistence.model.MediaSeerrRequestRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.repository.SeerrRequestRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import app.hononeko.miru.requests.CanonicalRequestStatus
import java.util.Locale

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
    private val mediaRequestRepository: MediaRequestRepository? = null,
    private val canonicalRequestSourceRegistry: CanonicalRequestSourceRegistry? = null,
) {
    private val hasUnifiedPipeline: Boolean
        get() = mediaRequestRepository != null && canonicalRequestSourceRegistry != null

    suspend fun resolveForLive(
        principal: MiruPrincipal,
        serverId: String?,
        details: MediaItemDetails,
        fallbackRatingKey: String,
    ): MediaSeerrContext? {
        if (!hasUnifiedPipeline && !seerrIntegrationEnabled) return null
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
        if (!hasUnifiedPipeline && !seerrIntegrationEnabled) return null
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
        if (mediaRequestRepository != null && canonicalRequestSourceRegistry != null) {
            return resolveUnified(principal, input, mediaRequestRepository, canonicalRequestSourceRegistry)
        }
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

    private suspend fun resolveUnified(
        principal: MiruPrincipal,
        input: MediaSeerrLookupInput,
        unifiedRepository: MediaRequestRepository,
        sourceRegistry: CanonicalRequestSourceRegistry,
    ): MediaSeerrContext? {
        val availability = sourceRegistry.availability().getOrNull() ?: return null
        if (availability.configuredSourceCount == 0) return null

        val contextRecord = unifiedRepository.findMediaRequestContext(input).getOrNull() ?: return null
        val providersByKey =
            sourceRegistry
                .listSources()
                .getOrNull()
                .orEmpty()
                .associateBy { it.source.providerType.lowercase(Locale.ROOT) to it.source.instanceId }

        val seerrIntegration =
            if (seerrIntegrationEnabled) {
                externalIntegrationRepository.findByType(IntegrationType.SEERR).getOrNull()
            } else {
                null
            }
        val seerrSettings = seerrIntegration?.let { SeerrConfigJson.parse(it.configJson) }
        val canSeeSeerrUrl = principal.isAdmin() || seerrSettings?.showExternalUrlToViewers == true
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
            unifiedRepository
                .findAllSourceSettings()
                .getOrNull()
                .orEmpty()
                .associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }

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
        val identities = loadAdminIdentities(records.map { it.toLegacyForIdentity() })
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
                requesterDisplayName = resolveAdminDisplayName(rec.toLegacyForIdentity(), identities),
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

    private fun MediaRequestProvenanceRecord.toLegacyForIdentity(): MediaSeerrRequestRecord =
        MediaSeerrRequestRecord(
            requestId = legacyRequestId,
            requestStatus = requestStatus.toExternalRequestStatus(),
            mediaStatus = mediaStatus.toExternalMediaAvailabilityStatus(),
            is4k = is4k,
            tmdbId = tmdbId,
            requesterDisplayName = requesterDisplayName,
            miruUserId = miruUserId,
            miruAccountId = miruAccountId,
            requestedAtMs = requestedAtMs,
            availableAtMs = availableAtMs,
        )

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
