package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.canonical.CanonicalUnconfiguredSource
import app.hononeko.miru.domain.buildDirectMediaArtworkUrl
import app.hononeko.miru.domain.buildThumbUrl
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.normalizedDisplayName
import app.hononeko.miru.identity.ResolvedMediaUserIdentity
import app.hononeko.miru.identity.ViewerIdentityResolver
import app.hononeko.miru.issues.CanonicalIssueActivity
import app.hononeko.miru.issues.CanonicalIssueCategory
import app.hononeko.miru.issues.CanonicalIssueDecisionKind
import app.hononeko.miru.issues.CanonicalIssueFile
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueReport
import app.hononeko.miru.issues.CanonicalIssueSourceRegistry
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.issues.CanonicalIssueVersion
import app.hononeko.miru.persistence.model.AuthAccountProfileRecord
import app.hononeko.miru.persistence.model.DeduplicatedReportedIssue
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.ReportedIssueCacheRecord
import app.hononeko.miru.persistence.model.ReportedIssueCorrelatedPlayRecord
import app.hononeko.miru.persistence.model.ReportedIssueDeduplicator
import app.hononeko.miru.persistence.model.ReportedIssueMediaLookupInput
import app.hononeko.miru.persistence.model.ReportedIssueSourceSettingsRecord
import app.hononeko.miru.persistence.model.ReportedIssueSourceStatusRecord
import app.hononeko.miru.persistence.model.activeIssueSourceKeys
import app.hononeko.miru.persistence.model.locallyEnabledIssueSourceKeys
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.ReportedIssueRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.repository.resolveOptionalServerId
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.util.Locale

private const val DEFAULT_ISSUES_PAGE_SIZE = 50
private const val MAX_ISSUES_PAGE_SIZE = 200
private const val MAX_MEDIA_DETAILS_ISSUES = 5
private const val UNKNOWN_REPORTER_DISPLAY = "Unknown reporter"

enum class ReportedIssueStatusFilter(
    val wireValue: String,
    val canonicalStatus: CanonicalIssueStatus?,
) {
    OPEN("open", CanonicalIssueStatus.OPEN),
    RESOLVED("resolved", CanonicalIssueStatus.RESOLVED),
    DISMISSED("dismissed", CanonicalIssueStatus.DISMISSED),
    ALL("all", null),
    ;

    companion object {
        fun parse(raw: String?): ReportedIssueStatusFilter? =
            when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "open" -> OPEN
                "resolved" -> RESOLVED
                "dismissed" -> DISMISSED
                "all" -> ALL
                else -> null
            }
    }
}

enum class ReportedIssueSort(
    val wireValue: String,
) {
    REPORTED_DESC("reported_desc"),
    UPDATED_DESC("updated_desc"),
    ;

    companion object {
        fun parse(raw: String?): ReportedIssueSort? =
            when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "reported_desc" -> REPORTED_DESC
                "updated_desc" -> UPDATED_DESC
                else -> null
            }
    }
}

data class ReportedIssueCounts(
    val openCount: Int = 0,
    val resolvedCount: Int = 0,
    val dismissedCount: Int = 0,
) {
    val totalCount: Int
        get() = openCount + resolvedCount + dismissedCount
}

data class ReportedIssueSummaryResult(
    val hasSources: Boolean,
    val configuredSourceCount: Int,
    val enabledSourceCount: Int,
    val counts: ReportedIssueCounts,
)

data class ReportedIssueSourceInfo(
    val sourceType: String,
    val sourceInstanceId: String,
    val displayName: String,
    val serverId: String? = null,
    val reportingEnabled: Boolean,
    val accessMode: CanonicalAccessMode,
    val effectiveDecisions: Set<CanonicalIssueDecisionKind> = emptySet(),
    val openCount: Int? = null,
    val resolvedCount: Int? = null,
    val dismissedCount: Int? = null,
    val externalUrl: String? = null,
    val lastSyncedAtMs: Long? = null,
    val lastError: String? = null,
)

data class ReportedIssueExternalLink(
    val sourceType: String,
    val sourceInstanceId: String,
    val displayName: String,
    val externalIssueId: String,
    val externalUrl: String,
)

data class ReportedIssueItem(
    val id: String,
    val sourceType: String,
    val sourceInstanceId: String,
    val sourceDisplayName: String,
    val serverId: String? = null,
    val externalIssueId: String,
    val revision: String? = null,
    val status: CanonicalIssueStatus,
    val category: CanonicalIssueCategory,
    val mediaType: CanonicalMediaType,
    val title: String,
    val episodeTitle: String? = null,
    val year: Int? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val tmdbId: Long? = null,
    val tvdbId: Long? = null,
    val imdbId: String? = null,
    val mediaEntityId: Long? = null,
    val liveServerId: String? = null,
    val liveRatingKey: String? = null,
    val thumbUrl: String? = null,
    val mediaAvailable: Boolean = false,
    val reporterDisplayName: String,
    val miruUserId: String? = null,
    val miruAccountId: String? = null,
    val reporterMatched: Boolean = false,
    val reportCount: Int = 1,
    val summaryText: String? = null,
    val resolutionNote: String? = null,
    val externalUrl: String? = null,
    val mirroredSources: List<ReportedIssueExternalLink> = emptyList(),
    val sourceAccessMode: CanonicalAccessMode = CanonicalAccessMode.FULL,
    val allowedDecisions: Set<CanonicalIssueDecisionKind> = emptySet(),
    val trackerManaged: Boolean = false,
    val supportsInternalNotes: Boolean = false,
    val reportedAtMs: Long,
    val updatedAtMs: Long,
    val resolvedAtMs: Long? = null,
    val syncedAtMs: Long,
)

