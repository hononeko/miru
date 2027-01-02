package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.canonical.CanonicalUnconfiguredSource
import app.hononeko.miru.domain.buildDirectMediaArtworkUrl
import app.hononeko.miru.domain.buildRequestPosterUrl
import app.hononeko.miru.domain.buildThumbUrl
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.normalizeTmdbPosterPath
import app.hononeko.miru.domain.normalizedDisplayName
import app.hononeko.miru.persistence.model.AuthAccountProfileRecord
import app.hononeko.miru.persistence.model.DeduplicatedMediaRequest
import app.hononeko.miru.persistence.model.MediaRequestCacheRecord
import app.hononeko.miru.persistence.model.MediaRequestDeduplicator
import app.hononeko.miru.persistence.model.MediaRequestSourceSettingsRecord
import app.hononeko.miru.persistence.model.MediaRequestSourceStatusRecord
import app.hononeko.miru.persistence.model.activeRequestSourceKeys
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalRequestDecisionKind
import app.hononeko.miru.requests.CanonicalRequestDownload
import app.hononeko.miru.requests.CanonicalRequestEvent
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestQueueView
import app.hononeko.miru.requests.CanonicalRequestSeasonProgress
import app.hononeko.miru.requests.CanonicalRequestSourceOrigin
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import app.hononeko.miru.requests.CanonicalRequestStatus
import app.hononeko.miru.requests.CanonicalRequestTarget
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.util.Locale
import app.hononeko.miru.identity.ResolvedMediaUserIdentity
import app.hononeko.miru.identity.ViewerIdentityResolver
import app.hononeko.miru.persistence.repository.resolveOptionalServerId

private const val DEFAULT_REQUESTS_PAGE_SIZE = 50
private const val MAX_REQUESTS_PAGE_SIZE = 200
private const val UNKNOWN_REQUESTER_DISPLAY = "Unknown requester"

enum class MediaRequestQueueViewFilter(
    val wireValue: String,
    val canonicalView: CanonicalRequestQueueView?,
) {
    NEEDS_APPROVAL("needs_approval", CanonicalRequestQueueView.NEEDS_APPROVAL),
    IN_PROGRESS("in_progress", CanonicalRequestQueueView.IN_PROGRESS),
    FAILED("failed", CanonicalRequestQueueView.FAILED),
    DONE("done", CanonicalRequestQueueView.DONE),
    ALL("all", null),
    ;

    companion object {
        fun parse(raw: String?): MediaRequestQueueViewFilter? =
            when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "needs_approval" -> NEEDS_APPROVAL
                "in_progress" -> IN_PROGRESS
                "failed" -> FAILED
                "done" -> DONE
                "all" -> ALL
                else -> null
            }
    }
}

enum class MediaRequestQueueSort(
    val wireValue: String,
) {
    REQUESTED_DESC("requested_desc"),
    UPDATED_DESC("updated_desc"),
    ;

    companion object {
        fun parse(raw: String?): MediaRequestQueueSort? =
            when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "requested_desc" -> REQUESTED_DESC
                "updated_desc" -> UPDATED_DESC
                else -> null
            }
    }
}

data class MediaRequestQueueCounts(
    val needsApproval: Int = 0,
    val inProgress: Int = 0,
    val failed: Int = 0,
    val done: Int = 0,
    val total: Int = 0,
)

data class MediaRequestSummaryResult(
    val hasSources: Boolean,
    val configuredSourceCount: Int,
    val enabledSourceCount: Int,
    val counts: MediaRequestQueueCounts,
)

data class MediaRequestSourceInfo(
    val sourceType: String,
    val sourceInstanceId: String,
    val displayName: String,
    val serverId: String? = null,
    val requestsEnabled: Boolean,
    val accessMode: CanonicalAccessMode,
    val effectiveDecisions: Set<CanonicalRequestDecisionKind>,
    val supportedDecisions: Set<CanonicalRequestDecisionKind>,
    val supportsDeclineReason: Boolean,
    val supportsCancelReason: Boolean,
    val supportsEvents: Boolean,
    val externalUrl: String? = null,
    val lastSyncedAtMs: Long? = null,
    val lastError: String? = null,
    val triageDisabledByAdmin: Boolean = false,
)

data class MediaRequestMirroredSourceInfo(
    val sourceType: String,
    val sourceInstanceId: String,
    val displayName: String,
    val externalRequestId: String,
    val externalUrl: String? = null,
)

