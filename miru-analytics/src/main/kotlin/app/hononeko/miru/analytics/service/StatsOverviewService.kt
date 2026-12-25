package app.hononeko.miru.analytics.service

import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.analytics.cache.AnalyticsReadBulkhead
import app.hononeko.miru.analytics.cache.CachedStatsPlan
import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsCacheKey
import app.hononeko.miru.analytics.cache.StatsHttpResponse
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.model.DailyDimensionStatsRollup
import app.hononeko.miru.persistence.model.DailyPlaybackStatsRollup
import app.hononeko.miru.persistence.model.DailyUserRollupBucket
import app.hononeko.miru.persistence.model.MovieTargetLookup
import app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate
import app.hononeko.miru.persistence.model.ShowTargetLookup
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.TopMediaStatsRollup
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.LibraryCatalogRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.ViewerIdentityResolver
import app.hononeko.miru.service.ViewerIdentityResolver.withShownName
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

private const val HOURS_IN_DAY = 24
private const val DAILY_MEDIA_HOUR_BUCKET_MS = 3_600_000L
private const val DAILY_MEDIA_DAY_BUCKET_MS = 86_400_000L
private val DAY_NAMES = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

private data class UserStatsQueryResults(
    val daily: Either<MiruError.PersistenceError, DailyPlaybackStatsRollup>,
    val dimensions: Either<MiruError.PersistenceError, DailyDimensionStatsRollup>,
    val topMedia: Either<MiruError.PersistenceError, TopMediaStatsRollup>,
    val rewatched: Either<MiruError.PersistenceError, List<RewatchedMediaRollupCandidate>>,
    val dailyMedia: Either<MiruError.PersistenceError, DailyMediaAccumulator>?,
    val localDailyBuckets: Either<MiruError.PersistenceError, List<DailyUserRollupBucket>>?,
    val sectionTitleResolver: (String, String) -> String?,
)