data class ReportedIssueListResult(
    val items: List<ReportedIssueItem>,
    val totalCount: Int,
    val page: Int,
    val pageSize: Int,
    val counts: ReportedIssueCounts,
    val sources: List<ReportedIssueSourceInfo>,
    val unconfiguredSources: List<CanonicalUnconfiguredSource>,
)

data class ReportedIssueDetailResult(
    val item: ReportedIssueItem,
    val version: CanonicalIssueVersion? = null,
    val reports: List<CanonicalIssueReport> = emptyList(),
    val activity: List<CanonicalIssueActivity> = emptyList(),
    val files: List<CanonicalIssueFile> = emptyList(),
    val folderPaths: List<String> = emptyList(),
    val externalLinks: List<ReportedIssueExternalLink> = emptyList(),
    val recentPlays: List<ReportedIssueCorrelatedPlayRecord> = emptyList(),
)

data class MediaReportedIssueSummary(
    val id: String,
    val category: CanonicalIssueCategory,
    val sourceType: String,
    val sourceDisplayName: String,
    val reporterDisplayName: String,
    val reportedAtMs: Long,
    val summaryText: String? = null,
)

data class MediaReportedIssuesContext(
    val openCount: Int,
    val items: List<MediaReportedIssueSummary> = emptyList(),
)

/**
 * Provider-agnostic admin query service for Miru's unified `/issues` queue, summary badge,
 * detail sheet (with correlated `playback_history` plays), and admin-only media-details context.
 */