data class MediaRequestItem(
    val id: String,
    val sourceType: String,
    val sourceInstanceId: String,
    val sourceDisplayName: String,
    val serverId: String? = null,
    val externalRequestId: String,
    val requestStatus: CanonicalRequestStatus,
    val queueView: CanonicalRequestQueueView,
    val mediaStatus: CanonicalMediaAvailabilityStatus,
    val is4k: Boolean,
    val mediaType: CanonicalRequestMediaType,
    val title: String,
    val year: Int? = null,
    val seasons: List<Int> = emptyList(),
    val seasonProgress: List<CanonicalRequestSeasonProgress> = emptyList(),
    val tmdbId: Long? = null,
    val tvdbId: Long? = null,
    val mediaEntityId: Long? = null,
    val liveServerId: String? = null,
    val liveRatingKey: String? = null,
    val thumbUrl: String? = null,
    val mediaAvailable: Boolean = false,
    val requesterDisplayName: String,
    val miruUserId: String? = null,
    val miruAccountId: String? = null,
    val requesterMatched: Boolean = false,
    val sourceOrigin: CanonicalRequestSourceOrigin = CanonicalRequestSourceOrigin.UNKNOWN,
    val outcomeReason: String? = null,
    val targets: List<CanonicalRequestTarget> = emptyList(),
    val download: CanonicalRequestDownload? = null,
    val externalUrl: String? = null,
    val mirroredSources: List<MediaRequestMirroredSourceInfo> = emptyList(),
    val availableDecisions: Set<CanonicalRequestDecisionKind> = emptySet(),
    val sourceAccessMode: CanonicalAccessMode = CanonicalAccessMode.FULL,
    val supportsDeclineReason: Boolean = false,
    val supportsCancelReason: Boolean = false,
    val requestedAtMs: Long,
    val approvedAtMs: Long? = null,
    val availableAtMs: Long? = null,
    val updatedAtMs: Long? = null,
    val syncedAtMs: Long,
)

data class MediaRequestListResult(
    val items: List<MediaRequestItem>,
    val totalCount: Int,
    val page: Int,
    val pageSize: Int,
    val counts: MediaRequestQueueCounts,
    val sources: List<MediaRequestSourceInfo>,
    val unconfiguredSources: List<CanonicalUnconfiguredSource>,
)

data class MediaRequestDetailResult(
    val item: MediaRequestItem,
    val events: List<CanonicalRequestEvent>,
    val eventsSupported: Boolean,
    val eventsError: String? = null,
)

/**
 * Provider-agnostic admin query service for Miru's unified `/requests` queue, summary badge, and
 * detail sheet (MRU-324). Operates purely over [CanonicalRequestSourceRegistry] and
 * [MediaRequestRepository] with zero vendor branching.
 */
