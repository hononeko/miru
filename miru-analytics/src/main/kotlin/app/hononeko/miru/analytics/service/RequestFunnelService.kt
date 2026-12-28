package app.hononeko.miru.analytics.service

import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.analytics.cache.AnalyticsReadBulkhead
import app.hononeko.miru.analytics.cache.CachedEncodedStatsExecutor
import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsCacheKey
import app.hononeko.miru.analytics.cache.StatsHttpResponse
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.buildThumbUrl
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.normalizedDisplayName
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.persistence.model.AuthAccountProfileRecord
import app.hononeko.miru.persistence.model.PersonalRequestFunnelFilter
import app.hononeko.miru.persistence.model.PersonalWaitingRequestRecord
import app.hononeko.miru.persistence.model.RequestFunnelFilter
import app.hononeko.miru.persistence.model.RequestFunnelRange
import app.hononeko.miru.persistence.model.RequestFunnelReportRecord
import app.hononeko.miru.persistence.model.RequestFunnelRequesterRecord
import app.hononeko.miru.persistence.model.RequestFunnelRequesterSort
import app.hononeko.miru.persistence.model.TimeToFirstPlayBucketRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.SeerrRequestRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import app.hononeko.miru.service.MediaSectionAccessChecker
import app.hononeko.miru.service.ResolvedMediaUserIdentity
import app.hononeko.miru.service.ViewerIdentityResolver
import app.hononeko.miru.service.resolveOptionalServerId
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.serialization.Serializable
import java.util.Locale
import kotlin.math.roundToLong

private const val PERCENT_SCALE = 100.0
private const val ONE_DECIMAL_FACTOR = 10.0

@Serializable
data class RequestFunnelStages(
    val requestedCount: Int,
    val availableCount: Int,
    val startedByAnyoneCount: Int,
    val completedByAnyoneCount: Int,
    val startedByRequesterCount: Int,
    val completedByRequesterCount: Int,
    val availableRatePercent: Double? = null,
    val watchedByAnyoneRatePercent: Double? = null,
    val completedByAnyoneRatePercent: Double? = null,
    val watchedByRequesterRatePercent: Double? = null,
    val completedByRequesterRatePercent: Double? = null,
) {
    companion object {
        val EMPTY =
            RequestFunnelStages(
                requestedCount = 0,
                availableCount = 0,
                startedByAnyoneCount = 0,
                completedByAnyoneCount = 0,
                startedByRequesterCount = 0,
                completedByRequesterCount = 0,
            )
    }
}

@Serializable
data class TimeToFirstPlayBucket(
    val key: String,
    val label: String,
    val count: Int,
    val sharePercent: Double? = null,
)

@Serializable
data class RequestFunnelResult(
    val seerrConfigured: Boolean,
    val seerrEnabled: Boolean,
    val cachedRequestCount: Long,
    val range: String,
    val mediaType: String? = null,
    val stages: RequestFunnelStages,
    val totalRequestedBytes: Long,
    val medianTimeToFirstPlaySec: Long? = null,
    val p90TimeToFirstPlaySec: Long? = null,
    val requesterMedianTimeToFirstPlaySec: Long? = null,
    val requesterP90TimeToFirstPlaySec: Long? = null,
    val timeToFirstPlayBuckets: List<TimeToFirstPlayBucket>,
    val requesterTimeToFirstPlayBuckets: List<TimeToFirstPlayBucket>,
)

@Serializable
data class RequestFunnelRequesterItem(
    val requesterKey: String,
    val displayName: String,
    val miruUserId: String? = null,
    val miruAccountId: String? = null,
    val requesterMatched: Boolean,
    val totalRequests: Int,
    val availableCount: Int,
    val watchedByRequesterCount: Int,
    val completedByRequesterCount: Int,
    val watchedByRequesterPercent: Double? = null,
    val watchedByAnyoneCount: Int,
    val completedByAnyoneCount: Int,
    val watchedByAnyonePercent: Double? = null,
    val unwatchedCount: Int,
    val medianTimeToFirstPlaySec: Long? = null,
    val requesterMedianTimeToFirstPlaySec: Long? = null,
    val totalRequestedBytes: Long,
)

@Serializable
data class RequestFunnelRequestersResult(
    val seerrConfigured: Boolean,
    val seerrEnabled: Boolean,
    val cachedRequestCount: Long,
    val range: String,
    val mediaType: String? = null,
    val sort: String,
    val totalRequesters: Int,
    val requesters: List<RequestFunnelRequesterItem>,
)

@Serializable
data class PersonalWaitingRequestItem(
    val requestId: Long,
    val id: String? = null,
    val sourceType: String? = null,
    val sourceName: String? = null,
    val mediaType: String,
    val title: String,
    val year: Int? = null,
    val is4k: Boolean,
    val serverId: String,
    val ratingKey: String,
    val thumbUrl: String? = null,
    val requestedAtMs: Long,
    val availableAtMs: Long,
)