class ReportedIssueQueryService(
    private val sourceRegistry: CanonicalIssueSourceRegistry,
    private val reportedIssueRepository: ReportedIssueRepository,
    private val mediaServerRepository: MediaServerRepository,
    private val userRepository: UserRepository,
    private val authAccountRepository: AuthAccountRepository,
) {
    suspend fun getSummary(principal: MiruPrincipal): Either<MiruError, ReportedIssueSummaryResult> =
        either {
            principal.requireAdmin().bind()
            val availability = sourceRegistry.availability().bind()
            if (availability.configuredSourceCount == 0) {
                return@either ReportedIssueSummaryResult(
                    hasSources = false,
                    configuredSourceCount = 0,
                    enabledSourceCount = 0,
                    counts = ReportedIssueCounts(),
                )
            }
            val providers = sourceRegistry.listSources().bind()
            val statuses = reportedIssueRepository.findAllSourceStatuses().bind()
            val sourceSettings = reportedIssueRepository.findAllSourceSettings().bind()
            val activeKeys = activeIssueSourceKeys(providers, sourceSettings, statuses)
            val countsOnlyKeys =
                statuses
                    .filter { it.accessMode == CanonicalAccessMode.COUNTS_ONLY }
                    .mapTo(HashSet()) { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
            val records =
                if (activeKeys.isEmpty()) {
                    emptyList()
                } else {
                    reportedIssueRepository.findAll().bind().filter { rec ->
                        val key = rec.sourceType.lowercase(Locale.ROOT) to rec.sourceInstanceId
                        key in activeKeys && (rec.trackerManaged || key !in countsOnlyKeys)
                    }
                }
            val activeStatuses =
                statuses.filter { (it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId) in activeKeys }
            val baseUrls = buildSourceExternalBaseUrls(providers)
            val deduplicated = ReportedIssueDeduplicator.deduplicate(records, baseUrls)
            val counts = computeAggregateCounts(deduplicated, activeStatuses, records)

            ReportedIssueSummaryResult(
                hasSources = activeKeys.isNotEmpty(),
                configuredSourceCount = availability.configuredSourceCount,
                enabledSourceCount = activeKeys.size,
                counts = counts,
            )
        }

    @Suppress("LongParameterList")
    suspend fun listIssues(
        principal: MiruPrincipal,
        statusRaw: String? = null,
        sourceRaw: String? = null,
        serverId: String? = null,
        categoryRaw: String? = null,
        q: String? = null,
        sortRaw: String? = null,
        page: Int = 1,
        pageSize: Int = DEFAULT_ISSUES_PAGE_SIZE,
    ): Either<MiruError, ReportedIssueListResult> =
        either {
            principal.requireAdmin().bind()
            val params = validateListParams(statusRaw, categoryRaw, sortRaw, page, pageSize).bind()
            val normalizedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            val normalizedSource = sourceRaw?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
            val normalizedQuery = q?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)

            val providers = sourceRegistry.listSources().bind()
            val availability = sourceRegistry.availability().bind()
            val statuses = reportedIssueRepository.findAllSourceStatuses().bind()
            val sourceSettings = reportedIssueRepository.findAllSourceSettings().bind()
            val locallyEnabledKeys = locallyEnabledIssueSourceKeys(providers, sourceSettings)
            val activeKeys = activeIssueSourceKeys(providers, sourceSettings, statuses)
            val countsOnlyKeys =
                statuses
                    .filter { it.accessMode == CanonicalAccessMode.COUNTS_ONLY }
                    .mapTo(HashSet()) { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
            val allRecords =
                if (activeKeys.isEmpty()) {
                    emptyList()
                } else {
                    reportedIssueRepository.findAll().bind().filter { rec ->
                        val key = rec.sourceType.lowercase(Locale.ROOT) to rec.sourceInstanceId
                        key in activeKeys && (rec.trackerManaged || key !in countsOnlyKeys)
                    }
                }

            val providerByKey =
                providers.associateBy { it.source.providerType.lowercase(Locale.ROOT) to it.source.instanceId }
            val statusByKey =
                statuses.associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
            val settingsByKey =
                sourceSettings.associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
            val baseUrls = buildSourceExternalBaseUrls(providers)
            val visibleProviders =
                providers.filter { provider ->
                    (provider.source.providerType.lowercase(Locale.ROOT) to provider.source.instanceId) in locallyEnabledKeys
                }
            val sourceInfos = buildSourceInfos(visibleProviders, statusByKey, settingsByKey)

            val deduplicated = ReportedIssueDeduplicator.deduplicate(allRecords, baseUrls)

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
                    val matchesCategory = params.category == null || merged.category == params.category
                    matchesSource && matchesServer && matchesCategory
                }

            val queryFiltered =
                if (normalizedQuery == null) {
                    preFiltered
                } else {
                    val allIdentities = loadReporterIdentities(preFiltered.map { it.merged }).bind()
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
                            reportedIssueRepository.resolveMediaMetadataForEntities(missingTitleEntityIds).bind()
                        }
                    preFiltered.filter { entry ->
                        val merged = entry.merged
                        val resolvedReporter = resolveReporterName(merged, allIdentities)
                        val resolvedTitle =
                            merged.title?.trim()?.takeIf(String::isNotEmpty)
                                ?: merged.mediaEntityId?.let { fallbackEntityMeta[it]?.title }
                        matchesSearchQuery(merged, resolvedTitle, resolvedReporter, normalizedQuery)
                    }
                }

            val includeCountsOnlyStatuses =
                if (params.category == null && normalizedQuery == null) {
                    statuses.filter { status ->
                        (status.sourceType.lowercase(Locale.ROOT) to status.sourceInstanceId) in activeKeys &&
                            (normalizedSource == null || status.sourceType.equals(normalizedSource, ignoreCase = true)) &&
                            (normalizedServerId == null || status.serverId == normalizedServerId)
                    }
                } else {
                    emptyList()
                }
            val counts = computeAggregateCounts(queryFiltered, includeCountsOnlyStatuses, allRecords)

            val statusFiltered =
                params.status.canonicalStatus?.let { targetStatus ->
                    queryFiltered.filter { it.primary.status == targetStatus }
                } ?: queryFiltered

            val sorted = sortEntries(statusFiltered, params.sort)
            val offset = (params.page - 1) * params.pageSize
            val pagedEntries = sorted.drop(offset).take(params.pageSize)
            val items = hydrateItems(pagedEntries, providerByKey, statusByKey).bind()

            ReportedIssueListResult(
                items = items,
                totalCount = sorted.size,
                page = params.page,
                pageSize = params.pageSize,
                counts = counts,
                sources = sourceInfos,
                unconfiguredSources = availability.unconfiguredEnabledIntegrations,
            )
        }

    suspend fun getIssueDetail(
        principal: MiruPrincipal,
        issueId: String,
    ): Either<MiruError, ReportedIssueDetailResult> =
        either {
            principal.requireAdmin().bind()
            val normalizedId = issueId.trim()
            ensure(normalizedId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid issue id",
                    fieldErrors = mapOf("id" to "must not be blank"),
                )
            }
            val target =
                reportedIssueRepository.findById(normalizedId).bind()
                    ?: raise(MiruError.NotFound("Reported issue", normalizedId))
            val providers = sourceRegistry.listSources().bind()
            val statuses = reportedIssueRepository.findAllSourceStatuses().bind()
            val sourceSettings = reportedIssueRepository.findAllSourceSettings().bind()
            val activeKeys = activeIssueSourceKeys(providers, sourceSettings, statuses)
            val targetKey = target.sourceType.lowercase(Locale.ROOT) to target.sourceInstanceId
            if (targetKey !in activeKeys) {
                raise(MiruError.NotFound("Reported issue", normalizedId))
            }
            val providerByKey =
                providers.associateBy { it.source.providerType.lowercase(Locale.ROOT) to it.source.instanceId }
            val statusByKey =
                statuses.associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
            val baseUrls = buildSourceExternalBaseUrls(providers)
            val countsOnlyKeys =
                statuses
                    .filter { it.accessMode == CanonicalAccessMode.COUNTS_ONLY }
                    .mapTo(HashSet()) { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
            if (targetKey in countsOnlyKeys && !target.trackerManaged) {
                raise(MiruError.NotFound("Reported issue", normalizedId))
            }
            val allRecords =
                reportedIssueRepository.findAll().bind().filter { rec ->
                    val key = rec.sourceType.lowercase(Locale.ROOT) to rec.sourceInstanceId
                    key in activeKeys && (rec.trackerManaged || key !in countsOnlyKeys)
                }
            val entry =
                ReportedIssueDeduplicator
                    .deduplicate(allRecords, baseUrls)
                    .firstOrNull { dedup ->
                        dedup.primary.id == target.id || dedup.mirroredPartners.any { it.id == target.id }
                    } ?: DeduplicatedReportedIssue(primary = target)

            val item = hydrateItems(listOf(entry), providerByKey, statusByKey).bind().single()
            val merged = entry.merged
            val trackerMessages = reportedIssueRepository.findTrackerMessagesForIssue(entry.primary.id).bind()
            val mergedActivity = mergeTrackerMessagesIntoActivity(merged.detail.activity, trackerMessages)
            val linkedMediaUserIds =
                merged.miruAccountId?.trim()?.takeIf(String::isNotEmpty)?.let { accountId ->
                    authAccountRepository.findLinkedMediaUserIds(accountId).bind()
                }.orEmpty()
            val sessionOwner = entry.playbackSessionOwner
            val correlationIssue =
                if (sessionOwner != null) {
                    merged.copy(
                        sourceType = sessionOwner.sourceType,
                        serverId = sessionOwner.serverId ?: merged.serverId,
                        playbackSessionId = sessionOwner.playbackSessionId,
                    )
                } else {
                    merged
                }
            val recentPlays =
                reportedIssueRepository
                    .findCorrelatedPlays(
                        issue = correlationIssue,
                        linkedMediaUserIds = linkedMediaUserIds,
                        limit = ReportedIssueRepository.DEFAULT_CORRELATED_PLAYS_LIMIT,
                    ).bind()
            val externalLinks = buildValidatedExternalLinks(entry, providerByKey)

            ReportedIssueDetailResult(
                item = item,
                version = merged.detail.version,
                reports = merged.detail.reports,
                activity = mergedActivity,
                files = merged.detail.files,
                folderPaths = merged.detail.folderPaths,
                externalLinks = externalLinks,
                recentPlays = recentPlays,
            )
        }

    /**
     * Strictly admin-only fail-closed lookup for `MediaDetailsQueryService`. Returns `null` with
     * zero database queries for non-admin callers or when no issue sources are configured.
     */
    suspend fun findOpenIssuesForLiveMedia(
        principal: MiruPrincipal,
        serverId: String?,
        details: MediaItemDetails,
        fallbackRatingKey: String,
    ): MediaReportedIssuesContext? {
        if (!principal.isAdmin()) return null
        val itemKey = details.ratingKey.ifBlank { fallbackRatingKey }
        val input =
            when (details.mediaType) {
                MediaType.MOVIE ->
                    ReportedIssueMediaLookupInput(
                        mediaType = CanonicalMediaType.MOVIE,
                        serverId = serverId,
                        rootRatingKey = itemKey,
                        itemRatingKey = itemKey,
                        liveTmdbId = extractNumericGuid(details.externalGuids, "tmdb"),
                        liveTvdbId = extractNumericGuid(details.externalGuids, "tvdb"),
                        liveImdbId = extractTextGuid(details.externalGuids, "imdb"),
                    )
                MediaType.SHOW ->
                    ReportedIssueMediaLookupInput(
                        mediaType = CanonicalMediaType.SHOW,
                        serverId = serverId,
                        rootRatingKey = itemKey,
                        itemRatingKey = itemKey,
                        liveTmdbId =
                            extractNumericGuid(details.externalGuids, "tmdb")
                                ?: extractNumericGuid(details.series?.externalGuids.orEmpty(), "tmdb"),
                        liveTvdbId =
                            extractNumericGuid(details.externalGuids, "tvdb")
                                ?: extractNumericGuid(details.series?.externalGuids.orEmpty(), "tvdb"),
                        liveImdbId =
                            extractTextGuid(details.externalGuids, "imdb")
                                ?: extractTextGuid(details.series?.externalGuids.orEmpty(), "imdb"),
                        showTitleFallback = details.series?.title?.takeIf(String::isNotBlank) ?: details.title,
                    )
                MediaType.SEASON ->
                    ReportedIssueMediaLookupInput(
                        mediaType = CanonicalMediaType.SEASON,
                        serverId = serverId,
                        rootRatingKey =
                            details.series?.ratingKey?.takeIf(String::isNotBlank)
                                ?: details.parentRatingKey?.takeIf(String::isNotBlank),
                        itemRatingKey = itemKey,
                        liveTmdbId = extractNumericGuid(details.series?.externalGuids.orEmpty(), "tmdb"),
                        liveTvdbId = extractNumericGuid(details.series?.externalGuids.orEmpty(), "tvdb"),
                        liveImdbId = extractTextGuid(details.series?.externalGuids.orEmpty(), "imdb"),
                        showTitleFallback = details.series?.title?.takeIf(String::isNotBlank) ?: details.parentTitle,
                    )
                MediaType.EPISODE ->
                    ReportedIssueMediaLookupInput(
                        mediaType = CanonicalMediaType.EPISODE,
                        serverId = serverId,
                        rootRatingKey =
                            details.series?.ratingKey?.takeIf(String::isNotBlank)
                                ?: details.grandparentRatingKey?.takeIf(String::isNotBlank),
                        itemRatingKey = itemKey,
                        liveTmdbId = extractNumericGuid(details.series?.externalGuids.orEmpty(), "tmdb"),
                        liveTvdbId = extractNumericGuid(details.series?.externalGuids.orEmpty(), "tvdb"),
                        liveImdbId = extractTextGuid(details.series?.externalGuids.orEmpty(), "imdb"),
                        showTitleFallback = details.series?.title?.takeIf(String::isNotBlank) ?: details.grandparentTitle,
                    )
                else -> return null
            }
        return findOpenIssuesForMedia(principal, input)
    }

    suspend fun findOpenIssuesForArchivedMedia(
        principal: MiruPrincipal,
        latest: PlaybackHistoryRecord,
        fallbackRatingKey: String,
    ): MediaReportedIssuesContext? {
        if (!principal.isAdmin()) return null
        val itemKey = latest.media.ratingKey.ifBlank { fallbackRatingKey }
        val input =
            when (latest.media.mediaType.trim().lowercase(Locale.ROOT)) {
                "movie" ->
                    ReportedIssueMediaLookupInput(
                        mediaType = CanonicalMediaType.MOVIE,
                        serverId = latest.serverId,
                        rootRatingKey = itemKey,
                        itemRatingKey = itemKey,
                    )
                "show" ->
                    ReportedIssueMediaLookupInput(
                        mediaType = CanonicalMediaType.SHOW,
                        serverId = latest.serverId,
                        rootRatingKey = itemKey,
                        itemRatingKey = itemKey,
                        showTitleFallback = latest.media.title,
                    )
                "season" ->
                    ReportedIssueMediaLookupInput(
                        mediaType = CanonicalMediaType.SEASON,
                        serverId = latest.serverId,
                        rootRatingKey = null,
                        itemRatingKey = itemKey,
                        showTitleFallback = latest.media.grandparentTitle ?: latest.media.parentTitle,
                    )
                "episode" ->
                    ReportedIssueMediaLookupInput(
                        mediaType = CanonicalMediaType.EPISODE,
                        serverId = latest.serverId,
                        rootRatingKey = null,
                        itemRatingKey = itemKey,
                        showTitleFallback = latest.media.grandparentTitle,
                    )
                else -> return null
            }
        return findOpenIssuesForMedia(principal, input)
    }

    suspend fun findOpenIssuesForMedia(
        principal: MiruPrincipal,
        input: ReportedIssueMediaLookupInput,
    ): MediaReportedIssuesContext? {
        if (!principal.isAdmin()) return null
        val availability = sourceRegistry.availability().getOrNull() ?: return null
        if (availability.configuredSourceCount == 0) return null

        val providers = sourceRegistry.listSources().getOrNull().orEmpty()
        val statuses = reportedIssueRepository.findAllSourceStatuses().getOrNull().orEmpty()
        val sourceSettings = reportedIssueRepository.findAllSourceSettings().getOrNull().orEmpty()
        val activeKeys = activeIssueSourceKeys(providers, sourceSettings, statuses)
        if (activeKeys.isEmpty()) return null

        val countsOnlyKeys =
            statuses
                .filter { it.accessMode == CanonicalAccessMode.COUNTS_ONLY }
                .mapTo(HashSet()) { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
        val fullActiveKeys = activeKeys - countsOnlyKeys
        val trackerOnlyKeys = activeKeys.intersect(countsOnlyKeys)
        if (fullActiveKeys.isEmpty() && trackerOnlyKeys.isEmpty()) return null

        val rawIssues =
            reportedIssueRepository
                .findOpenIssuesForMedia(
                    input.copy(
                        activeSources = fullActiveKeys,
                        trackerOnlySources = trackerOnlyKeys,
                        includeNonOpen = true,
                    ),
                ).getOrNull()
                .orEmpty()
        if (rawIssues.isEmpty()) return null

        val providerByKey =
            providers.associateBy { it.source.providerType.lowercase(Locale.ROOT) to it.source.instanceId }
        val baseUrls = buildSourceExternalBaseUrls(providers)
        val deduplicated =
            ReportedIssueDeduplicator
                .deduplicate(rawIssues, baseUrls)
                .filter { it.primary.status == CanonicalIssueStatus.OPEN }
        if (deduplicated.isEmpty()) return null
        val identities = loadReporterIdentities(deduplicated.map { it.merged }).getOrNull() ?: ReporterIdentityBundle()

        val summaries =
            deduplicated
                .sortedWith(
                    compareByDescending<DeduplicatedReportedIssue> { it.merged.reportedAtMs }
                        .thenByDescending { it.primary.id },
                ).take(MAX_MEDIA_DETAILS_ISSUES)
                .map { entry ->
                    val primary = entry.primary
                    val merged = entry.merged
                    val normSource = primary.sourceType.lowercase(Locale.ROOT)
                    val sourceDisplayName =
                        providerByKey[normSource to primary.sourceInstanceId]?.source?.displayName
                            ?: fallbackIssueSourceDisplayName(normSource)
                    MediaReportedIssueSummary(
                        id = primary.id,
                        category = merged.category,
                        sourceType = normSource,
                        sourceDisplayName = sourceDisplayName,
                        reporterDisplayName = resolveReporterName(merged, identities),
                        reportedAtMs = merged.reportedAtMs,
                        summaryText = merged.summaryText?.trim()?.takeIf(String::isNotEmpty),
                    )
                }

        return MediaReportedIssuesContext(
            openCount = deduplicated.size,
            items = summaries,
        )
    }

    private suspend fun hydrateItems(
        entries: List<DeduplicatedReportedIssue>,
        providerByKey: Map<Pair<String, String>, CanonicalIssueProvider>,
        statusByKey: Map<Pair<String, String>, ReportedIssueSourceStatusRecord> = emptyMap(),
    ): Either<MiruError, List<ReportedIssueItem>> =
        either {
            if (entries.isEmpty()) return@either emptyList()
            val mergedRecords = entries.map { it.merged }
            val entityIds = mergedRecords.mapNotNullTo(LinkedHashSet()) { it.mediaEntityId }
            val entityMeta = reportedIssueRepository.resolveMediaMetadataForEntities(entityIds).bind()
            val identities = loadReporterIdentities(mergedRecords).bind()

            entries.map { entry ->
                val primary = entry.primary
                val merged = entry.merged
                val normSource = primary.sourceType.lowercase(Locale.ROOT)
                val sourceKey = normSource to primary.sourceInstanceId
                val provider = providerByKey[sourceKey]
                val sourceStatus = statusByKey[sourceKey]
                val sourceAccessMode =
                    when {
                        primary.trackerManaged && sourceStatus?.accessMode == CanonicalAccessMode.COUNTS_ONLY ->
                            CanonicalAccessMode.FULL
                        sourceStatus != null -> sourceStatus.accessMode
                        else -> CanonicalAccessMode.FULL
                    }
                val baseDecisions =
                    when {
                        sourceStatus != null && sourceStatus.effectiveDecisions.isNotEmpty() -> sourceStatus.effectiveDecisions
                        sourceStatus == null && provider != null -> provider.capabilities.supportedDecisions
                        sourceStatus?.accessMode == CanonicalAccessMode.FULL && provider != null ->
                            provider.capabilities.supportedDecisions
                        else -> emptySet()
                    }
                val effectiveDecisions =
                    if (primary.trackerManaged) {
                        baseDecisions + TRACKER_MANAGED_ISSUE_DECISIONS
                    } else {
                        baseDecisions
                    }
                val allowedDecisions = computeAllowedDecisionsForIssue(primary.status, effectiveDecisions)
                val meta = merged.mediaEntityId?.let { entityMeta[it] }
                val liveServerId = meta?.liveServerId
                val liveRatingKey = meta?.liveRatingKey
                val thumbUrl =
                    when {
                        liveRatingKey != null && meta.thumbPath != null ->
                            buildThumbUrl(liveRatingKey, meta.thumbPath, liveServerId)
                        liveRatingKey != null && liveServerId != null ->
                            buildDirectMediaArtworkUrl(liveRatingKey, "thumb", liveServerId)
                        else -> null
                    }
                val resolvedTitle =
                    merged.title?.trim()?.takeIf(String::isNotEmpty)
                        ?: meta?.title?.trim()?.takeIf(String::isNotEmpty)
                        ?: fallbackIssueTitle(merged)
                val externalUrl = provider?.buildDeepLinkUrl(primary.externalIssueId)
                val mirroredLinks =
                    entry.mirroredPartners.mapNotNull { partner ->
                        val pType = partner.sourceType.lowercase(Locale.ROOT)
                        val pProvider = providerByKey[pType to partner.sourceInstanceId]
                        val pUrl = pProvider?.buildDeepLinkUrl(partner.externalIssueId) ?: return@mapNotNull null
                        ReportedIssueExternalLink(
                            sourceType = pType,
                            sourceInstanceId = partner.sourceInstanceId,
                            displayName = pProvider.source.displayName,
                            externalIssueId = partner.externalIssueId,
                            externalUrl = pUrl,
                        )
                    }

                ReportedIssueItem(
                    id = primary.id,
                    sourceType = normSource,
                    sourceInstanceId = primary.sourceInstanceId,
                    sourceDisplayName = provider?.source?.displayName ?: fallbackIssueSourceDisplayName(normSource),
                    serverId = primary.serverId,
                    externalIssueId = primary.externalIssueId,
                    revision = primary.revision,
                    status = primary.status,
                    category = merged.category,
                    mediaType = merged.mediaType,
                    title = resolvedTitle,
                    episodeTitle = merged.episodeTitle,
                    year = merged.year ?: meta?.year,
                    seasonNumber = merged.seasonNumber,
                    episodeNumber = merged.episodeNumber,
                    tmdbId = merged.tmdbId,
                    tvdbId = merged.tvdbId,
                    imdbId = merged.imdbId,
                    mediaEntityId = merged.mediaEntityId,
                    liveServerId = liveServerId,
                    liveRatingKey = liveRatingKey,
                    thumbUrl = thumbUrl,
                    mediaAvailable = meta?.isAvailable == true && liveRatingKey != null,
                    reporterDisplayName = resolveReporterName(merged, identities),
                    miruUserId = merged.miruUserId,
                    miruAccountId = merged.miruAccountId,
                    reporterMatched = merged.miruAccountId != null || merged.miruUserId != null,
                    reportCount = merged.reportCount,
                    summaryText = merged.summaryText,
                    resolutionNote = merged.resolutionNote,
                    externalUrl = externalUrl,
                    mirroredSources = mirroredLinks,
                    sourceAccessMode = sourceAccessMode,
                    allowedDecisions = allowedDecisions,
                    trackerManaged = primary.trackerManaged,
                    supportsInternalNotes = primary.trackerManaged,
                    reportedAtMs = merged.reportedAtMs,
                    updatedAtMs = merged.updatedAtMs,
                    resolvedAtMs = merged.resolvedAtMs,
                    syncedAtMs = merged.syncedAtMs,
                )
            }
        }

    private fun buildValidatedExternalLinks(
        entry: DeduplicatedReportedIssue,
        providerByKey: Map<Pair<String, String>, CanonicalIssueProvider>,
    ): List<ReportedIssueExternalLink> =
        entry.allMembers().mapNotNull { member ->
            val mType = member.sourceType.lowercase(Locale.ROOT)
            val provider = providerByKey[mType to member.sourceInstanceId] ?: return@mapNotNull null
            val url = provider.buildDeepLinkUrl(member.externalIssueId) ?: return@mapNotNull null
            ReportedIssueExternalLink(
                sourceType = mType,
                sourceInstanceId = member.sourceInstanceId,
                displayName = provider.source.displayName,
                externalIssueId = member.externalIssueId,
                externalUrl = url,
            )
        }

    private fun buildSourceInfos(
        providers: List<CanonicalIssueProvider>,
        statusByKey: Map<Pair<String, String>, ReportedIssueSourceStatusRecord>,
        settingsByKey: Map<Pair<String, String>, ReportedIssueSourceSettingsRecord> = emptyMap(),
    ): List<ReportedIssueSourceInfo> =
        providers.map { provider ->
            val src = provider.source
            val key = src.providerType.lowercase(Locale.ROOT) to src.instanceId
            val status = statusByKey[key]
            val settings = settingsByKey[key]
            val localEnabled =
                if (src.serverId != null) {
                    provider.isEnabled && settings?.enabled != false
                } else {
                    provider.isEnabled
                }
            val effectiveAccessMode =
                if (!localEnabled) {
                    CanonicalAccessMode.DISABLED
                } else {
                    status?.accessMode ?: CanonicalAccessMode.FULL
                }
            val effectiveDecisions =
                if (!localEnabled) {
                    emptySet()
                } else if (status != null && status.effectiveDecisions.isNotEmpty()) {
                    status.effectiveDecisions
                } else if (effectiveAccessMode == CanonicalAccessMode.FULL) {
                    provider.capabilities.supportedDecisions
                } else {
                    emptySet()
                }
            ReportedIssueSourceInfo(
                sourceType = src.providerType.lowercase(Locale.ROOT),
                sourceInstanceId = src.instanceId,
                displayName = src.displayName,
                serverId = src.serverId,
                reportingEnabled = localEnabled && (status?.reportingEnabled ?: true),
                accessMode = effectiveAccessMode,
                effectiveDecisions = effectiveDecisions,
                openCount = if (localEnabled) status?.openCount else 0,
                resolvedCount = if (localEnabled) status?.resolvedCount else 0,
                dismissedCount = if (localEnabled) status?.dismissedCount else 0,
                externalUrl = provider.buildDeepLinkUrl(null),
                lastSyncedAtMs = status?.lastSyncedAtMs,
                lastError = status?.lastError,
            )
        }

    private fun buildSourceExternalBaseUrls(
        providers: List<CanonicalIssueProvider>,
    ): Map<Pair<String, String>, String> =
        buildMap(providers.size) {
            for (provider in providers) {
                val src = provider.source
                val url = src.validatedExternalBaseUrl ?: continue
                put(src.providerType.trim().lowercase(Locale.ROOT) to src.instanceId, url)
            }
        }

    private suspend fun loadReporterIdentities(
        records: List<ReportedIssueCacheRecord>,
    ): Either<MiruError, ReporterIdentityBundle> =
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
            ReporterIdentityBundle(mediaIdentities = mediaIdentities, accountProfiles = accountProfiles)
        }

    private fun resolveReporterName(
        record: ReportedIssueCacheRecord,
        identities: ReporterIdentityBundle,
    ): String {
        val accountProfile = record.miruAccountId?.let { identities.accountProfiles[it] }
        val mediaIdentity = record.miruUserId?.let { identities.mediaIdentities[it] }
        return accountProfile?.displayName.normalizedDisplayName()
            ?: mediaIdentity?.displayName.normalizedDisplayName()
            ?: accountProfile?.username.normalizedDisplayName()
            ?: mediaIdentity?.user?.username.normalizedDisplayName()
            ?: record.reporterDisplayName.normalizedDisplayName()
            ?: UNKNOWN_REPORTER_DISPLAY
    }

    private fun validateListParams(
        statusRaw: String?,
        categoryRaw: String?,
        sortRaw: String?,
        page: Int,
        pageSize: Int,
    ): Either<MiruError.ValidationError, ValidatedListParams> =
        either {
            val status =
                if (statusRaw.isNullOrBlank()) {
                    ReportedIssueStatusFilter.OPEN
                } else {
                    ReportedIssueStatusFilter.parse(statusRaw)
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Invalid status parameter",
                                fieldErrors = mapOf("status" to "must be one of open, resolved, dismissed, all"),
                            ),
                        )
                }
            val category =
                if (categoryRaw.isNullOrBlank()) {
                    null
                } else {
                    val normalized = categoryRaw.trim().lowercase(Locale.ROOT)
                    CanonicalIssueCategory.entries.firstOrNull { it.wireValue == normalized }
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Invalid category parameter",
                                fieldErrors =
                                    mapOf(
                                        "category" to "must be one of video, audio, subtitles, metadata, version, other",
                                    ),
                            ),
                        )
                }
            val sort =
                if (sortRaw.isNullOrBlank()) {
                    ReportedIssueSort.REPORTED_DESC
                } else {
                    ReportedIssueSort.parse(sortRaw)
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Invalid sort parameter",
                                fieldErrors = mapOf("sort" to "must be 'reported_desc' or 'updated_desc'"),
                            ),
                        )
                }
            ensure(page >= 1) {
                MiruError.ValidationError(
                    message = "Invalid page parameter",
                    fieldErrors = mapOf("page" to "must be 1 or greater"),
                )
            }
            ensure(pageSize in 1..MAX_ISSUES_PAGE_SIZE) {
                MiruError.ValidationError(
                    message = "Invalid pageSize parameter",
                    fieldErrors = mapOf("pageSize" to "must be between 1 and $MAX_ISSUES_PAGE_SIZE"),
                )
            }
            ValidatedListParams(status = status, category = category, sort = sort, page = page, pageSize = pageSize)
        }

    private data class ValidatedListParams(
        val status: ReportedIssueStatusFilter,
        val category: CanonicalIssueCategory?,
        val sort: ReportedIssueSort,
        val page: Int,
        val pageSize: Int,
    )

    private data class ReporterIdentityBundle(
        val mediaIdentities: Map<String, ResolvedMediaUserIdentity> = emptyMap(),
        val accountProfiles: Map<String, AuthAccountProfileRecord> = emptyMap(),
    )

    companion object {
        const val DEFAULT_PAGE_SIZE = DEFAULT_ISSUES_PAGE_SIZE
        const val MAX_PAGE_SIZE = MAX_ISSUES_PAGE_SIZE
    }
}