class MediaRequestQueryService(
    private val sourceRegistry: CanonicalRequestSourceRegistry,
    private val mediaRequestRepository: MediaRequestRepository,
    private val mediaServerRepository: MediaServerRepository,
    private val userRepository: UserRepository,
    private val authAccountRepository: AuthAccountRepository,
    private val allowTriageByConfig: Boolean = true,
) {
    suspend fun getSummary(principal: MiruPrincipal): Either<MiruError, MediaRequestSummaryResult> =
        either {
            principal.requireAdmin().bind()
            val discovery = sourceRegistry.discover().bind()
            val availability = discovery.availability
            val providers = discovery.providers
            val sourceSettings =
                if (providers.any { it.source.serverId != null }) {
                    mediaRequestRepository.findAllSourceSettings().bind()
                } else {
                    emptyList()
                }
            val activeKeys = activeRequestSourceKeys(providers, sourceSettings)
            val records =
                if (activeKeys.isEmpty()) {
                    emptyList()
                } else {
                    mediaRequestRepository.findAll().bind().filter { rec ->
                        (rec.sourceType.lowercase(Locale.ROOT) to rec.sourceInstanceId) in activeKeys
                    }
                }
            val deduplicated = MediaRequestDeduplicator.deduplicate(records)
            MediaRequestSummaryResult(
                hasSources = activeKeys.isNotEmpty(),
                configuredSourceCount = availability.configuredSourceCount,
                enabledSourceCount = activeKeys.size,
                counts = computeQueueCounts(deduplicated),
            )
        }

    @Suppress("LongParameterList")
    suspend fun listRequests(
        principal: MiruPrincipal,
        viewRaw: String? = null,
        sourceRaw: String? = null,
        serverId: String? = null,
        mediaTypeRaw: String? = null,
        requesterId: String? = null,
        q: String? = null,
        sortRaw: String? = null,
        page: Int = 1,
        pageSize: Int = DEFAULT_REQUESTS_PAGE_SIZE,
    ): Either<MiruError, MediaRequestListResult> =
        either {
            principal.requireAdmin().bind()
            val params = validateListParams(viewRaw, mediaTypeRaw, sortRaw, page, pageSize).bind()
            val normalizedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            val normalizedSource = sourceRaw?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
            val normalizedRequesterId = requesterId?.trim()?.takeIf(String::isNotEmpty)
            val normalizedQuery = q?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)

            val discovery = sourceRegistry.discover().bind()
            val providers = discovery.providers
            val availability = discovery.availability
            val statuses = mediaRequestRepository.findAllSourceStatuses().bind()
            val settings = mediaRequestRepository.findAllSourceSettings().bind()
            val allRecords = mediaRequestRepository.findAll().bind()

            val providerByKey =
                providers.associateBy { it.source.providerType.lowercase(Locale.ROOT) to it.source.instanceId }
            val statusByKey =
                statuses.associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
            val settingsByKey =
                settings.associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
            val activeKeys = activeRequestSourceKeys(providers, settings)
            val activeProviders =
                providers.filter { provider ->
                    (provider.source.providerType.lowercase(Locale.ROOT) to provider.source.instanceId) in activeKeys
                }
            val sourceInfos = buildSourceInfos(activeProviders, statusByKey, settingsByKey)

            val activeRecords =
                if (activeKeys.isEmpty()) {
                    emptyList()
                } else {
                    allRecords.filter { rec ->
                        (rec.sourceType.lowercase(Locale.ROOT) to rec.sourceInstanceId) in activeKeys
                    }
                }
            val deduplicated = MediaRequestDeduplicator.deduplicate(activeRecords)

            val requesterEquivalenceIds =
                if (normalizedRequesterId != null) {
                    val links = authAccountRepository.findAllMediaUserLinks().bind()
                    buildRequesterEquivalenceSet(normalizedRequesterId, links)
                } else {
                    null
                }

            // Resolve requester identities only when search or requester filter needs them, or for visible page
            val preFiltered =
                deduplicated.filter { entry ->
                    val merged = entry.merged
                    val matchesSource =
                        normalizedSource == null ||
                            merged.sourceType.equals(normalizedSource, ignoreCase = true) ||
                            entry.mirroredPartners.any { it.sourceType.equals(normalizedSource, ignoreCase = true) }
                    val matchesServer =
                        normalizedServerId == null ||
                            merged.serverId == normalizedServerId ||
                            entry.mirroredPartners.any { it.serverId == normalizedServerId }
                    val matchesMediaType = params.mediaType == null || merged.mediaType == params.mediaType
                    val matchesRequester =
                        requesterEquivalenceIds == null ||
                            matchesRequesterIdentity(merged, requesterEquivalenceIds) ||
                            entry.mirroredPartners.any { matchesRequesterIdentity(it, requesterEquivalenceIds) }
                    matchesSource && matchesServer && matchesMediaType && matchesRequester
                }

            val queryFiltered =
                if (normalizedQuery == null) {
                    preFiltered
                } else {
                    val allIdentities = loadRequesterIdentities(preFiltered.map { it.merged }).bind()
                    val missingTitleEntityIds =
                        preFiltered
                            .asSequence()
                            .filter { it.merged.title.isNullOrBlank() }
                            .mapNotNull { it.merged.mediaEntityId }
                            .toCollection(LinkedHashSet())
                    val fallbackEntityMeta =
                        if (missingTitleEntityIds.isEmpty()) {
                            emptyMap()
                        } else {
                            mediaRequestRepository.resolveMediaMetadataForEntities(missingTitleEntityIds).bind()
                        }
                    preFiltered.filter { entry ->
                        val merged = entry.merged
                        val resolvedRequester = resolveRequesterName(merged, allIdentities)
                        val resolvedTitle =
                            merged.title?.trim()?.takeIf(String::isNotEmpty)
                                ?: merged.mediaEntityId?.let { fallbackEntityMeta[it]?.title }
                        matchesSearchQuery(merged, resolvedTitle, resolvedRequester, normalizedQuery)
                    }
                }

            val counts = computeQueueCounts(queryFiltered)

            val viewFiltered =
                params.view.canonicalView?.let { targetView ->
                    queryFiltered.filter { effectiveQueueView(it.merged) == targetView }
                } ?: queryFiltered

            val sorted = sortEntries(viewFiltered, params.sort)
            val offset = (params.page - 1) * params.pageSize
            val pagedEntries = sorted.drop(offset).take(params.pageSize)

            val items = hydrateItems(pagedEntries, providerByKey, statusByKey, settingsByKey).bind()

            MediaRequestListResult(
                items = items,
                totalCount = sorted.size,
                page = params.page,
                pageSize = params.pageSize,
                counts = counts,
                sources = sourceInfos,
                unconfiguredSources = availability.unconfiguredEnabledIntegrations,
            )
        }

    suspend fun getRequestDetail(
        principal: MiruPrincipal,
        requestId: String,
    ): Either<MiruError, MediaRequestDetailResult> =
        either {
            principal.requireAdmin().bind()
            val normalizedId = requestId.trim()
            ensure(normalizedId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid request id",
                    fieldErrors = mapOf("id" to "must not be blank"),
                )
            }

            val target =
                mediaRequestRepository.findById(normalizedId).bind()
                    ?: raise(MiruError.NotFound("Media request", normalizedId))
            val providers = sourceRegistry.listSources().bind()
            val statuses = mediaRequestRepository.findAllSourceStatuses().bind()
            val settings = mediaRequestRepository.findAllSourceSettings().bind()
            val activeKeys = activeRequestSourceKeys(providers, settings)
            val targetKey = target.sourceType.lowercase(Locale.ROOT) to target.sourceInstanceId
            if (targetKey !in activeKeys) {
                raise(MiruError.NotFound("Media request", normalizedId))
            }
            val providerByKey =
                providers.associateBy { it.source.providerType.lowercase(Locale.ROOT) to it.source.instanceId }
            val statusByKey =
                statuses.associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
            val settingsByKey =
                settings.associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }

            // Deduplicate over targeted active mirror candidates only so disabled partners never leak
            val candidateRecords =
                mediaRequestRepository.findMirrorCandidates(target).bind().filter { rec ->
                    (rec.sourceType.lowercase(Locale.ROOT) to rec.sourceInstanceId) in activeKeys
                }
            val entry =
                MediaRequestDeduplicator
                    .deduplicate(candidateRecords)
                    .firstOrNull { dedup ->
                        dedup.primary.id == target.id || dedup.mirroredPartners.any { it.id == target.id }
                    } ?: DeduplicatedMediaRequest(primary = target)

            val item = hydrateItems(listOf(entry), providerByKey, statusByKey, settingsByKey).bind().single()
            val provider = providerByKey[entry.primary.sourceType.lowercase(Locale.ROOT) to entry.primary.sourceInstanceId]
            val eventsSupported = provider?.capabilities?.supportsEvents == true
            val (events, eventsError) =
                if (eventsSupported) {
                    requireNotNull(provider).fetchRequestEvents(entry.primary.externalRequestId).fold(
                        ifLeft = { err -> emptyList<CanonicalRequestEvent>() to redactRequestSyncError(err) },
                        ifRight = { list -> list.sortedByDescending { it.createdAtMs } to null },
                    )
                } else {
                    emptyList<CanonicalRequestEvent>() to null
                }

            MediaRequestDetailResult(
                item = item,
                events = events,
                eventsSupported = eventsSupported,
                eventsError = eventsError,
            )
        }

    suspend fun resolvePosterPath(
        principal: MiruPrincipal,
        requestId: String,
    ): Either<MiruError, String?> =
        either {
            principal.requireAdmin().bind()
            val normalizedId = requestId.trim()
            ensure(normalizedId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid request id",
                    fieldErrors = mapOf("id" to "must not be blank"),
                )
            }
            val target =
                mediaRequestRepository.findById(normalizedId).bind()
                    ?: raise(MiruError.NotFound("Media request", normalizedId))
            val providers = sourceRegistry.listSources().bind()
            val settings = mediaRequestRepository.findAllSourceSettings().bind()
            val activeKeys = activeRequestSourceKeys(providers, settings)
            if ((target.sourceType.lowercase(Locale.ROOT) to target.sourceInstanceId) !in activeKeys) {
                raise(MiruError.NotFound("Media request", normalizedId))
            }
            normalizeTmdbPosterPath(target.detail.posterPath)?.let { return@either it }
            val candidateRecords =
                mediaRequestRepository.findMirrorCandidates(target).bind().filter { rec ->
                    (rec.sourceType.lowercase(Locale.ROOT) to rec.sourceInstanceId) in activeKeys
                }
            val entry =
                MediaRequestDeduplicator
                    .deduplicate(candidateRecords)
                    .firstOrNull { dedup ->
                        dedup.primary.id == target.id || dedup.mirroredPartners.any { it.id == target.id }
                    }
            normalizeTmdbPosterPath(entry?.merged?.detail?.posterPath)
        }

    internal suspend fun hydrateSingleRecord(
        record: MediaRequestCacheRecord,
    ): Either<MiruError, MediaRequestItem> =
        either {
            val providers = sourceRegistry.listSources().bind()
            val statuses = mediaRequestRepository.findAllSourceStatuses().bind()
            val settings = mediaRequestRepository.findAllSourceSettings().bind()
            val providerByKey =
                providers.associateBy { it.source.providerType.lowercase(Locale.ROOT) to it.source.instanceId }
            val statusByKey =
                statuses.associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
            val settingsByKey =
                settings.associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
            val activeKeys = activeRequestSourceKeys(providers, settings)
            val candidateRecords =
                mediaRequestRepository.findMirrorCandidates(record).bind().filter { rec ->
                    (rec.sourceType.lowercase(Locale.ROOT) to rec.sourceInstanceId) in activeKeys
                }
            val entry =
                MediaRequestDeduplicator
                    .deduplicate(candidateRecords)
                    .firstOrNull { dedup ->
                        dedup.primary.id == record.id || dedup.mirroredPartners.any { it.id == record.id }
                    } ?: DeduplicatedMediaRequest(primary = record)
            hydrateItems(
                entries = listOf(entry),
                providerByKey = providerByKey,
                statusByKey = statusByKey,
                settingsByKey = settingsByKey,
            ).bind().single()
        }

    private suspend fun hydrateItems(
        entries: List<DeduplicatedMediaRequest>,
        providerByKey: Map<Pair<String, String>, CanonicalRequestProvider>,
        statusByKey: Map<Pair<String, String>, MediaRequestSourceStatusRecord>,
        settingsByKey: Map<Pair<String, String>, MediaRequestSourceSettingsRecord> = emptyMap(),
    ): Either<MiruError, List<MediaRequestItem>> =
        either {
            if (entries.isEmpty()) return@either emptyList()
            val mergedRecords = entries.map { it.merged }
            val entityIds = mergedRecords.mapNotNullTo(LinkedHashSet()) { it.mediaEntityId }
            val entityMeta = mediaRequestRepository.resolveMediaMetadataForEntities(entityIds).bind()
            val identities = loadRequesterIdentities(mergedRecords).bind()

            entries.map { entry ->
                val merged = entry.merged
                val primary = entry.primary
                val key = primary.sourceType.lowercase(Locale.ROOT) to primary.sourceInstanceId
                val provider = providerByKey[key]
                val statusRecord = statusByKey[key]
                val sourceSettings = settingsByKey[key]
                val meta = merged.mediaEntityId?.let { entityMeta[it] }
                val (effectiveMode, effectiveDecisions) =
                    resolveItemSourceAccess(provider, statusRecord, sourceSettings)
                val availableDecisions = computeAllowedDecisionsForRequest(merged, effectiveDecisions)
                val liveServerId = meta?.liveServerId
                val liveRatingKey = meta?.liveRatingKey
                val posterPath = normalizeTmdbPosterPath(merged.detail.posterPath)
                val thumbUrl =
                    when {
                        liveRatingKey != null && meta.thumbPath != null ->
                            buildThumbUrl(liveRatingKey, meta.thumbPath, liveServerId)
                        posterPath != null ->
                            buildRequestPosterUrl(primary.id, posterPath)
                        liveRatingKey != null && liveServerId != null ->
                            buildDirectMediaArtworkUrl(liveRatingKey, "thumb", liveServerId)
                        else -> null
                    }
                val resolvedTitle =
                    merged.title?.trim()?.takeIf(String::isNotEmpty)
                        ?: meta?.title?.trim()?.takeIf(String::isNotEmpty)
                        ?: fallbackTitle(merged)
                val mirroredSources = buildMirroredSourceInfos(entry, providerByKey)
                val externalUrl =
                    provider?.buildDeepLinkUrl(
                        externalRequestId = primary.externalRequestId,
                        mediaType = merged.mediaType,
                        tmdbId = merged.tmdbId,
                    )
                MediaRequestItem(
                    id = primary.id,
                    sourceType = primary.sourceType,
                    sourceInstanceId = primary.sourceInstanceId,
                    sourceDisplayName =
                        provider?.source?.displayName
                            ?: primary.sourceType.replaceFirstChar { it.titlecase(Locale.ROOT) },
                    serverId = primary.serverId,
                    externalRequestId = primary.externalRequestId,
                    requestStatus = merged.requestStatus,
                    queueView = effectiveQueueView(merged),
                    mediaStatus = merged.mediaStatus,
                    is4k = merged.is4k,
                    mediaType = merged.mediaType,
                    title = resolvedTitle,
                    year = merged.year ?: meta?.year,
                    seasons = merged.seasons,
                    seasonProgress = merged.detail.seasonProgress,
                    tmdbId = merged.tmdbId,
                    tvdbId = merged.tvdbId,
                    mediaEntityId = merged.mediaEntityId,
                    liveServerId = liveServerId,
                    liveRatingKey = liveRatingKey,
                    thumbUrl = thumbUrl,
                    mediaAvailable = meta?.isAvailable == true && liveRatingKey != null,
                    requesterDisplayName = resolveRequesterName(merged, identities),
                    miruUserId = merged.miruUserId,
                    miruAccountId = merged.miruAccountId,
                    requesterMatched = merged.miruAccountId != null || merged.miruUserId != null,
                    sourceOrigin = merged.sourceOrigin,
                    outcomeReason = merged.detail.outcomeReason,
                    targets = merged.detail.targets,
                    download = merged.detail.download,
                    externalUrl = externalUrl,
                    mirroredSources = mirroredSources,
                    availableDecisions = availableDecisions,
                    sourceAccessMode = effectiveMode,
                    supportsDeclineReason = provider?.capabilities?.supportsDeclineReason == true,
                    supportsCancelReason = provider?.capabilities?.supportsCancelReason == true,
                    requestedAtMs = merged.requestedAtMs,
                    approvedAtMs = merged.approvedAtMs,
                    availableAtMs = merged.availableAtMs,
                    updatedAtMs = merged.updatedAtMs,
                    syncedAtMs = merged.syncedAtMs,
                )
            }
        }

    private fun resolveItemSourceAccess(
        provider: CanonicalRequestProvider?,
        statusRecord: MediaRequestSourceStatusRecord?,
        sourceSettings: MediaRequestSourceSettingsRecord?,
    ): Pair<CanonicalAccessMode, Set<CanonicalRequestDecisionKind>> {
        val syncEnabled =
            if (provider?.source?.serverId != null) {
                (sourceSettings?.syncEnabled ?: true) && provider.isEnabled
            } else {
                provider?.isEnabled ?: true
            }
        val allowTriage = allowTriageByConfig && (provider?.isTriageAllowed ?: true)
        val baseMode =
            when {
                provider == null -> CanonicalAccessMode.UNAVAILABLE
                statusRecord != null -> statusRecord.accessMode
                provider.capabilities.supportedDecisions.isEmpty() -> CanonicalAccessMode.READ_ONLY
                else -> CanonicalAccessMode.FULL
            }
        val effectiveMode =
            when {
                !syncEnabled -> CanonicalAccessMode.DISABLED
                !allowTriage && baseMode == CanonicalAccessMode.FULL -> CanonicalAccessMode.READ_ONLY
                else -> baseMode
            }
        val baseDecisions =
            when {
                provider == null -> emptySet()
                statusRecord != null -> statusRecord.effectiveDecisions
                else -> provider.capabilities.supportedDecisions
            }
        val effectiveDecisions =
            if (syncEnabled && allowTriage && effectiveMode == CanonicalAccessMode.FULL) {
                baseDecisions
            } else {
                emptySet()
            }
        return effectiveMode to effectiveDecisions
    }

    private fun buildMirroredSourceInfos(
        entry: DeduplicatedMediaRequest,
        providerByKey: Map<Pair<String, String>, CanonicalRequestProvider>,
    ): List<MediaRequestMirroredSourceInfo> =
        entry.mirroredPartners.map { partner ->
            val partnerKey = partner.sourceType.lowercase(Locale.ROOT) to partner.sourceInstanceId
            val partnerProvider = providerByKey[partnerKey]
            MediaRequestMirroredSourceInfo(
                sourceType = partner.sourceType,
                sourceInstanceId = partner.sourceInstanceId,
                displayName =
                    partnerProvider?.source?.displayName
                        ?: partner.sourceType.replaceFirstChar { it.titlecase(Locale.ROOT) },
                externalRequestId = partner.externalRequestId,
                externalUrl =
                    partnerProvider?.buildDeepLinkUrl(
                        externalRequestId = partner.externalRequestId,
                        mediaType = partner.mediaType,
                        tmdbId = partner.tmdbId ?: entry.merged.tmdbId,
                    ),
            )
        }

    private fun buildSourceInfos(
        providers: List<CanonicalRequestProvider>,
        statusByKey: Map<Pair<String, String>, MediaRequestSourceStatusRecord>,
        settingsByKey: Map<Pair<String, String>, MediaRequestSourceSettingsRecord>,
    ): List<MediaRequestSourceInfo> =
        providers.map { provider ->
            val src = provider.source
            val key = src.providerType.lowercase(Locale.ROOT) to src.instanceId
            val status = statusByKey[key]
            val sourceSettings = settingsByKey[key]
            val syncEnabled =
                if (src.serverId != null) {
                    (sourceSettings?.syncEnabled ?: true) && provider.isEnabled
                } else {
                    provider.isEnabled
                }
            val allowTriage = allowTriageByConfig && provider.isTriageAllowed
            val baseAccessMode =
                status?.accessMode ?: if (provider.capabilities.supportedDecisions.isEmpty()) {
                    CanonicalAccessMode.READ_ONLY
                } else {
                    CanonicalAccessMode.FULL
                }
            val effectiveAccessMode =
                when {
                    !syncEnabled -> CanonicalAccessMode.DISABLED
                    !allowTriage && baseAccessMode == CanonicalAccessMode.FULL -> CanonicalAccessMode.READ_ONLY
                    else -> baseAccessMode
                }
            val baseDecisions = status?.effectiveDecisions ?: provider.capabilities.supportedDecisions
            val effectiveDecisions =
                if (syncEnabled && allowTriage && effectiveAccessMode == CanonicalAccessMode.FULL) {
                    baseDecisions
                } else {
                    emptySet()
                }
            MediaRequestSourceInfo(
                sourceType = src.providerType.lowercase(Locale.ROOT),
                sourceInstanceId = src.instanceId,
                displayName = src.displayName,
                serverId = src.serverId,
                requestsEnabled = syncEnabled && (status?.requestsEnabled ?: true),
                accessMode = effectiveAccessMode,
                effectiveDecisions = effectiveDecisions,
                supportedDecisions = provider.capabilities.supportedDecisions,
                supportsDeclineReason = provider.capabilities.supportsDeclineReason,
                supportsCancelReason = provider.capabilities.supportsCancelReason,
                supportsEvents = provider.capabilities.supportsEvents,
                externalUrl = provider.buildDeepLinkUrl(),
                lastSyncedAtMs = status?.lastSyncedAtMs,
                lastError = status?.lastError,
                triageDisabledByAdmin = !allowTriage,
            )
        }

    private suspend fun loadRequesterIdentities(
        records: List<MediaRequestCacheRecord>,
    ): Either<MiruError, RequestIdentityBundle> =
        either {
            val mediaUserIds = records.mapNotNullTo(LinkedHashSet()) { it.miruUserId }
            val accountIds = records.mapNotNullTo(LinkedHashSet()) { it.miruAccountId }
            val mediaIdentities =
                if (mediaUserIds.isEmpty()) {
                    emptyMap()
                } else {
                    ViewerIdentityResolver
                        .resolveMediaUserIdentities(
                            userRepository = userRepository,
                            authAccountRepository = authAccountRepository,
                            mediaUserIds = mediaUserIds,
                        ).bind()
                }
            val accountProfiles =
                if (accountIds.isEmpty()) {
                    emptyMap()
                } else {
                    authAccountRepository.findProfilesByIds(accountIds).bind()
                }
            RequestIdentityBundle(mediaIdentities = mediaIdentities, accountProfiles = accountProfiles)
        }

    private fun resolveRequesterName(
        record: MediaRequestCacheRecord,
        identities: RequestIdentityBundle,
    ): String {
        val accountProfile = record.miruAccountId?.let { identities.accountProfiles[it] }
        val mediaIdentity = record.miruUserId?.let { identities.mediaIdentities[it] }
        return accountProfile?.displayName.normalizedDisplayName()
            ?: mediaIdentity?.displayName.normalizedDisplayName()
            ?: accountProfile?.username.normalizedDisplayName()
            ?: mediaIdentity?.user?.username.normalizedDisplayName()
            ?: record.requesterDisplayName.normalizedDisplayName()
            ?: UNKNOWN_REQUESTER_DISPLAY
    }

    private fun validateListParams(
        viewRaw: String?,
        mediaTypeRaw: String?,
        sortRaw: String?,
        page: Int,
        pageSize: Int,
    ): Either<MiruError.ValidationError, ValidatedListParams> =
        either {
            val view =
                if (viewRaw.isNullOrBlank()) {
                    MediaRequestQueueViewFilter.NEEDS_APPROVAL
                } else {
                    MediaRequestQueueViewFilter.parse(viewRaw)
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Invalid view parameter",
                                fieldErrors = mapOf("view" to "must be one of needs_approval, in_progress, failed, done, all"),
                            ),
                        )
                }
            val mediaType =
                if (mediaTypeRaw.isNullOrBlank()) {
                    null
                } else {
                    CanonicalRequestMediaType.parse(mediaTypeRaw)
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Invalid mediaType parameter",
                                fieldErrors = mapOf("mediaType" to "must be 'movie' or 'tv'"),
                            ),
                        )
                }
            val sort =
                if (sortRaw.isNullOrBlank()) {
                    MediaRequestQueueSort.REQUESTED_DESC
                } else {
                    MediaRequestQueueSort.parse(sortRaw)
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Invalid sort parameter",
                                fieldErrors = mapOf("sort" to "must be 'requested_desc' or 'updated_desc'"),
                            ),
                        )
                }
            ensure(page >= 1) {
                MiruError.ValidationError(
                    message = "Invalid page parameter",
                    fieldErrors = mapOf("page" to "must be 1 or greater"),
                )
            }
            ensure(pageSize in 1..MAX_REQUESTS_PAGE_SIZE) {
                MiruError.ValidationError(
                    message = "Invalid pageSize parameter",
                    fieldErrors = mapOf("pageSize" to "must be between 1 and $MAX_REQUESTS_PAGE_SIZE"),
                )
            }
            ValidatedListParams(
                view = view,
                mediaType = mediaType,
                sort = sort,
                page = page,
                pageSize = pageSize,
            )
        }

    private data class ValidatedListParams(
        val view: MediaRequestQueueViewFilter,
        val mediaType: CanonicalRequestMediaType?,
        val sort: MediaRequestQueueSort,
        val page: Int,
        val pageSize: Int,
    )

    private data class RequestIdentityBundle(
        val mediaIdentities: Map<String, ResolvedMediaUserIdentity>,
        val accountProfiles: Map<String, AuthAccountProfileRecord>,
    )

    companion object {
        const val DEFAULT_PAGE_SIZE = DEFAULT_REQUESTS_PAGE_SIZE
        const val MAX_PAGE_SIZE = MAX_REQUESTS_PAGE_SIZE
    }
}