@Serializable
data class PersonalRequestFunnelResult(
    val seerrConfigured: Boolean,
    val seerrEnabled: Boolean,
    val hasAnyRequests: Boolean,
    val range: String,
    val requestedCount: Int,
    val availableCount: Int,
    val pendingCount: Int,
    val watchedByYouCount: Int,
    val completedByYouCount: Int,
    val unwatchedAvailableCount: Int,
    val availableRatePercent: Double? = null,
    val watchedByYouRatePercent: Double? = null,
    val completedByYouRatePercent: Double? = null,
    val medianTimeToFirstPlaySec: Long? = null,
    val waitingToWatchTotalCount: Int,
    val waitingToWatch: List<PersonalWaitingRequestItem> = emptyList(),
) {
    companion object {
        fun empty(
            range: RequestFunnelRange = RequestFunnelRange.ALL,
            seerrConfigured: Boolean = false,
            seerrEnabled: Boolean = false,
            hasAnyRequests: Boolean = false,
        ): PersonalRequestFunnelResult =
            PersonalRequestFunnelResult(
                seerrConfigured = seerrConfigured,
                seerrEnabled = seerrEnabled,
                hasAnyRequests = hasAnyRequests,
                range = range.wireValue,
                requestedCount = 0,
                availableCount = 0,
                pendingCount = 0,
                watchedByYouCount = 0,
                completedByYouCount = 0,
                unwatchedAvailableCount = 0,
                availableRatePercent = null,
                watchedByYouRatePercent = null,
                completedByYouRatePercent = null,
                medianTimeToFirstPlaySec = null,
                waitingToWatchTotalCount = 0,
                waitingToWatch = emptyList(),
            )
    }
}

/**
 * Service computing Seerr Request-to-Play funnel stages, time-to-first-play distributions,
 * admin requester leaderboards (MRU-167), and strictly personal viewer follow-through reports
 * (MRU-266) backed by [StatsResultCache].
 */