private fun computeAggregateCounts(
    entries: List<DeduplicatedReportedIssue>,
    statuses: List<ReportedIssueSourceStatusRecord>,
    allRawRecords: List<ReportedIssueCacheRecord>,
): ReportedIssueCounts {
    var openCount = 0
    var resolvedCount = 0
    var dismissedCount = 0
    for (entry in entries) {
        when (entry.primary.status) {
            CanonicalIssueStatus.OPEN -> openCount += 1
            CanonicalIssueStatus.RESOLVED -> resolvedCount += 1
            CanonicalIssueStatus.DISMISSED -> dismissedCount += 1
        }
    }
    val cachedCountsBySource = HashMap<Pair<String, String>, IntArray>()
    for (record in allRawRecords) {
        val key = record.sourceType.lowercase(Locale.ROOT) to record.sourceInstanceId
        val buckets = cachedCountsBySource.getOrPut(key) { IntArray(3) }
        when (record.status) {
            CanonicalIssueStatus.OPEN -> buckets[0] += 1
            CanonicalIssueStatus.RESOLVED -> buckets[1] += 1
            CanonicalIssueStatus.DISMISSED -> buckets[2] += 1
        }
    }
    for (status in statuses) {
        val key = status.sourceType.lowercase(Locale.ROOT) to status.sourceInstanceId
        if (status.accessMode == CanonicalAccessMode.COUNTS_ONLY && status.reportingEnabled) {
            val cached = cachedCountsBySource[key]
            val cachedOpen = cached?.get(0) ?: 0
            val cachedResolved = cached?.get(1) ?: 0
            val cachedDismissed = cached?.get(2) ?: 0
            // Add only the uncached delta so pre-existing COUNTS_ONLY issues are never dropped
            // when a subset of tracker-managed issues also exists in the cache.
            openCount += ((status.openCount ?: 0) - cachedOpen).coerceAtLeast(0)
            resolvedCount += ((status.resolvedCount ?: 0) - cachedResolved).coerceAtLeast(0)
            dismissedCount += ((status.dismissedCount ?: 0) - cachedDismissed).coerceAtLeast(0)
        }
    }
    return ReportedIssueCounts(
        openCount = openCount,
        resolvedCount = resolvedCount,
        dismissedCount = dismissedCount,
    )
}