private fun effectiveQueueView(record: MediaRequestCacheRecord): CanonicalRequestQueueView =
    if (
        record.requestStatus == CanonicalRequestStatus.APPROVED &&
        record.mediaStatus == CanonicalMediaAvailabilityStatus.AVAILABLE
    ) {
        CanonicalRequestQueueView.DONE
    } else {
        record.requestStatus.toQueueView()
    }

private fun computeQueueCounts(entries: List<DeduplicatedMediaRequest>): MediaRequestQueueCounts {
    var needsApproval = 0
    var inProgress = 0
    var failed = 0
    var done = 0
    for (entry in entries) {
        when (effectiveQueueView(entry.merged)) {
            CanonicalRequestQueueView.NEEDS_APPROVAL -> needsApproval += 1
            CanonicalRequestQueueView.IN_PROGRESS -> inProgress += 1
            CanonicalRequestQueueView.FAILED -> failed += 1
            CanonicalRequestQueueView.DONE -> done += 1
        }
    }
    return MediaRequestQueueCounts(
        needsApproval = needsApproval,
        inProgress = inProgress,
        failed = failed,
        done = done,
        total = entries.size,
    )
}

private val NON_ACTIVE_TARGET_STATUSES =
    setOf("failed", "error", "pending", "cancelled", "canceled", "declined")