class StatsOverviewService(
    private val analyticsQueryRepository: AnalyticsQueryRepository,
    private val userRepository: UserRepository,
    private val clock: () -> Long = System::currentTimeMillis,
    private val authAccountRepository: AuthAccountRepository? = null,
    statsCache: StatsResultCache? = null,
    private val mediaGraphReadRepository: MediaGraphReadRepository? = null,
    private val libraryCatalogRepository: LibraryCatalogRepository? = null,
    private val watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
    userPreferencesRepository: UserPreferencesRepository? = null,
    private val transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    readBulkhead: AnalyticsReadBulkhead? = statsCache?.readBulkhead,
    analyticsTelemetry: AnalyticsQueryTelemetry? = statsCache?.analyticsTelemetry,
    private val mediaServerRepository: MediaServerRepository? = null,
    private val featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
    private val capabilitiesForServer: (suspend (String) -> MediaServerCapabilities)? = null,
) {
    constructor(
        analyticsQueryRepository: AnalyticsQueryRepository,
        userRepository: UserRepository,
        clock: () -> Long = System::currentTimeMillis,
        authAccountRepository: AuthAccountRepository? = null,
        statsCache: StatsResultCache? = null,
        libraryRepository: LibraryRepository?,
        watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
        userPreferencesRepository: UserPreferencesRepository? = null,
        transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
        readBulkhead: AnalyticsReadBulkhead? = statsCache?.readBulkhead,
        analyticsTelemetry: AnalyticsQueryTelemetry? = statsCache?.analyticsTelemetry,
        mediaServerRepository: MediaServerRepository? = null,
        featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
        capabilitiesForServer: (suspend (String) -> MediaServerCapabilities)? = null,
    ) : this(
        analyticsQueryRepository = analyticsQueryRepository,
        userRepository = userRepository,
        clock = clock,
        authAccountRepository = authAccountRepository,
        statsCache = statsCache,
        mediaGraphReadRepository = libraryRepository,
        libraryCatalogRepository = libraryRepository,
        watchedThresholdPercent = watchedThresholdPercent,
        userPreferencesRepository = userPreferencesRepository,
        transactionRunner = transactionRunner,
        readBulkhead = readBulkhead,
        analyticsTelemetry = analyticsTelemetry,
        mediaServerRepository = mediaServerRepository,
        featurePolicy = featurePolicy,
        capabilitiesForServer = capabilitiesForServer,
    )

    private val scopeSupport =
        AnalyticsScopeSupport(
            userRepository = userRepository,
            authAccountRepository = authAccountRepository,
            statsCache = statsCache,
            mediaGraphReadRepository = mediaGraphReadRepository,
            libraryCatalogRepository = libraryCatalogRepository,
            userPreferencesRepository = userPreferencesRepository,
            clock = clock,
            readBulkhead = readBulkhead,
            analyticsTelemetry = analyticsTelemetry,
            mediaServerRepository = mediaServerRepository,
        )

    suspend fun getOverviewStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
        granularityRaw: String? = null,
    ): Either<MiruError, OverviewStats> =
        scopeSupport.executePlan(overviewStatsPlan(principal, rangeRaw, metricRaw, serverId, tzRaw, granularityRaw))

    suspend fun getOverviewStatsEncoded(
        principal: MiruPrincipal,
        rangeRaw: String?,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
        granularityRaw: String? = null,
    ): Either<MiruError, StatsHttpResponse<OverviewStats>> =
        scopeSupport.executePlanEncoded(overviewStatsPlan(principal, rangeRaw, metricRaw, serverId, tzRaw, granularityRaw))

    private fun overviewStatsPlan(
        principal: MiruPrincipal,
        rangeRaw: String?,
        metricRaw: String?,
        serverId: String?,
        tzRaw: String?,
        granularityRaw: String?,
    ): CachedStatsPlan<ZoneId, OverviewStats> =
        CachedStatsPlan(
            endpoint = "overview",
            range = rangeRaw ?: "30d",
            resolveKeyAndContext = { generation ->
                resolveOverviewKeyAndZone(principal, rangeRaw, metricRaw, serverId, tzRaw, granularityRaw, generation).bind()
            },
            compute = { preloadedZone ->
                computeOverviewStats(principal, rangeRaw, metricRaw, serverId, tzRaw, granularityRaw, preloadedZone)
            },
        )

    suspend fun getTopStatsEncoded(
        principal: MiruPrincipal,
        params: TopStatsQueryParams,
    ): Either<MiruError, StatsHttpResponse<TopStatsResult>> =
        executeTopStatsEncoded(
            principal = principal,
            params = params,
            scopeSupport = scopeSupport,
            analyticsQueryRepository = analyticsQueryRepository,
            userRepository = userRepository,
            authAccountRepository = authAccountRepository,
            libraryRepository = mediaGraphReadRepository,
            transactionRunner = transactionRunner,
            clock = clock,
            featurePolicy = featurePolicy,
            capabilitiesForServer = capabilitiesForServer,
            mediaServerRepository = mediaServerRepository,
        )

    suspend fun getTopStats(
        principal: MiruPrincipal,
        params: TopStatsQueryParams,
    ): Either<MiruError, TopStatsResult> =
        getTopStatsEncoded(principal, params).map { response ->
            when (response) {
                is StatsHttpResponse.Direct -> response.value
                is StatsHttpResponse.PreEncoded -> StatsCacheEndpoint.Top.decode(response.payload)
            }
        }

    private suspend fun resolveOverviewKeyAndZone(
        principal: MiruPrincipal,
        rangeRaw: String?,
        metricRaw: String?,
        serverId: String?,
        tzRaw: String?,
        granularityRaw: String?,
        generation: Long,
    ): Either<MiruError, Pair<StatsCacheKey<OverviewStats>, ZoneId>> =
        either {
            val nowMs = clock()
            val range = parseStatsRange(rangeRaw, nowMs = nowMs).bind()
            val metric = parseMetric(metricRaw).bind()
            val granularity = parseStatsGranularity(granularityRaw, range).bind()
            val effectiveZone = scopeSupport.resolveCallerTimeZone(principal, tzRaw).bind() ?: ZoneOffset.UTC
            val key =
                StatsCacheKey(
                    generation = generation,
                    endpoint = StatsCacheEndpoint.Overview,
                    serverId = scopeSupport.resolveServerId(serverId).bind(),
                    scopedUserIds = principal.scopedMediaUserIds(),
                    viewerId = null,
                    period = range.label,
                    metric = metric,
                    utcDay = scopeSupport.rollingWindowDay(range, effectiveZone),
                    timeZoneId = normalizedTimeZoneId(effectiveZone),
                    variant = granularity.code,
                )
            key to effectiveZone
        }

    suspend fun getUserStats(
        principal: MiruPrincipal,
        userId: String,
        rangeRaw: String?,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
        granularityRaw: String? = null,
    ): Either<MiruError, UserStats> =
        scopeSupport.executePlan(userStatsPlan(principal, userId, rangeRaw, metricRaw, serverId, tzRaw, granularityRaw))

    suspend fun getUserStatsEncoded(
        principal: MiruPrincipal,
        userId: String,
        rangeRaw: String?,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
        granularityRaw: String? = null,
    ): Either<MiruError, StatsHttpResponse<UserStats>> =
        scopeSupport.executePlanEncoded(userStatsPlan(principal, userId, rangeRaw, metricRaw, serverId, tzRaw, granularityRaw))

    private fun userStatsPlan(
        principal: MiruPrincipal,
        userId: String,
        rangeRaw: String?,
        metricRaw: String?,
        serverId: String?,
        tzRaw: String?,
        granularityRaw: String?,
    ): CachedStatsPlan<Pair<ZoneId, app.hononeko.miru.service.ResolvedViewer>, UserStats> =
        CachedStatsPlan(
            endpoint = "user",
            range = rangeRaw ?: "30d",
            resolveKeyAndContext = { generation ->
                resolveUserStatsKeyAndContext(
                    principal,
                    userId,
                    rangeRaw,
                    metricRaw,
                    serverId,
                    tzRaw,
                    granularityRaw,
                    generation,
                ).bind()
            },
            compute = { ctx ->
                computeUserStats(
                    principal = principal,
                    userId = userId,
                    rangeRaw = rangeRaw,
                    metricRaw = metricRaw,
                    serverId = serverId,
                    tzRaw = tzRaw,
                    granularityRaw = granularityRaw,
                    preloadedZone = ctx?.first,
                    preloadedViewer = ctx?.second,
                )
            },
        )

    private suspend fun resolveUserStatsKeyAndContext(
        principal: MiruPrincipal,
        userId: String,
        rangeRaw: String?,
        metricRaw: String?,
        serverId: String?,
        tzRaw: String?,
        granularityRaw: String?,
        generation: Long,
    ): Either<MiruError, Pair<StatsCacheKey<UserStats>, Pair<ZoneId, app.hononeko.miru.service.ResolvedViewer>>> =
        either {
            val viewerId = userId.trim().takeIf { it.isNotEmpty() } ?: raise(MiruError.ValidationError("Invalid user id"))
            val normalizedServerId = scopeSupport.resolveServerId(serverId).bind()
            val range = parseStatsRange(rangeRaw, nowMs = clock()).bind()
            val granularity = parseStatsGranularity(granularityRaw, range).bind()
            val effectiveZone = scopeSupport.resolveCallerTimeZone(principal, tzRaw).bind() ?: ZoneOffset.UTC
            val resolvedViewer = scopeSupport.resolveViewer(principal, viewerId, normalizedServerId).bind()
            val key =
                StatsCacheKey(
                    generation = generation,
                    endpoint = StatsCacheEndpoint.User,
                    serverId = normalizedServerId,
                    scopedUserIds = resolvedViewer.targetMediaUserIds,
                    viewerId = viewerId,
                    period = range.label,
                    metric = parseMetric(metricRaw).bind(),
                    utcDay = scopeSupport.rollingWindowDay(range, effectiveZone),
                    timeZoneId = normalizedTimeZoneId(effectiveZone),
                    variant = granularity.code,
                )
            key to (effectiveZone to resolvedViewer)
        }

    suspend fun getHeatmapStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
    ): Either<MiruError, HeatmapStats> =
        scopeSupport.executePlan(heatmapStatsPlan(principal, rangeRaw, userId, metricRaw, serverId, tzRaw))

    suspend fun getHeatmapStatsEncoded(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
    ): Either<MiruError, StatsHttpResponse<HeatmapStats>> =
        scopeSupport.executePlanEncoded(heatmapStatsPlan(principal, rangeRaw, userId, metricRaw, serverId, tzRaw))

    private fun heatmapStatsPlan(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String?,
        metricRaw: String?,
        serverId: String?,
        tzRaw: String?,
    ): CachedStatsPlan<Unit, HeatmapStats> =
        CachedStatsPlan(
            endpoint = "heatmap",
            range = rangeRaw ?: DEFAULT_HEATMAP_RANGE,
            resolveKeyAndContext = { generation ->
                resolveHeatmapCacheKey(principal, rangeRaw, userId, metricRaw, serverId, tzRaw, generation).bind() to Unit
            },
            compute = { computeHeatmapStats(principal, rangeRaw, userId, metricRaw, serverId, tzRaw) },
        )

    private suspend fun resolveHeatmapCacheKey(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String?,
        metricRaw: String?,
        serverId: String?,
        tzRaw: String?,
        generation: Long,
    ): Either<MiruError, StatsCacheKey<HeatmapStats>> =
        either {
            val effectiveZone = scopeSupport.resolveCallerTimeZone(principal, tzRaw).bind() ?: ZoneOffset.UTC
            StatsCacheKey(
                generation = generation,
                endpoint = StatsCacheEndpoint.Heatmap,
                serverId = scopeSupport.resolveServerId(serverId).bind(),
                scopedUserIds = scopeSupport.resolveScopedStatsUserIds(principal, userId).bind(),
                viewerId = null,
                period = parseHeatmapRange(rangeRaw).bind().first,
                metric = parseMetric(metricRaw).bind(),
                // The grid is whole calendar days in effectiveZone up to today
                utcDay = localEpochDay(clock(), effectiveZone),
                timeZoneId = normalizedTimeZoneId(effectiveZone),
            )
        }

    suspend fun getClientStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, ClientStats> =
        scopeSupport.executePlan(clientStatsPlan(principal, rangeRaw, userId, metricRaw, serverId))

    suspend fun getClientStatsEncoded(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, StatsHttpResponse<ClientStats>> =
        scopeSupport.executePlanEncoded(clientStatsPlan(principal, rangeRaw, userId, metricRaw, serverId))

    private fun clientStatsPlan(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String?,
        metricRaw: String?,
        serverId: String?,
    ): CachedStatsPlan<Unit, ClientStats> =
        CachedStatsPlan(
            endpoint = "clients",
            range = rangeRaw ?: "30d",
            resolveKeyAndContext = { generation ->
                resolveClientCacheKey(principal, rangeRaw, userId, metricRaw, serverId, generation).bind() to Unit
            },
            compute = { computeClientStats(principal, rangeRaw, userId, metricRaw, serverId) },
        )

    private suspend fun resolveClientCacheKey(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String?,
        metricRaw: String?,
        serverId: String?,
        generation: Long,
    ): Either<MiruError, StatsCacheKey<ClientStats>> =
        either {
            val range = parseStatsRange(rangeRaw, nowMs = clock(), defaultRange = "30d").bind()
            StatsCacheKey(
                generation = generation,
                endpoint = StatsCacheEndpoint.Clients,
                serverId = scopeSupport.resolveServerId(serverId).bind(),
                scopedUserIds = scopeSupport.resolveScopedStatsUserIds(principal, userId).bind(),
                viewerId = null,
                period = range.label,
                metric = parseMetric(metricRaw).bind(),
                utcDay = scopeSupport.rollingWindowDay(range),
            )
        }

    suspend fun getTranscodeCausesStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        scopeRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, TranscodeCausesStats> =
        scopeSupport.executePlan(transcodeCausesStatsPlan(principal, rangeRaw, userId, metricRaw, scopeRaw, serverId))

    suspend fun getTranscodeCausesStatsEncoded(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        scopeRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, StatsHttpResponse<TranscodeCausesStats>> =
        scopeSupport.executePlanEncoded(transcodeCausesStatsPlan(principal, rangeRaw, userId, metricRaw, scopeRaw, serverId))

    private fun transcodeCausesStatsPlan(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String?,
        metricRaw: String?,
        scopeRaw: String?,
        serverId: String?,
    ): CachedStatsPlan<Unit, TranscodeCausesStats> =
        CachedStatsPlan(
            endpoint = "transcode_causes",
            range = rangeRaw ?: "30d",
            resolveKeyAndContext = { generation ->
                resolveTranscodeCausesCacheKey(principal, rangeRaw, userId, metricRaw, scopeRaw, serverId, generation).bind() to Unit
            },
            compute = { computeTranscodeCausesStats(principal, rangeRaw, userId, metricRaw, scopeRaw, serverId) },
        )

    private suspend fun resolveTranscodeCausesCacheKey(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String?,
        metricRaw: String?,
        scopeRaw: String?,
        serverId: String?,
        generation: Long,
    ): Either<MiruError, StatsCacheKey<TranscodeCausesStats>> =
        either {
            val range = parseStatsRange(rangeRaw, nowMs = clock(), defaultRange = "30d").bind()
            val scope =
                TranscodeCausesScope.parse(scopeRaw)
                    ?: raise(
                        MiruError.ValidationError(
                            "Invalid scope parameter",
                            mapOf("scope" to "Must be one of: video_transcode, all_conversions"),
                        ),
                    )
            StatsCacheKey(
                generation = generation,
                endpoint = StatsCacheEndpoint.TranscodeCauses,
                serverId = scopeSupport.resolveServerId(serverId).bind(),
                scopedUserIds = scopeSupport.resolveScopedStatsUserIds(principal, userId).bind(),
                viewerId = null,
                period = range.label,
                metric = parseMetric(metricRaw).bind(),
                utcDay = scopeSupport.rollingWindowDay(range),
                variant = scope.code,
            )
        }

    @Suppress("LongMethod")
    private suspend fun computeOverviewStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
        granularityRaw: String? = null,
        preloadedZone: ZoneId? = null,
    ): Either<MiruError, OverviewStats> =
        either {
            val nowMs = clock()
            val range = parseStatsRange(rangeRaw, nowMs = nowMs).bind()
            val metric = parseMetric(metricRaw).bind()
            val granularity = parseStatsGranularity(granularityRaw, range).bind()
            val isDaily = granularity == StatsGranularity.DAY
            val effectiveZone = preloadedZone ?: scopeSupport.resolveCallerTimeZone(principal, tzRaw).bind() ?: ZoneOffset.UTC
            val useLocalDailyBuckets = !isUtcZone(effectiveZone)
            val normalizedServerId = scopeSupport.resolveServerId(serverId).bind()
            val scopedUserIds = if (principal.isAdmin()) null else principal.linkedMediaUserIds
            val sortMetric = metric.toTopMediaSortMetric()
            val includeDailyMedia = isDaily && range.label in SHORT_DAILY_MEDIA_RANGES
            val includePerDayUsers = isDaily

            // Run overview DB reads on a single read-pool connection (consistent snapshot and avoids exhausting SQLite's read pool).
            transactionRunner
                .withReadTransaction("stats_overview") {
                    val allLinks =
                        if (normalizedServerId == null && authAccountRepository != null) {
                            authAccountRepository.findAllMediaUserLinks().bind()
                        } else {
                            emptyMap()
                        }
                    val canonicalUserIdFor: (String) -> String = { uid -> allLinks[uid] ?: uid }
                    val dailyPlayback =
                        analyticsQueryRepository
                            .aggregateDailyPlaybackStats(
                                serverId = normalizedServerId,
                                userIds = scopedUserIds,
                                fromMs = range.fromMs,
                                includePerDayUsers = includePerDayUsers,
                                includeDailyBuckets = !useLocalDailyBuckets,
                            ).bind()
                    val topMedia =
                        analyticsQueryRepository
                            .aggregateTopMediaStats(
                                serverId = normalizedServerId,
                                userIds = scopedUserIds,
                                fromMs = range.fromMs,
                                metric = sortMetric,
                                watchedThresholdPercent = watchedThresholdPercent,
                            ).bind()
                    val dailyMedia =
                        if (includeDailyMedia) {
                            loadDailyMediaAccumulator(
                                serverId = normalizedServerId,
                                userIds = scopedUserIds,
                                fromMs = range.fromMs,
                                nowMs = nowMs,
                                zone = effectiveZone,
                                canonicalUserIdFor = canonicalUserIdFor,
                            ).bind()
                        } else {
                            null
                        }
                    val localLongRangeBuckets =
                        if (!includeDailyMedia && useLocalDailyBuckets) {
                            if (includePerDayUsers) {
                                aggregateLocalDailyUserBuckets(
                                    analyticsQueryRepository = analyticsQueryRepository,
                                    serverId = normalizedServerId,
                                    userIds = scopedUserIds,
                                    fromMs = range.fromMs,
                                    toMs = null,
                                    zone = effectiveZone,
                                    nowMs = nowMs,
                                ).bind()
                            } else {
                                aggregateLocalDailyBuckets(
                                    analyticsQueryRepository = analyticsQueryRepository,
                                    serverId = normalizedServerId,
                                    userIds = scopedUserIds,
                                    fromMs = range.fromMs,
                                    toMs = null,
                                    zone = effectiveZone,
                                    nowMs = nowMs,
                                ).bind()
                            }
                        } else {
                            null
                        }
                    val effectiveDailyBuckets =
                        when {
                            !useLocalDailyBuckets -> dailyPlayback.dailyBuckets
                            dailyMedia != null -> dailyMedia.toDailyUserRollupBuckets(includePerDayUsers = true)
                            else -> localLongRangeBuckets ?: dailyPlayback.dailyBuckets
                        }

                    val rawActiveUserIds =
                        if (includePerDayUsers) {
                            effectiveDailyBuckets.mapNotNullTo(HashSet()) { it.userId }
                        } else {
                            analyticsQueryRepository
                                .listActiveUserIds(
                                    serverId = normalizedServerId,
                                    userIds = scopedUserIds,
                                    fromMs = range.fromMs,
                                ).bind()
                        }
                    val excludedAnonymousRawUserIds =
                        findExcludedAnonymousRawUserIds(
                            rawActiveUserIds = rawActiveUserIds,
                            allLinks = allLinks,
                        )
                    val realRawActiveUserIds =
                        if (excludedAnonymousRawUserIds.isEmpty()) {
                            rawActiveUserIds
                        } else {
                            rawActiveUserIds - excludedAnonymousRawUserIds
                        }
                    val activeUserCount = realRawActiveUserIds.mapTo(HashSet()) { canonicalUserIdFor(it) }.size
                    val usersById =
                        if (includePerDayUsers) {
                            ViewerIdentityResolver
                                .resolveOverviewViewerMap(
                                    userRepository = userRepository,
                                    authAccountRepository = authAccountRepository,
                                    rawUserIds = realRawActiveUserIds,
                                    serverId = normalizedServerId,
                                    preloadedLinks = allLinks,
                                ).bind()
                        } else {
                            emptyMap()
                        }
                    val decisionSummary =
                        summarizeDecisions(
                            decisions = dailyPlayback.decisions,
                            metric = metric,
                            completionExcludedPlays = dailyPlayback.completionExcludedPlays,
                        )

                    // Batch top-media and daily-media live target lookups into a single pass over media_items_cache.
                    val showLookups = LinkedHashSet<ShowTargetLookup>()
                    val movieLookups = LinkedHashSet<MovieTargetLookup>()
                    topMedia.topShows.forEach { showLookups += scopeSupport.showLookupFor(it, normalizedServerId) }
                    topMedia.topMovies.forEach { movieLookups += scopeSupport.movieLookupFor(it, normalizedServerId) }
                    val topDailyBuckets =
                        dailyMedia?.collectLiveTargetLookups(metric, normalizedServerId, showLookups, movieLookups).orEmpty()
                    val showTargets = scopeSupport.resolveLiveShowTargets(showLookups, scopeServerId = normalizedServerId)
                    val movieTargets = scopeSupport.resolveLiveMovieTargets(movieLookups, scopeServerId = normalizedServerId)
                    val resolvedTopMovies = scopeSupport.applyMovieTargets(topMedia.topMovies, movieTargets, normalizedServerId)
                    val resolvedTopShows = scopeSupport.applyShowTargets(topMedia.topShows, showTargets, normalizedServerId)
                    dailyMedia?.applyResolvedLiveTargets(topDailyBuckets, normalizedServerId, showTargets, movieTargets)

                    val availabilityKeys = HashSet<Pair<String?, String>>()
                    resolvedTopMovies.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
                    resolvedTopShows.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
                    dailyMedia?.collectAvailabilityKeys(metric, fallbackServerId = normalizedServerId, target = availabilityKeys)
                    val mediaAvailability = scopeSupport.resolveMediaAvailability(availabilityKeys)

                    val playsPerDay =
                        if (isDaily) {
                            buildDailyPlayStatsFromRollup(
                                dailyBuckets = effectiveDailyBuckets,
                                usersById = usersById,
                                metric = metric,
                                canonicalUserIdFor = canonicalUserIdFor,
                                dailyMedia = dailyMedia,
                                mediaAvailability = mediaAvailability,
                                fallbackServerId = normalizedServerId,
                                excludedRawUserIds = excludedAnonymousRawUserIds,
                            )
                        } else {
                            buildCoarsePlayStatsFromRollup(
                                dailyBuckets = effectiveDailyBuckets,
                                granularity = granularity,
                            )
                        }

                    val topChannels =
                        if (featurePolicy.isLiveTvEnabled) {
                            buildTopMediaDtos(topMedia.topChannels, emptyMap(), normalizedServerId)
                        } else {
                            emptyList()
                        }

                    OverviewStats(
                        range = range.label,
                        fromMs = range.fromMs,
                        timeZone = normalizedTimeZoneId(effectiveZone),
                        granularity = granularity.code,
                        totalPlays = decisionSummary.totalPlays,
                        totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                        activeUsers = activeUserCount,
                        playsPerDay = playsPerDay,
                        topMovies = buildTopMediaDtos(resolvedTopMovies, mediaAvailability, normalizedServerId),
                        topShows = buildTopMediaDtos(resolvedTopShows, mediaAvailability, normalizedServerId),
                        topChannels = topChannels,
                        decisionBreakdown = decisionSummary.decisionBreakdown,
                    )
                }.bind()
        }

    @Suppress("LongMethod")
    private suspend fun computeUserStats(
        principal: MiruPrincipal,
        userId: String,
        rangeRaw: String?,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
        granularityRaw: String? = null,
        preloadedZone: ZoneId? = null,
        preloadedViewer: app.hononeko.miru.service.ResolvedViewer? = null,
    ): Either<MiruError, UserStats> =
        either {
            val trimmedUserId = userId.trim()
            ensure(trimmedUserId.isNotEmpty()) {
                MiruError.ValidationError("Invalid user id", mapOf("id" to "Must not be blank"))
            }

            val normalizedServerId = scopeSupport.resolveServerId(serverId).bind()
            val resolved =
                preloadedViewer ?: run {
                    ViewerIdentityResolver.requireTargetViewerAccess(principal, trimmedUserId).bind()
                    ViewerIdentityResolver
                        .resolveViewer(
                            userRepository = userRepository,
                            authAccountRepository = authAccountRepository,
                            targetId = trimmedUserId,
                            serverId = normalizedServerId,
                        ).bind()
                }

            val range = parseStatsRange(rangeRaw, nowMs = clock()).bind()
            val metric = parseMetric(metricRaw).bind()
            val granularity = parseStatsGranularity(granularityRaw, range).bind()
            val isDaily = granularity == StatsGranularity.DAY
            val effectiveZone = preloadedZone ?: scopeSupport.resolveCallerTimeZone(principal, tzRaw).bind() ?: ZoneOffset.UTC
            val useLocalDailyBuckets = !isUtcZone(effectiveZone)
            val userBundle =
                fetchUserStatsBundle(
                    serverId = normalizedServerId,
                    targetMediaUserIds = resolved.targetMediaUserIds,
                    canonicalId = resolved.canonicalId,
                    range = range,
                    sortMetric = metric.toTopMediaSortMetric(),
                    zone = effectiveZone,
                    includeDailyMedia = isDaily && range.label in SHORT_DAILY_MEDIA_RANGES,
                ).bind()
            val dailyPlayback = userBundle.daily.bind()
            val dimensions = userBundle.dimensions.bind()
            val topMedia = userBundle.topMedia.bind()
            val mostRewatched = userBundle.rewatched.bind()
            val dailyMedia = userBundle.dailyMedia?.bind()
            val effectiveDailyBuckets =
                when {
                    !useLocalDailyBuckets -> dailyPlayback.dailyBuckets
                    dailyMedia != null -> dailyMedia.toDailyUserRollupBuckets(includePerDayUsers = false)
                    else -> userBundle.localDailyBuckets?.bind() ?: dailyPlayback.dailyBuckets
                }
            val sectionTitleResolver = userBundle.sectionTitleResolver

            val canonicalViewerRecord =
                resolved.primaryProfile
                    .copy(
                        id = resolved.canonicalId,
                        deactivatedAtMs = if (resolved.accountId != null) null else resolved.primaryProfile.deactivatedAtMs,
                    ).withShownName(resolved.primaryDisplayName)
            val decisionSummary =
                summarizeDecisions(
                    decisions = dailyPlayback.decisions,
                    metric = metric,
                    completionExcludedPlays = dailyPlayback.completionExcludedPlays,
                )
            val showLookups = LinkedHashSet<ShowTargetLookup>()
            val movieLookups = LinkedHashSet<MovieTargetLookup>()
            topMedia.topShows.forEach { showLookups += scopeSupport.showLookupFor(it, normalizedServerId) }
            topMedia.topMovies.forEach { movieLookups += scopeSupport.movieLookupFor(it, normalizedServerId) }
            mostRewatched.mapNotNullTo(movieLookups) { scopeSupport.rewatchedMovieLookupFor(it, normalizedServerId) }
            val topDailyBuckets =
                dailyMedia?.collectLiveTargetLookups(metric, normalizedServerId, showLookups, movieLookups).orEmpty()
            val showTargets = scopeSupport.resolveLiveShowTargets(showLookups, scopeServerId = normalizedServerId)
            val movieTargets = scopeSupport.resolveLiveMovieTargets(movieLookups, scopeServerId = normalizedServerId)
            val resolvedTopMovies = scopeSupport.applyMovieTargets(topMedia.topMovies, movieTargets, normalizedServerId)
            val resolvedTopShows = scopeSupport.applyShowTargets(topMedia.topShows, showTargets, normalizedServerId)
            val resolvedMostRewatched = scopeSupport.applyRewatchedMovieTargets(mostRewatched, movieTargets, normalizedServerId)
            dailyMedia?.applyResolvedLiveTargets(topDailyBuckets, normalizedServerId, showTargets, movieTargets)
            val availabilityKeys = HashSet<Pair<String?, String>>()
            resolvedTopMovies.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            resolvedTopShows.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            resolvedMostRewatched.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            dailyMedia?.collectAvailabilityKeys(metric, fallbackServerId = normalizedServerId, target = availabilityKeys)
            val mediaAvailability = scopeSupport.resolveMediaAvailability(availabilityKeys)

            val epochDays = effectiveDailyBuckets.mapTo(HashSet()) { it.utcDay }
            val longestStreak = computeLongestStreakFromEpochDays(epochDays)
            val maxDailyPlays = computeMaxDailyPlays(effectiveDailyBuckets)
            val playsPerDay =
                if (isDaily) {
                    buildDailyPlayStatsFromRollup(
                        dailyBuckets = effectiveDailyBuckets,
                        usersById = mapOf(resolved.canonicalId to canonicalViewerRecord),
                        metric = metric,
                        fixedCanonicalUserId = resolved.canonicalId,
                        dailyMedia = dailyMedia,
                        mediaAvailability = mediaAvailability,
                        fallbackServerId = normalizedServerId,
                    )
                } else {
                    buildCoarsePlayStatsFromRollup(
                        dailyBuckets = effectiveDailyBuckets,
                        granularity = granularity,
                    )
                }

            UserStats(
                userId = resolved.canonicalId,
                accountId = resolved.accountId,
                username = resolved.primaryProfile.username,
                displayName = resolved.primaryDisplayName,
                range = range.label,
                fromMs = range.fromMs,
                timeZone = normalizedTimeZoneId(effectiveZone),
                granularity = granularity.code,
                totalPlays = decisionSummary.totalPlays,
                totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                averageCompletionPercent = decisionSummary.averageCompletionPercent,
                completedPlays = decisionSummary.completedPlays,
                longestBingeStreakDays = longestStreak,
                maxDailyPlays = maxDailyPlays,
                playsPerDay = playsPerDay,
                topMovies = buildTopMediaDtos(resolvedTopMovies, mediaAvailability, normalizedServerId),
                topShows = buildTopMediaDtos(resolvedTopShows, mediaAvailability, normalizedServerId),
                topChannels =
                    if (featurePolicy.isLiveTvEnabled) {
                        buildTopMediaDtos(topMedia.topChannels, emptyMap(), normalizedServerId)
                    } else {
                        emptyList()
                    },
                mostRewatched = buildMostRewatchedDtos(resolvedMostRewatched, mediaAvailability, normalizedServerId),
                decisionBreakdown = decisionSummary.decisionBreakdown,
                topPlatforms =
                    buildTopPlatformsFromRollup(
                        platforms = dimensions.platforms,
                        totalPlays = decisionSummary.totalPlays,
                        totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                        metric = metric,
                    ),
                topPlayerPlatforms =
                    buildTopPlayerPlatformsFromRollup(
                        playerPlatforms = dimensions.playerPlatforms,
                        totalPlays = decisionSummary.totalPlays,
                        totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                        metric = metric,
                    ),
                libraryBreakdown =
                    buildLibraryBreakdownFromRollup(
                        libraries = dimensions.libraries,
                        totalPlays = decisionSummary.totalPlays,
                        totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                        metric = metric,
                        sectionTitleResolver = sectionTitleResolver,
                    ),
            )
        }

    private suspend fun computeHeatmapStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
    ): Either<MiruError, HeatmapStats> =
        either {
            val (rangeLabel, days) = parseHeatmapRange(rangeRaw).bind()
            val metric = parseMetric(metricRaw).bind()
            val effectiveZone = scopeSupport.resolveCallerTimeZone(principal, tzRaw).bind() ?: ZoneOffset.UTC
            val normalizedServerId = scopeSupport.resolveServerId(serverId).bind()
            val scopedUserIds = scopeSupport.resolveScopedStatsUserIds(principal, userId).bind()

            // Whole calendar days in effectiveZone up to and including today
            val todayLocal = Instant.ofEpochMilli(clock()).atZone(effectiveZone).toLocalDate()
            val firstLocalDate = todayLocal.minusDays((days - 1).toLong())
            val fromMs = firstLocalDate.atStartOfDay(effectiveZone).toInstant().toEpochMilli()
            val toMs = todayLocal.plusDays(1).atStartOfDay(effectiveZone).toInstant().toEpochMilli() - 1L

            val playMatrix = Array(days) { LongArray(HOURS_IN_DAY) }
            val durationMatrix = Array(days) { LongArray(HOURS_IN_DAY) }
            var totalPlays = 0L
            var totalWatchDurationSec = 0L

            if (isWholeHourZoneInWindow(effectiveZone, fromMs, toMs)) {
                val hourlyBuckets =
                    analyticsQueryRepository
                        .aggregatePlaysByUtcHour(
                            serverId = normalizedServerId,
                            userIds = scopedUserIds,
                            fromMs = fromMs,
                            toMs = toMs,
                        ).bind()
                for (bucket in hourlyBuckets) {
                    val zoned = Instant.ofEpochSecond(bucket.utcHour * SECONDS_PER_HOUR).atZone(effectiveZone)
                    val dayOffset = ChronoUnit.DAYS.between(firstLocalDate, zoned.toLocalDate())
                    if (dayOffset !in 0L until days) continue
                    val dayIdx = dayOffset.toInt()
                    val hourIdx = zoned.hour
                    playMatrix[dayIdx][hourIdx] += bucket.playCount
                    durationMatrix[dayIdx][hourIdx] += bucket.watchDurationSec
                    totalPlays += bucket.playCount
                    totalWatchDurationSec += bucket.watchDurationSec
                }
            } else {
                analyticsQueryRepository
                    .forEachHeatmapSample(
                        serverId = normalizedServerId,
                        userIds = scopedUserIds,
                        fromMs = fromMs,
                        toMs = toMs,
                    ) { stoppedAtMs, watchedSec ->
                        val zoned = Instant.ofEpochMilli(stoppedAtMs).atZone(effectiveZone)
                        val dayOffset = ChronoUnit.DAYS.between(firstLocalDate, zoned.toLocalDate())
                        if (dayOffset in 0L until days) {
                            val dayIdx = dayOffset.toInt()
                            val hourIdx = zoned.hour
                            playMatrix[dayIdx][hourIdx] += 1L
                            durationMatrix[dayIdx][hourIdx] += watchedSec.toLong()
                            totalPlays += 1L
                            totalWatchDurationSec += watchedSec.toLong()
                        }
                    }.bind()
            }

            val cells = ArrayList<HeatmapCell>(days * HOURS_IN_DAY)
            var maxCellPlays = 0L
            var maxCellWatchDurationSec = 0L
            var peakCell: HeatmapCell? = null

            for (day in 0 until days) {
                val localDate = firstLocalDate.plusDays(day.toLong())
                val date = localDate.toString()
                val dayOfWeek = localDate.dayOfWeek.value - 1
                for (hour in 0 until HOURS_IN_DAY) {
                    val cellPlays = playMatrix[day][hour]
                    val cellDuration = durationMatrix[day][hour]
                    val (cellFromMs, cellToMs) = localHourBoundsMs(localDate, hour, effectiveZone)
                    val cell =
                        HeatmapCell(
                            date = date,
                            dayOfWeek = dayOfWeek,
                            dayName = DAY_NAMES[dayOfWeek],
                            hour = hour,
                            playCount = cellPlays,
                            watchDurationSec = cellDuration,
                            fromMs = cellFromMs,
                            toMs = cellToMs,
                        )
                    cells += cell
                    if (cellPlays > maxCellPlays) {
                        maxCellPlays = cellPlays
                    }
                    if (cellDuration > maxCellWatchDurationSec) {
                        maxCellWatchDurationSec = cellDuration
                    }
                    if (isHigherHeatmapPeak(cell, peakCell, metric)) {
                        peakCell = cell
                    }
                }
            }

            HeatmapStats(
                range = rangeLabel,
                fromMs = fromMs,
                timeZone = normalizedTimeZoneId(effectiveZone),
                totalPlays = totalPlays,
                totalWatchDurationSec = totalWatchDurationSec,
                maxCellPlays = maxCellPlays,
                maxCellWatchDurationSec = maxCellWatchDurationSec,
                peakDate = peakCell?.date,
                peakDayName = peakCell?.dayName,
                peakHour = peakCell?.hour,
                cells = cells,
            )
        }

    private suspend fun computeClientStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, ClientStats> =
        either {
            val range = parseStatsRange(rangeRaw, nowMs = clock(), defaultRange = "30d").bind()
            val metric = parseMetric(metricRaw).bind()
            val normalizedServerId = scopeSupport.resolveServerId(serverId).bind()
            val scopedUserIds = scopeSupport.resolveScopedStatsUserIds(principal, userId).bind()
            val acc = ClientStatsAccumulator()

            analyticsQueryRepository
                .forEachClientStatsGroup(serverId = normalizedServerId, userIds = scopedUserIds, fromMs = range.fromMs) { group ->
                    acc.record(group)
                }.bind()

            ClientStats(
                range = range.label,
                fromMs = range.fromMs,
                totalPlays = acc.totalPlays,
                totalWatchDurationSec = acc.totalWatchDurationSec,
                transcodeOrRemuxPlays = acc.nonDirectTotalPlays,
                players = acc.buildPlayers(metric),
                platforms = acc.buildPlatforms(metric),
                videoCodecs = acc.buildVideoCodecs(metric),
                audioCodecs = acc.buildAudioCodecs(metric),
                transcodeReasons = acc.buildTranscodeReasons(metric),
            )
        }

    private suspend fun computeTranscodeCausesStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        scopeRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, TranscodeCausesStats> =
        either {
            val range = parseStatsRange(rangeRaw, nowMs = clock(), defaultRange = "30d").bind()
            val metric = parseMetric(metricRaw).bind()
            val scope =
                TranscodeCausesScope.parse(scopeRaw)
                    ?: raise(
                        MiruError.ValidationError(
                            "Invalid scope parameter",
                            mapOf("scope" to "Must be one of: video_transcode, all_conversions"),
                        ),
                    )
            val normalizedServerId = scopeSupport.resolveServerId(serverId).bind()
            val scopedUserIds = scopeSupport.resolveScopedStatsUserIds(principal, userId).bind()
            val acc = TranscodeCausesAccumulator(scope)

            transactionRunner
                .withReadTransaction("stats_transcode_causes") {
                    val totalPlays =
                        analyticsQueryRepository
                            .aggregateDailyPlaybackStats(
                                serverId = normalizedServerId,
                                userIds = scopedUserIds,
                                fromMs = range.fromMs,
                                includePerDayUsers = false,
                                includeDailyBuckets = false,
                            ).bind()
                            .decisions
                            .sumOf { it.playCount }
                    if (totalPlays > 0L) {
                        analyticsQueryRepository
                            .forEachTranscodeCauseStatsGroup(
                                serverId = normalizedServerId,
                                userIds = scopedUserIds,
                                fromMs = range.fromMs,
                                excludeDirectPlay = true,
                            ) { group ->
                                acc.record(group)
                            }.bind()
                    }
                    acc.setTotalPlays(totalPlays)
                }.bind()

            acc.buildResponse(
                rangeLabel = range.label,
                fromMs = range.fromMs,
                metric = metric,
            )
        }

    private suspend fun fetchUserStatsBundle(
        serverId: String?,
        targetMediaUserIds: Set<String>,
        canonicalId: String,
        range: StatsRange,
        sortMetric: TopMediaSortMetric,
        zone: ZoneId,
        includeDailyMedia: Boolean,
    ): Either<MiruError, UserStatsQueryResults> {
        val useLocalDailyBuckets = !isUtcZone(zone)
        val nowMs = clock()
        // Run user-stats queries on a single read-pool connection (atomic snapshot, avoids exhausting SQLite's read pool).
        return transactionRunner.withReadTransaction("stats_user_bundle") {
            val daily =
                analyticsQueryRepository.aggregateDailyPlaybackStats(
                    serverId = serverId,
                    userIds = targetMediaUserIds,
                    fromMs = range.fromMs,
                    includePerDayUsers = false,
                    includeDailyBuckets = !useLocalDailyBuckets,
                )
            val dimensions =
                analyticsQueryRepository.aggregateDailyDimensionStats(
                    serverId = serverId,
                    userIds = targetMediaUserIds,
                    fromMs = range.fromMs,
                    includeLibraries = true,
                    includeClients = false,
                    includePlayerPlatforms = true,
                )
            val topMedia =
                analyticsQueryRepository.aggregateTopMediaStats(
                    serverId = serverId,
                    userIds = targetMediaUserIds,
                    fromMs = range.fromMs,
                    metric = sortMetric,
                    watchedThresholdPercent = watchedThresholdPercent,
                )
            val rewatched =
                analyticsQueryRepository.aggregateMostRewatched(
                    serverId = serverId,
                    userIds = targetMediaUserIds,
                    fromMs = range.fromMs,
                    metric = sortMetric,
                    watchedThresholdPercent = watchedThresholdPercent,
                )
            val dailyMedia =
                if (includeDailyMedia) {
                    loadDailyMediaAccumulator(
                        serverId = serverId,
                        userIds = targetMediaUserIds,
                        fromMs = range.fromMs,
                        nowMs = nowMs,
                        zone = zone,
                        canonicalUserIdFor = { canonicalId },
                    )
                } else {
                    null
                }
            val localDailyBuckets =
                if (!includeDailyMedia && useLocalDailyBuckets) {
                    aggregateLocalDailyBuckets(
                        analyticsQueryRepository = analyticsQueryRepository,
                        serverId = serverId,
                        userIds = targetMediaUserIds,
                        fromMs = range.fromMs,
                        toMs = null,
                        zone = zone,
                        nowMs = nowMs,
                    )
                } else {
                    null
                }
            val sectionTitleResolver = scopeSupport.loadLibrarySectionTitleResolver(serverId)
            UserStatsQueryResults(
                daily = daily,
                dimensions = dimensions,
                topMedia = topMedia,
                rewatched = rewatched,
                dailyMedia = dailyMedia,
                localDailyBuckets = localDailyBuckets,
                sectionTitleResolver = sectionTitleResolver,
            )
        }
    }

    private suspend fun loadDailyMediaAccumulator(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        nowMs: Long,
        zone: ZoneId,
        canonicalUserIdFor: (String) -> String,
    ): Either<MiruError.PersistenceError, DailyMediaAccumulator> {
        val acc = DailyMediaAccumulator(canonicalUserIdFor, zone)
        val bucketWidthMs: Long? =
            when {
                fromMs == null || fromMs < 0L -> null
                isUtcZone(zone) -> DAILY_MEDIA_DAY_BUCKET_MS
                isWholeHourZoneForQuery(zone, fromMs, toMs = null, nowMs = nowMs) -> DAILY_MEDIA_HOUR_BUCKET_MS
                else -> null
            }
        val queryResult =
            if (bucketWidthMs != null) {
                analyticsQueryRepository.forEachDailyMediaBucket(
                    bucketWidthMs = bucketWidthMs,
                    serverId = serverId,
                    userIds = userIds,
                    fromMs = fromMs,
                ) { bucket -> acc.recordBucket(bucket) }
            } else {
                analyticsQueryRepository.forEachDailyMediaPlay(
                    serverId = serverId,
                    userIds = userIds,
                    fromMs = fromMs,
                ) { row -> acc.record(row) }
            }
        return queryResult.map { acc }
    }

    private fun isHigherHeatmapPeak(
        candidate: HeatmapCell,
        current: HeatmapCell?,
        metric: AnalyticsMetric,
    ): Boolean {
        if (candidate.playCount <= 0L) return false
        if (current == null) return true
        return when (metric) {
            AnalyticsMetric.PLAYS ->
                if (candidate.playCount != current.playCount) {
                    candidate.playCount > current.playCount
                } else {
                    candidate.watchDurationSec > current.watchDurationSec
                }
            AnalyticsMetric.DURATION ->
                if (candidate.watchDurationSec != current.watchDurationSec) {
                    candidate.watchDurationSec > current.watchDurationSec
                } else {
                    candidate.playCount > current.playCount
                }
        }
    }

    private suspend fun findExcludedAnonymousRawUserIds(
        rawActiveUserIds: Set<String>,
        allLinks: Map<String, String>,
    ): Set<String> {
        if (rawActiveUserIds.isEmpty()) return emptySet()
        val capLookup = capabilitiesForServer ?: return emptySet()
        val users = userRepository.findByIds(rawActiveUserIds).getOrNull() ?: return emptySet()
        val serverByUserId = users.associate { it.id to it.serverId }
        val identitySupportedByServer = HashMap<String, Boolean>()
        val excluded = HashSet<String>()
        for (rawId in rawActiveUserIds) {
            if (rawId in allLinks) continue
            val serverId = serverByUserId[rawId] ?: continue
            val supportsIdentity = identitySupportedByServer.getOrPut(serverId) { capLookup(serverId).supportsUserIdentity }
            if (!supportsIdentity) {
                excluded += rawId
            }
        }
        return excluded
    }
}