class RequestFunnelService(
    private val externalIntegrationRepository: ExternalIntegrationRepository,
    private val seerrRequestRepository: SeerrRequestRepository,
    private val mediaServerRepository: MediaServerRepository,
    private val userRepository: UserRepository,
    private val authAccountRepository: AuthAccountRepository,
    statsCache: StatsResultCache? = null,
    readBulkhead: AnalyticsReadBulkhead? = statsCache?.readBulkhead,
    analyticsTelemetry: AnalyticsQueryTelemetry? = statsCache?.analyticsTelemetry,
    private val sectionAccessCheckerProvider: () -> MediaSectionAccessChecker? = { null },
    private val clock: () -> Long = System::currentTimeMillis,
    private val mediaRequestRepository: MediaRequestRepository? = null,
    private val canonicalRequestSourceRegistry: CanonicalRequestSourceRegistry? = null,
) {
    private val statsExecutor =
        CachedEncodedStatsExecutor(
            statsCache = statsCache,
            readBulkhead = readBulkhead,
            analyticsTelemetry = analyticsTelemetry,
            clock = clock,
        )

    suspend fun getRequestFunnel(
        principal: MiruPrincipal,
        rangeRaw: String? = null,
        serverId: String? = null,
        mediaTypeRaw: String? = null,
    ): Either<MiruError, RequestFunnelResult> =
        either {
            principal.requireAdmin().bind()
            val params = validateFunnelParams(rangeRaw, mediaTypeRaw).bind()
            val nowMs = clock()
            val normalizedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            statsExecutor
                .executeDirect(
                    endpoint = "request_funnel",
                    rangeLabel = params.range.wireValue,
                    nowMs = nowMs,
                    buildKey = { generation -> funnelCacheKey(generation, normalizedServerId, params, nowMs) },
                    compute = { computeFunnel(params, normalizedServerId, nowMs) },
                ).bind()
        }

    suspend fun getRequestFunnelEncoded(
        principal: MiruPrincipal,
        rangeRaw: String? = null,
        serverId: String? = null,
        mediaTypeRaw: String? = null,
    ): Either<MiruError, StatsHttpResponse<RequestFunnelResult>> =
        either {
            principal.requireAdmin().bind()
            val params = validateFunnelParams(rangeRaw, mediaTypeRaw).bind()
            val nowMs = clock()
            val normalizedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            statsExecutor
                .executeDirectEncoded(
                    endpoint = "request_funnel",
                    rangeLabel = params.range.wireValue,
                    nowMs = nowMs,
                    buildKey = { generation -> funnelCacheKey(generation, normalizedServerId, params, nowMs) },
                    compute = { computeFunnel(params, normalizedServerId, nowMs) },
                ).bind()
        }

    suspend fun getRequestFunnelRequesters(
        principal: MiruPrincipal,
        rangeRaw: String? = null,
        serverId: String? = null,
        mediaTypeRaw: String? = null,
        sortRaw: String? = null,
        limit: Int = DEFAULT_LIMIT,
        offset: Int = 0,
    ): Either<MiruError, RequestFunnelRequestersResult> =
        either {
            principal.requireAdmin().bind()
            val params = validateRequestersParams(rangeRaw, mediaTypeRaw, sortRaw, limit, offset).bind()
            val nowMs = clock()
            val normalizedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            statsExecutor
                .executeDirect(
                    endpoint = "request_funnel_requesters",
                    rangeLabel = params.range.wireValue,
                    nowMs = nowMs,
                    buildKey = { generation -> requestersCacheKey(generation, normalizedServerId, params, nowMs) },
                    compute = { computeRequesters(params, normalizedServerId, nowMs) },
                ).bind()
        }

    suspend fun getRequestFunnelRequestersEncoded(
        principal: MiruPrincipal,
        rangeRaw: String? = null,
        serverId: String? = null,
        mediaTypeRaw: String? = null,
        sortRaw: String? = null,
        limit: Int = DEFAULT_LIMIT,
        offset: Int = 0,
    ): Either<MiruError, StatsHttpResponse<RequestFunnelRequestersResult>> =
        either {
            principal.requireAdmin().bind()
            val params = validateRequestersParams(rangeRaw, mediaTypeRaw, sortRaw, limit, offset).bind()
            val nowMs = clock()
            val normalizedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            statsExecutor
                .executeDirectEncoded(
                    endpoint = "request_funnel_requesters",
                    rangeLabel = params.range.wireValue,
                    nowMs = nowMs,
                    buildKey = { generation -> requestersCacheKey(generation, normalizedServerId, params, nowMs) },
                    compute = { computeRequesters(params, normalizedServerId, nowMs) },
                ).bind()
        }

    suspend fun getPersonalRequestFunnel(
        principal: MiruPrincipal,
        rangeRaw: String? = null,
        limit: Int = DEFAULT_PERSONAL_WAITING_LIMIT,
    ): Either<MiruError, PersonalRequestFunnelResult> =
        either {
            val params = validatePersonalParams(rangeRaw, limit).bind()
            ensureUnifiedSourceActive().bind()
            if (principal.linkedMediaUserIds.isEmpty()) {
                return@either PersonalRequestFunnelResult.empty(range = params.range)
            }
            val nowMs = clock()
            statsExecutor
                .executeDirect(
                    endpoint = "personal_request_funnel",
                    rangeLabel = params.range.wireValue,
                    nowMs = nowMs,
                    buildKey = { generation -> personalFunnelCacheKey(generation, principal, params.range, params.limit, nowMs) },
                    compute = { computePersonalFunnel(principal, params.range, params.limit, nowMs) },
                ).bind()
        }

    suspend fun getPersonalRequestFunnelEncoded(
        principal: MiruPrincipal,
        rangeRaw: String? = null,
        limit: Int = DEFAULT_PERSONAL_WAITING_LIMIT,
    ): Either<MiruError, StatsHttpResponse<PersonalRequestFunnelResult>> =
        either {
            val params = validatePersonalParams(rangeRaw, limit).bind()
            ensureUnifiedSourceActive().bind()
            if (principal.linkedMediaUserIds.isEmpty()) {
                return@either StatsHttpResponse.Direct(PersonalRequestFunnelResult.empty(range = params.range))
            }
            val nowMs = clock()
            statsExecutor
                .executeDirectEncoded(
                    endpoint = "personal_request_funnel",
                    rangeLabel = params.range.wireValue,
                    nowMs = nowMs,
                    buildKey = { generation -> personalFunnelCacheKey(generation, principal, params.range, params.limit, nowMs) },
                    compute = { computePersonalFunnel(principal, params.range, params.limit, nowMs) },
                ).bind()
        }

    private suspend fun computePersonalFunnel(
        principal: MiruPrincipal,
        range: RequestFunnelRange,
        limit: Int,
        nowMs: Long,
    ): Either<MiruError, PersonalRequestFunnelResult> =
        either {
            val (sourcesConfigured, sourcesEnabled, providerNames) = resolveSourceAvailability().bind()
            if (!sourcesConfigured) {
                return@either PersonalRequestFunnelResult.empty(
                    range = range,
                    seerrConfigured = false,
                    seerrEnabled = false,
                    hasAnyRequests = false,
                )
            }

            val fromMs = range.days?.let { days -> nowMs - days.toLong() * MILLIS_PER_DAY }
            val personalFilter =
                PersonalRequestFunnelFilter(
                    accountId = principal.accountId,
                    linkedMediaUserIds = principal.linkedMediaUserIds.toSet(),
                    fromMs = fromMs,
                )
            val report =
                if (mediaRequestRepository != null && canonicalRequestSourceRegistry != null) {
                    mediaRequestRepository.analyzePersonalRequestFunnel(personalFilter).bind()
                } else {
                    seerrRequestRepository.analyzePersonalRequestFunnel(personalFilter).bind()
                }

            if (!report.hasAnyRequests || report.requestedCount == 0) {
                return@either PersonalRequestFunnelResult.empty(
                    range = range,
                    seerrConfigured = true,
                    seerrEnabled = sourcesEnabled,
                    hasAnyRequests = report.hasAnyRequests,
                )
            }

            val accessibleWaiting = filterAccessibleWaitingCandidates(principal, report.waitingCandidates)
            val previewItems =
                accessibleWaiting
                    .take(limit)
                    .map { candidate ->
                        val srcType = candidate.sourceType?.lowercase(Locale.ROOT)
                        val srcName =
                            if (srcType != null && candidate.sourceInstanceId != null) {
                                providerNames[srcType to candidate.sourceInstanceId]
                                    ?: srcType.replaceFirstChar { it.titlecase(Locale.ROOT) }
                            } else {
                                srcType?.replaceFirstChar { it.titlecase(Locale.ROOT) }
                            }
                        PersonalWaitingRequestItem(
                            requestId = candidate.requestId,
                            id = candidate.canonicalId,
                            sourceType = srcType,
                            sourceName = srcName,
                            mediaType = candidate.mediaType.wireValue,
                            title = candidate.title,
                            year = candidate.year,
                            is4k = candidate.is4k,
                            serverId = candidate.serverId,
                            ratingKey = candidate.ratingKey,
                            thumbUrl = candidate.thumbPath?.let { path -> buildThumbUrl(candidate.ratingKey, path, candidate.serverId) },
                            requestedAtMs = candidate.requestedAtMs,
                            availableAtMs = candidate.availableAtMs,
                        )
                    }

            PersonalRequestFunnelResult(
                seerrConfigured = true,
                seerrEnabled = sourcesEnabled,
                hasAnyRequests = true,
                range = range.wireValue,
                requestedCount = report.requestedCount,
                availableCount = report.availableCount,
                pendingCount = (report.requestedCount - report.availableCount).coerceAtLeast(0),
                watchedByYouCount = report.watchedByYouCount,
                completedByYouCount = report.completedByYouCount,
                unwatchedAvailableCount = report.unwatchedAvailableCount,
                availableRatePercent = ratePercent(report.availableCount, report.requestedCount),
                watchedByYouRatePercent = ratePercent(report.watchedByYouCount, report.availableCount),
                completedByYouRatePercent = ratePercent(report.completedByYouCount, report.availableCount),
                medianTimeToFirstPlaySec = report.medianTimeToFirstPlaySec,
                waitingToWatchTotalCount = accessibleWaiting.size,
                waitingToWatch = previewItems,
            )
        }

    private suspend fun filterAccessibleWaitingCandidates(
        principal: MiruPrincipal,
        candidates: List<PersonalWaitingRequestRecord>,
    ): List<PersonalWaitingRequestRecord> {
        if (candidates.isEmpty() || principal.isAdmin()) return candidates
        val checker = sectionAccessCheckerProvider() ?: return emptyList()
        val allowedBySection = HashMap<Pair<String, String?>, Boolean>()
        return candidates.filter { candidate ->
            val key = candidate.serverId to candidate.sectionKey
            allowedBySection.getOrPut(key) {
                checker
                    .canAccessKnownSection(
                        principal = principal,
                        serverId = candidate.serverId,
                        sectionKey = candidate.sectionKey,
                    ).fold(ifLeft = { false }, ifRight = { it })
            }
        }
    }

    private suspend fun computeFunnel(
        params: ValidatedFunnelParams,
        normalizedServerId: String?,
        nowMs: Long,
    ): Either<MiruError, RequestFunnelResult> =
        either {
            val (sourcesConfigured, sourcesEnabled, _) = resolveSourceAvailability().bind()
            if (!sourcesConfigured) {
                val emptyBuckets = RequestFunnelReportRecord.EMPTY_BUCKETS.map { it.toResult() }
                return@either RequestFunnelResult(
                    seerrConfigured = false,
                    seerrEnabled = false,
                    cachedRequestCount = 0L,
                    range = params.range.wireValue,
                    mediaType = params.mediaType?.wireValue,
                    stages = RequestFunnelStages.EMPTY,
                    totalRequestedBytes = 0L,
                    timeToFirstPlayBuckets = emptyBuckets,
                    requesterTimeToFirstPlayBuckets = emptyBuckets,
                )
            }

            val unifiedRepo = if (canonicalRequestSourceRegistry != null) mediaRequestRepository else null
            val cachedCount =
                if (unifiedRepo != null) {
                    unifiedRepo.count().bind()
                } else {
                    seerrRequestRepository.count().bind()
                }
            val fromMs = params.range.days?.let { days -> nowMs - days.toLong() * MILLIS_PER_DAY }
            val funnelFilter =
                RequestFunnelFilter(
                    fromMs = fromMs,
                    serverId = normalizedServerId,
                    mediaType = params.mediaType,
                )
            val report =
                if (unifiedRepo != null) {
                    unifiedRepo.analyzeRequestFunnel(funnelFilter).bind()
                } else {
                    seerrRequestRepository.analyzeRequestFunnel(funnelFilter).bind()
                }

            val s = report.stages
            RequestFunnelResult(
                seerrConfigured = true,
                seerrEnabled = sourcesEnabled,
                cachedRequestCount = cachedCount,
                range = params.range.wireValue,
                mediaType = params.mediaType?.wireValue,
                stages =
                    RequestFunnelStages(
                        requestedCount = s.requestedCount,
                        availableCount = s.availableCount,
                        startedByAnyoneCount = s.startedByAnyoneCount,
                        completedByAnyoneCount = s.completedByAnyoneCount,
                        startedByRequesterCount = s.startedByRequesterCount,
                        completedByRequesterCount = s.completedByRequesterCount,
                        availableRatePercent = ratePercent(s.availableCount, s.requestedCount),
                        watchedByAnyoneRatePercent = ratePercent(s.startedByAnyoneCount, s.availableCount),
                        completedByAnyoneRatePercent = ratePercent(s.completedByAnyoneCount, s.availableCount),
                        watchedByRequesterRatePercent = ratePercent(s.startedByRequesterCount, s.availableCount),
                        completedByRequesterRatePercent = ratePercent(s.completedByRequesterCount, s.availableCount),
                    ),
                totalRequestedBytes = report.totalRequestedBytes,
                medianTimeToFirstPlaySec = report.medianTimeToFirstPlaySec,
                p90TimeToFirstPlaySec = report.p90TimeToFirstPlaySec,
                requesterMedianTimeToFirstPlaySec = report.requesterMedianTimeToFirstPlaySec,
                requesterP90TimeToFirstPlaySec = report.requesterP90TimeToFirstPlaySec,
                timeToFirstPlayBuckets = report.timeToFirstPlayBuckets.map { it.toResult() },
                requesterTimeToFirstPlayBuckets = report.requesterTimeToFirstPlayBuckets.map { it.toResult() },
            )
        }

    private suspend fun computeRequesters(
        params: ValidatedRequestersParams,
        normalizedServerId: String?,
        nowMs: Long,
    ): Either<MiruError, RequestFunnelRequestersResult> =
        either {
            val (sourcesConfigured, sourcesEnabled, _) = resolveSourceAvailability().bind()
            if (!sourcesConfigured) {
                return@either RequestFunnelRequestersResult(
                    seerrConfigured = false,
                    seerrEnabled = false,
                    cachedRequestCount = 0L,
                    range = params.range.wireValue,
                    mediaType = params.mediaType?.wireValue,
                    sort = params.sort.wireValue,
                    totalRequesters = 0,
                    requesters = emptyList(),
                )
            }

            val unifiedRepo = if (canonicalRequestSourceRegistry != null) mediaRequestRepository else null
            val cachedCount =
                if (unifiedRepo != null) {
                    unifiedRepo.count().bind()
                } else {
                    seerrRequestRepository.count().bind()
                }
            val fromMs = params.range.days?.let { days -> nowMs - days.toLong() * MILLIS_PER_DAY }
            val funnelFilter =
                RequestFunnelFilter(
                    fromMs = fromMs,
                    serverId = normalizedServerId,
                    mediaType = params.mediaType,
                )
            val report =
                if (unifiedRepo != null) {
                    unifiedRepo.analyzeRequestFunnel(funnelFilter).bind()
                } else {
                    seerrRequestRepository.analyzeRequestFunnel(funnelFilter).bind()
                }

            val identities = loadRequesterIdentities(report.requesters).bind()
            val mapped =
                report.requesters.map { row ->
                    RequestFunnelRequesterItem(
                        requesterKey = row.requesterKey,
                        displayName =
                            resolveRequesterDisplayName(
                                miruAccountId = row.miruAccountId,
                                miruUserId = row.miruUserId,
                                seerrDisplayName = row.requesterDisplayName,
                                identities = identities,
                            ),
                        miruUserId = row.miruUserId,
                        miruAccountId = row.miruAccountId,
                        requesterMatched = row.requesterMatched,
                        totalRequests = row.totalRequests,
                        availableCount = row.availableCount,
                        watchedByRequesterCount = row.watchedByRequesterCount,
                        completedByRequesterCount = row.completedByRequesterCount,
                        watchedByRequesterPercent =
                            if (row.requesterMatched) {
                                ratePercent(row.watchedByRequesterCount, row.availableCount)
                            } else {
                                null
                            },
                        watchedByAnyoneCount = row.watchedByAnyoneCount,
                        completedByAnyoneCount = row.completedByAnyoneCount,
                        watchedByAnyonePercent = ratePercent(row.watchedByAnyoneCount, row.availableCount),
                        unwatchedCount = row.unwatchedCount,
                        medianTimeToFirstPlaySec = row.medianTimeToFirstPlaySec,
                        requesterMedianTimeToFirstPlaySec = row.requesterMedianTimeToFirstPlaySec,
                        totalRequestedBytes = row.totalRequestedBytes,
                    )
                }

            val sorted = sortRequesters(mapped, params.sort)
            val paged = sorted.drop(params.offset).take(params.limit)

            RequestFunnelRequestersResult(
                seerrConfigured = true,
                seerrEnabled = sourcesEnabled,
                cachedRequestCount = cachedCount,
                range = params.range.wireValue,
                mediaType = params.mediaType?.wireValue,
                sort = params.sort.wireValue,
                totalRequesters = sorted.size,
                requesters = paged,
            )
        }

    private suspend fun ensureUnifiedSourceActive(): Either<MiruError, Unit> =
        either {
            if (mediaRequestRepository != null && canonicalRequestSourceRegistry != null) {
                val availability = canonicalRequestSourceRegistry.availability().bind()
                if (!availability.hasAnySource) {
                    raise(MiruError.Conflict("No media request source is configured or enabled"))
                }
            }
        }

    private suspend fun resolveSourceAvailability(): Either<MiruError, Triple<Boolean, Boolean, Map<Pair<String, String>, String>>> =
        either {
            if (mediaRequestRepository != null && canonicalRequestSourceRegistry != null) {
                val availability = canonicalRequestSourceRegistry.availability().bind()
                if (!availability.hasAnySource) {
                    raise(MiruError.Conflict("No media request source is configured or enabled"))
                }
                val providerNames =
                    if (availability.configuredSourceCount > 0) {
                        canonicalRequestSourceRegistry
                            .listSources()
                            .bind()
                            .associate { (it.source.providerType.lowercase(Locale.ROOT) to it.source.instanceId) to it.source.displayName }
                    } else {
                        emptyMap()
                    }
                Triple(availability.configuredSourceCount > 0, availability.enabledSourceCount > 0, providerNames)
            } else {
                val integration = externalIntegrationRepository.findByType(IntegrationType.SEERR).bind()
                Triple(integration != null, integration?.enabled == true, emptyMap())
            }
        }

    private fun sortRequesters(
        items: List<RequestFunnelRequesterItem>,
        sort: RequestFunnelRequesterSort,
    ): List<RequestFunnelRequesterItem> {
        val tieBreaker =
            compareByDescending<RequestFunnelRequesterItem> { it.totalRequests }
                .thenByDescending { it.totalRequestedBytes }
                .thenBy { it.displayName.lowercase() }
                .thenBy { it.requesterKey }

        val comparator: Comparator<RequestFunnelRequesterItem> =
            when (sort) {
                RequestFunnelRequesterSort.REQUESTS_DESC -> tieBreaker
                RequestFunnelRequesterSort.REQUESTS_ASC ->
                    compareBy<RequestFunnelRequesterItem> { it.totalRequests }.then(tieBreaker)
                RequestFunnelRequesterSort.REQUESTER_WATCH_RATE_DESC ->
                    compareBy<RequestFunnelRequesterItem> { it.watchedByRequesterPercent == null }
                        .thenByDescending { it.watchedByRequesterPercent ?: Double.NEGATIVE_INFINITY }
                        .then(tieBreaker)
                RequestFunnelRequesterSort.REQUESTER_WATCH_RATE_ASC ->
                    compareBy<RequestFunnelRequesterItem> { it.watchedByRequesterPercent == null }
                        .thenBy { it.watchedByRequesterPercent ?: Double.POSITIVE_INFINITY }
                        .then(tieBreaker)
                RequestFunnelRequesterSort.OVERALL_WATCH_RATE_DESC ->
                    compareBy<RequestFunnelRequesterItem> { it.watchedByAnyonePercent == null }
                        .thenByDescending { it.watchedByAnyonePercent ?: Double.NEGATIVE_INFINITY }
                        .then(tieBreaker)
                RequestFunnelRequesterSort.OVERALL_WATCH_RATE_ASC ->
                    compareBy<RequestFunnelRequesterItem> { it.watchedByAnyonePercent == null }
                        .thenBy { it.watchedByAnyonePercent ?: Double.POSITIVE_INFINITY }
                        .then(tieBreaker)
                RequestFunnelRequesterSort.MEDIAN_TIME_ASC ->
                    compareBy<RequestFunnelRequesterItem> { it.medianTimeToFirstPlaySec == null }
                        .thenBy { it.medianTimeToFirstPlaySec ?: Long.MAX_VALUE }
                        .then(tieBreaker)
                RequestFunnelRequesterSort.MEDIAN_TIME_DESC ->
                    compareBy<RequestFunnelRequesterItem> { it.medianTimeToFirstPlaySec == null }
                        .thenByDescending { it.medianTimeToFirstPlaySec ?: Long.MIN_VALUE }
                        .then(tieBreaker)
                RequestFunnelRequesterSort.SIZE_DESC ->
                    compareByDescending<RequestFunnelRequesterItem> { it.totalRequestedBytes }.then(tieBreaker)
                RequestFunnelRequesterSort.SIZE_ASC ->
                    compareBy<RequestFunnelRequesterItem> { it.totalRequestedBytes }.then(tieBreaker)
            }
        return items.sortedWith(comparator)
    }

    private suspend fun loadRequesterIdentities(
        requesters: List<RequestFunnelRequesterRecord>,
    ): Either<MiruError, RequesterIdentityBundle> =
        either {
            val mediaUserIds = requesters.mapNotNullTo(LinkedHashSet()) { it.miruUserId }
            val accountIds = requesters.mapNotNullTo(LinkedHashSet()) { it.miruAccountId }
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
            RequesterIdentityBundle(
                mediaIdentities = mediaIdentities,
                accountProfiles = accountProfiles,
            )
        }

    private fun resolveRequesterDisplayName(
        miruAccountId: String?,
        miruUserId: String?,
        seerrDisplayName: String?,
        identities: RequesterIdentityBundle,
    ): String {
        val accountProfile = miruAccountId?.let { identities.accountProfiles[it] }
        val mediaIdentity = miruUserId?.let { identities.mediaIdentities[it] }
        return accountProfile?.displayName.normalizedDisplayName()
            ?: mediaIdentity?.displayName.normalizedDisplayName()
            ?: accountProfile?.username.normalizedDisplayName()
            ?: mediaIdentity?.user?.username.normalizedDisplayName()
            ?: seerrDisplayName.normalizedDisplayName()
            ?: UNKNOWN_REQUESTER_LABEL
    }

    private fun validatePersonalParams(
        rangeRaw: String?,
        limit: Int,
    ): Either<MiruError.ValidationError, ValidatedPersonalParams> =
        either {
            val range =
                if (rangeRaw.isNullOrBlank()) {
                    DEFAULT_PERSONAL_RANGE
                } else {
                    RequestFunnelRange.parse(rangeRaw)
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Invalid range parameter",
                                fieldErrors = mapOf("range" to "must be one of 30d, 90d, 365d, all"),
                            ),
                        )
                }
            ensure(limit in 1..MAX_PERSONAL_WAITING_LIMIT) {
                MiruError.ValidationError(
                    message = "Invalid limit parameter",
                    fieldErrors = mapOf("limit" to "must be between 1 and $MAX_PERSONAL_WAITING_LIMIT"),
                )
            }
            ValidatedPersonalParams(range = range, limit = limit)
        }

    private fun validateFunnelParams(
        rangeRaw: String?,
        mediaTypeRaw: String?,
    ): Either<MiruError.ValidationError, ValidatedFunnelParams> =
        either {
            val range =
                if (rangeRaw.isNullOrBlank()) {
                    DEFAULT_RANGE
                } else {
                    RequestFunnelRange.parse(rangeRaw)
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Invalid range parameter",
                                fieldErrors = mapOf("range" to "must be one of 30d, 90d, 365d, all"),
                            ),
                        )
                }
            val mediaType =
                if (mediaTypeRaw.isNullOrBlank()) {
                    null
                } else {
                    ExternalMediaType.parse(mediaTypeRaw)
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Invalid mediaType parameter",
                                fieldErrors = mapOf("mediaType" to "must be 'movie' or 'tv'"),
                            ),
                        )
                }
            ValidatedFunnelParams(range = range, mediaType = mediaType)
        }

    private fun validateRequestersParams(
        rangeRaw: String?,
        mediaTypeRaw: String?,
        sortRaw: String?,
        limit: Int,
        offset: Int,
    ): Either<MiruError.ValidationError, ValidatedRequestersParams> =
        either {
            val base = validateFunnelParams(rangeRaw, mediaTypeRaw).bind()
            ensure(limit in 1..MAX_LIMIT) {
                MiruError.ValidationError(
                    message = "Invalid limit parameter",
                    fieldErrors = mapOf("limit" to "must be between 1 and $MAX_LIMIT"),
                )
            }
            ensure(offset >= 0) {
                MiruError.ValidationError(
                    message = "Invalid offset parameter",
                    fieldErrors = mapOf("offset" to "must be 0 or greater"),
                )
            }
            val sort =
                if (sortRaw.isNullOrBlank()) {
                    RequestFunnelRequesterSort.REQUESTS_DESC
                } else {
                    RequestFunnelRequesterSort.parse(sortRaw)
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Invalid sort parameter",
                                fieldErrors =
                                    mapOf(
                                        "sort" to
                                            "must be one of ${RequestFunnelRequesterSort.entries.joinToString(", ") { it.wireValue }}",
                                    ),
                            ),
                        )
                }
            ValidatedRequestersParams(
                range = base.range,
                mediaType = base.mediaType,
                sort = sort,
                limit = limit,
                offset = offset,
            )
        }

    private fun personalFunnelCacheKey(
        generation: Long,
        principal: MiruPrincipal,
        range: RequestFunnelRange,
        limit: Int,
        nowMs: Long,
    ): StatsCacheKey<PersonalRequestFunnelResult> {
        val roleVariant = if (principal.isAdmin()) "admin" else "user"
        return StatsCacheKey(
            generation = generation,
            endpoint = StatsCacheEndpoint.PersonalRequestFunnel,
            serverId = null,
            scopedUserIds = principal.linkedMediaUserIds.toSet(),
            viewerId = principal.accountId,
            period = range.wireValue,
            metric = AnalyticsMetric.PLAYS,
            utcDay = if (range == RequestFunnelRange.ALL) null else nowMs / MILLIS_PER_DAY,
            variant = "$roleVariant:$limit",
        )
    }

    private fun funnelCacheKey(
        generation: Long,
        normalizedServerId: String?,
        params: ValidatedFunnelParams,
        nowMs: Long,
    ): StatsCacheKey<RequestFunnelResult> =
        StatsCacheKey(
            generation = generation,
            endpoint = StatsCacheEndpoint.RequestFunnel,
            serverId = normalizedServerId,
            scopedUserIds = null,
            viewerId = null,
            period = params.range.wireValue,
            metric = AnalyticsMetric.PLAYS,
            utcDay = if (params.range == RequestFunnelRange.ALL) null else nowMs / MILLIS_PER_DAY,
            variant = params.mediaType?.wireValue,
        )

    private fun requestersCacheKey(
        generation: Long,
        normalizedServerId: String?,
        params: ValidatedRequestersParams,
        nowMs: Long,
    ): StatsCacheKey<RequestFunnelRequestersResult> =
        StatsCacheKey(
            generation = generation,
            endpoint = StatsCacheEndpoint.RequestFunnelRequesters,
            serverId = normalizedServerId,
            scopedUserIds = null,
            viewerId = null,
            period = params.range.wireValue,
            metric = AnalyticsMetric.PLAYS,
            utcDay = if (params.range == RequestFunnelRange.ALL) null else nowMs / MILLIS_PER_DAY,
            variant = "${params.mediaType?.wireValue ?: "all"}:${params.sort.wireValue}:${params.limit}:${params.offset}",
        )

    private fun ratePercent(
        numerator: Int,
        denominator: Int,
    ): Double? {
        if (denominator <= 0) return null
        return ((numerator.toDouble() * PERCENT_SCALE / denominator.toDouble()) * ONE_DECIMAL_FACTOR).roundToLong() /
            ONE_DECIMAL_FACTOR
    }

    private fun TimeToFirstPlayBucketRecord.toResult(): TimeToFirstPlayBucket =
        TimeToFirstPlayBucket(
            key = key.wireValue,
            label = key.label,
            count = count,
            sharePercent = sharePercent,
        )

    private data class ValidatedPersonalParams(
        val range: RequestFunnelRange,
        val limit: Int,
    )

    private data class ValidatedFunnelParams(
        val range: RequestFunnelRange,
        val mediaType: ExternalMediaType?,
    )

    private data class ValidatedRequestersParams(
        val range: RequestFunnelRange,
        val mediaType: ExternalMediaType?,
        val sort: RequestFunnelRequesterSort,
        val limit: Int,
        val offset: Int,
    )

    private data class RequesterIdentityBundle(
        val mediaIdentities: Map<String, ResolvedMediaUserIdentity>,
        val accountProfiles: Map<String, AuthAccountProfileRecord>,
    )

    companion object {
        val DEFAULT_RANGE: RequestFunnelRange = RequestFunnelRange.DAYS_90
        val DEFAULT_PERSONAL_RANGE: RequestFunnelRange = RequestFunnelRange.ALL
        const val DEFAULT_PERSONAL_WAITING_LIMIT = 5
        const val MAX_PERSONAL_WAITING_LIMIT = 100
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 500
        private const val MILLIS_PER_DAY = 86_400_000L
        private const val UNKNOWN_REQUESTER_LABEL = "Unknown requester"
    }
}