internal fun computeAllowedDecisionsForRequest(
    record: MediaRequestCacheRecord,
    effectiveDecisions: Set<CanonicalRequestDecisionKind>,
): Set<CanonicalRequestDecisionKind> {
    if (effectiveDecisions.isEmpty()) return emptySet()
    val hasActiveTarget =
        record.detail.targets.any { target ->
            val st = target.status.trim().lowercase(Locale.ROOT)
            st.isNotEmpty() && st !in NON_ACTIVE_TARGET_STATUSES
        }
    val stateApplicable =
        when (record.requestStatus) {
            CanonicalRequestStatus.PENDING ->
                setOf(
                    CanonicalRequestDecisionKind.APPROVE,
                    CanonicalRequestDecisionKind.DECLINE,
                    CanonicalRequestDecisionKind.CANCEL,
                )
            CanonicalRequestStatus.APPROVED ->
                if (hasActiveTarget || record.mediaStatus == CanonicalMediaAvailabilityStatus.AVAILABLE) {
                    emptySet()
                } else {
                    setOf(CanonicalRequestDecisionKind.CANCEL)
                }
            CanonicalRequestStatus.QUEUED,
            CanonicalRequestStatus.DOWNLOADING,
            -> emptySet()
            CanonicalRequestStatus.FAILED ->
                setOf(
                    CanonicalRequestDecisionKind.RETRY,
                    CanonicalRequestDecisionKind.CANCEL,
                )
            CanonicalRequestStatus.COMPLETED,
            CanonicalRequestStatus.DECLINED,
            CanonicalRequestStatus.CANCELLED,
            CanonicalRequestStatus.UNKNOWN,
            -> emptySet()
        }
    return effectiveDecisions.intersect(stateApplicable)
}