private fun matchesSearchQuery(
    record: ReportedIssueCacheRecord,
    resolvedTitle: String?,
    resolvedReporter: String,
    normalizedQuery: String,
): Boolean {
    if (resolvedTitle?.lowercase(Locale.ROOT)?.contains(normalizedQuery) == true) return true
    if (record.title?.lowercase(Locale.ROOT)?.contains(normalizedQuery) == true) return true
    if (record.episodeTitle?.lowercase(Locale.ROOT)?.contains(normalizedQuery) == true) return true
    if (resolvedReporter.lowercase(Locale.ROOT).contains(normalizedQuery)) return true
    if (record.reporterDisplayName?.lowercase(Locale.ROOT)?.contains(normalizedQuery) == true) return true
    if (record.summaryText?.lowercase(Locale.ROOT)?.contains(normalizedQuery) == true) return true
    if (record.externalIssueId.lowercase(Locale.ROOT).contains(normalizedQuery)) return true
    if (record.tmdbId?.toString()?.contains(normalizedQuery) == true) return true
    if (record.imdbId?.lowercase(Locale.ROOT)?.contains(normalizedQuery) == true) return true
    return false
}

private fun sortEntries(
    entries: List<DeduplicatedReportedIssue>,
    sort: ReportedIssueSort,
): List<DeduplicatedReportedIssue> =
    when (sort) {
        ReportedIssueSort.REPORTED_DESC ->
            entries.sortedWith(
                compareByDescending<DeduplicatedReportedIssue> { it.merged.reportedAtMs }
                    .thenByDescending { it.primary.id },
            )
        ReportedIssueSort.UPDATED_DESC ->
            entries.sortedWith(
                compareByDescending<DeduplicatedReportedIssue> { it.merged.updatedAtMs }
                    .thenByDescending { it.primary.id },
            )
    }

private fun extractNumericGuid(
    guids: List<String>,
    scheme: String,
): Long? {
    val prefix = "$scheme://"
    return guids.firstNotNullOfOrNull { raw ->
        if (raw.startsWith(prefix, ignoreCase = true)) {
            raw.substringAfter("://").trim().toLongOrNull()?.takeIf { it > 0L }
        } else {
            null
        }
    }
}

private fun extractTextGuid(
    guids: List<String>,
    scheme: String,
): String? {
    val prefix = "$scheme://"
    return guids.firstNotNullOfOrNull { raw ->
        if (raw.startsWith(prefix, ignoreCase = true)) {
            raw.substringAfter("://").trim().lowercase(Locale.ROOT).takeIf(String::isNotEmpty)
        } else {
            null
        }
    }
}