private fun matchesSearchQuery(
    record: MediaRequestCacheRecord,
    resolvedTitle: String?,
    resolvedRequester: String,
    normalizedQuery: String,
): Boolean {
    if (resolvedTitle?.lowercase(Locale.ROOT)?.contains(normalizedQuery) == true) return true
    if (record.title?.lowercase(Locale.ROOT)?.contains(normalizedQuery) == true) return true
    if (resolvedRequester.lowercase(Locale.ROOT).contains(normalizedQuery)) return true
    if (record.requesterDisplayName?.lowercase(Locale.ROOT)?.contains(normalizedQuery) == true) return true
    if (record.externalRequestId.lowercase(Locale.ROOT).contains(normalizedQuery)) return true
    if (record.tmdbId?.toString()?.contains(normalizedQuery) == true) return true
    return false
}

private fun buildRequesterEquivalenceSet(
    requesterId: String,
    mediaUserToAccount: Map<String, String>,
): Set<String> {
    val ids = linkedSetOf(requesterId)
    val matchedAccountIds = linkedSetOf(requesterId)
    mediaUserToAccount[requesterId]?.let { linkedAccountId ->
        matchedAccountIds += linkedAccountId
        ids += linkedAccountId
    }
    for ((mediaUserId, accountId) in mediaUserToAccount) {
        if (accountId in matchedAccountIds) {
            ids += mediaUserId
        }
    }
    return ids
}

private fun matchesRequesterIdentity(
    record: MediaRequestCacheRecord,
    equivalenceIds: Set<String>,
): Boolean =
    record.miruAccountId in equivalenceIds ||
        record.miruUserId in equivalenceIds ||
        record.externalRequesterId in equivalenceIds

private fun sortEntries(
    entries: List<DeduplicatedMediaRequest>,
    sort: MediaRequestQueueSort,
): List<DeduplicatedMediaRequest> =
    when (sort) {
        MediaRequestQueueSort.REQUESTED_DESC ->
            entries.sortedWith(
                compareByDescending<DeduplicatedMediaRequest> { it.merged.requestedAtMs }
                    .thenByDescending { it.primary.id },
            )
        MediaRequestQueueSort.UPDATED_DESC ->
            entries.sortedWith(
                compareByDescending<DeduplicatedMediaRequest> { it.merged.updatedAtMs ?: it.merged.requestedAtMs }
                    .thenByDescending { it.primary.id },
            )
    }

internal fun fallbackTitle(record: MediaRequestCacheRecord): String {
    val typeLabel = if (record.mediaType == CanonicalRequestMediaType.TV) "TV Show" else "Movie"
    return when {
        record.tmdbId != null -> "$typeLabel #${record.tmdbId}"
        record.tvdbId != null -> "$typeLabel #${record.tvdbId}"
        else -> "$typeLabel Request #${record.externalRequestId}"
    }
}
