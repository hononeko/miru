package app.hononeko.miru.analytics.service

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.analytics.cache.AnalyticsReadBulkhead
import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsCacheKey
import app.hononeko.miru.analytics.cache.StatsHttpResponse
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.analytics.persistence.WrappedSnapshotRepository
import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.DailyDimensionStatsRollup
import app.hononeko.miru.persistence.model.DailyPlaybackStatsRollup
import app.hononeko.miru.persistence.model.DailyUserRollupBucket
import app.hononeko.miru.persistence.model.PersonalMoviePlayRow
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaRankingStrategy
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.TopMediaStatsRollup
import app.hononeko.miru.persistence.model.TopMusicStatsRollup
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.ViewerIdentityResolver
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.time.ZoneId
import java.time.ZoneOffset

private const val MIN_WRAPPED_YEAR = 1970
private const val MAX_WRAPPED_YEAR = 2100

private data class WrappedStatsQueryResults(
    val daily: Either<MiruError.PersistenceError, DailyPlaybackStatsRollup>,
    val dimensions: Either<MiruError.PersistenceError, DailyDimensionStatsRollup>,
    val topMedia: Either<MiruError.PersistenceError, TopMediaStatsRollup>,
    val topMusic: Either<MiruError.PersistenceError, TopMusicStatsRollup>,
    val rewatched: Either<MiruError.PersistenceError, List<RewatchedMediaRollupCandidate>>,
    val personalMoviePlays: Either<MiruError.PersistenceError, List<PersonalMoviePlayRow>>?,
    val personalPatternPlays: Either<MiruError.PersistenceError, List<PersonalPatternPlayRow>>?,
    val localDailyBuckets: Either<MiruError.PersistenceError, List<DailyUserRollupBucket>>?,
)

@Suppress("LongParameterList")
class WrappedStatsService(
    private val analyticsQueryRepository: AnalyticsQueryRepository,
    private val userRepository: UserRepository,
    clock: () -> Long = System::currentTimeMillis,
    private val authAccountRepository: AuthAccountRepository? = null,
    statsCache: StatsResultCache? = null,
    private val libraryRepository: LibraryRepository? = null,
    private val watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
    private val userPreferencesRepository: UserPreferencesRepository? = null,
    wrappedSnapshotRepository: WrappedSnapshotRepository? = null,
    readBulkhead: AnalyticsReadBulkhead? = statsCache?.readBulkhead,
    analyticsTelemetry: AnalyticsQueryTelemetry? = statsCache?.analyticsTelemetry,
    mediaServerRepository: MediaServerRepository? = null,
    private val featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.ALL_ENABLED,
    private val wrappedPatternsService: WrappedPatternsService =
        WrappedPatternsService(
            analyticsQueryRepository = analyticsQueryRepository,
            wrappedSnapshotRepository = wrappedSnapshotRepository,
            authAccountRepository = authAccountRepository,
            userPreferencesRepository = userPreferencesRepository,
            libraryRepository = libraryRepository,
            clock = clock,
            watchedThresholdPercent = watchedThresholdPercent,
            readBulkhead = readBulkhead,
        ),
) {
    suspend fun refreshCurrentYearPatternSnapshots(): Either<MiruError, String> =
        wrappedPatternsService.refreshCurrentYearSnapshots()
    private val scopeSupport =
        AnalyticsScopeSupport(
            userRepository = userRepository,
            authAccountRepository = authAccountRepository,
            statsCache = statsCache,
            libraryRepository = libraryRepository,
            clock = clock,
            readBulkhead = readBulkhead,
            analyticsTelemetry = analyticsTelemetry,
            mediaServerRepository = mediaServerRepository,
        )

    @Suppress("LongParameterList")
    suspend fun getWrappedStats(
        principal: MiruPrincipal,
        yearRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
    ): Either<MiruError, WrappedStats> =
        scopeSupport.cachedStats(
            endpoint = "wrapped",
            range = "year",
            compute = { computeWrappedStats(principal, yearRaw, userId, metricRaw, serverId, tzRaw) },
        ) { generation ->
            resolveWrappedCacheKey(principal, yearRaw, userId, metricRaw, serverId, tzRaw, generation).bind()
        }

    @Suppress("LongParameterList")
    suspend fun getWrappedStatsEncoded(
        principal: MiruPrincipal,
        yearRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
    ): Either<MiruError, StatsHttpResponse<WrappedStats>> =
        scopeSupport.cachedStatsEncoded(
            endpoint = "wrapped",
            range = "year",
            compute = { computeWrappedStats(principal, yearRaw, userId, metricRaw, serverId, tzRaw) },
        ) { generation ->
            resolveWrappedCacheKey(principal, yearRaw, userId, metricRaw, serverId, tzRaw, generation).bind()
        }

    @Suppress("LongParameterList")
    private suspend fun resolveWrappedCacheKey(
        principal: MiruPrincipal,
        yearRaw: String?,
        userId: String?,
        metricRaw: String?,
        serverId: String?,
        tzRaw: String?,
        generation: Long,
    ): Either<MiruError, StatsCacheKey<WrappedStats>> =
        either {
            val year =
                yearRaw?.trim()?.toIntOrNull()?.takeIf { it in MIN_WRAPPED_YEAR..MAX_WRAPPED_YEAR }
                    ?: raise(MiruError.ValidationError("Invalid wrapped year"))
            val normalizedServerId = scopeSupport.resolveServerId(serverId).bind()
            val viewerId = userId?.trim()?.takeIf { it.isNotEmpty() }
            val resolvedViewer =
                if (viewerId != null) {
                    scopeSupport.resolveViewer(principal, viewerId, normalizedServerId).bind()
                } else {
                    null
                }
            val timeZone =
                resolveWrappedTimeZone(
                    principal = principal,
                    tzRaw = tzRaw,
                    viewerId = viewerId,
                    resolvedViewerAccountId = resolvedViewer?.accountId,
                ).bind()
            StatsCacheKey(
                generation = generation,
                endpoint = StatsCacheEndpoint.Wrapped,
                serverId = normalizedServerId,
                scopedUserIds = resolvedViewer?.targetMediaUserIds ?: principal.scopedMediaUserIds(),
                viewerId = viewerId,
                period = year.toString(),
                metric = parseMetric(metricRaw).bind(),
                utcDay = null,
                timeZoneId = timeZone?.id,
            )
        }

    @Suppress("LongParameterList", "LongMethod")
    private suspend fun computeWrappedStats(
        principal: MiruPrincipal,
        yearRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
    ): Either<MiruError, WrappedStats> =
        either {
            val year =
                yearRaw?.trim()?.toIntOrNull()?.takeIf { it in MIN_WRAPPED_YEAR..MAX_WRAPPED_YEAR }
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Invalid wrapped year",
                            fieldErrors = mapOf("year" to "Must be a valid year between $MIN_WRAPPED_YEAR and $MAX_WRAPPED_YEAR"),
                        ),
                    )
            val metric = parseMetric(metricRaw).bind()
            val normalizedServerId = scopeSupport.resolveServerId(serverId).bind()
            val trimmedUserId = userId?.trim()?.takeIf { it.isNotEmpty() }
            val resolvedViewer =
                if (trimmedUserId != null) {
                    ViewerIdentityResolver.requireTargetViewerAccess(principal, trimmedUserId).bind()
                    ViewerIdentityResolver
                        .resolveViewer(
                            userRepository = userRepository,
                            authAccountRepository = authAccountRepository,
                            targetId = trimmedUserId,
                            serverId = normalizedServerId,
                        ).bind()
                } else {
                    null
                }
            val timeZone =
                resolveWrappedTimeZone(
                    principal = principal,
                    tzRaw = tzRaw,
                    viewerId = trimmedUserId,
                    resolvedViewerAccountId = resolvedViewer?.accountId,
                ).bind()
            val scopedUserIds =
                when {
                    resolvedViewer != null -> resolvedViewer.targetMediaUserIds
                    principal.isAdmin() -> null
                    else -> principal.linkedMediaUserIds
                }

            val effectiveZone = timeZone ?: ZoneOffset.UTC
            val useLocalCalendar = !isUtcZone(effectiveZone)
            val (fromMs, toMs) = localYearBoundsMs(year, effectiveZone)
            val wrappedBundle =
                fetchWrappedStatsBundle(
                    serverId = normalizedServerId,
                    userIds = scopedUserIds,
                    fromMs = fromMs,
                    toMs = toMs,
                    sortMetric = metric.toTopMediaSortMetric(),
                    includeLocalStreakPlays = useLocalCalendar,
                    localCalendarZone = effectiveZone.takeIf { useLocalCalendar },
                )
            val dailyPlayback = wrappedBundle.daily.bind()
            val dimensions = wrappedBundle.dimensions.bind()
            val topMedia = wrappedBundle.topMedia.bind()
            val topMusic = wrappedBundle.topMusic.bind()
            val mostRewatched = wrappedBundle.rewatched.bind()
            val personalMoviePlays = wrappedBundle.personalMoviePlays?.bind()
            val personalPatternPlays = wrappedBundle.personalPatternPlays?.bind()
            val effectiveDailyBuckets =
                when {
                    !useLocalCalendar -> dailyPlayback.dailyBuckets
                    personalPatternPlays != null -> {
                        val scopedPlays =
                            if (normalizedServerId != null) {
                                personalPatternPlays.filter { it.serverId == normalizedServerId }
                            } else {
                                personalPatternPlays
                            }
                        buildLocalDailyBucketsFromPatternPlays(scopedPlays, effectiveZone)
                    }
                    else -> wrappedBundle.localDailyBuckets?.bind() ?: dailyPlayback.dailyBuckets
                }

            val highlightsResult =
                if (scopedUserIds != null && !personalMoviePlays.isNullOrEmpty()) {
                    val candidateBuckets = WrappedHighlightsCalculator.candidateImportDayBuckets(personalMoviePlays)
                    val bulkDays =
                        if (candidateBuckets.isNotEmpty()) {
                            analyticsQueryRepository.findBulkImportedMovieDays(candidateBuckets).bind()
                        } else {
                            emptySet()
                        }
                    WrappedHighlightsCalculator.compute(
                        plays = personalMoviePlays,
                        bulkImportedDays = bulkDays,
                        topMoviesRankingMode = topMedia.topMoviesRankingMode,
                        timeZone = timeZone,
                        watchedThresholdPercent = watchedThresholdPercent,
                    )
                } else {
                    null
                }

            val storedPatterns =
                if (scopedUserIds != null && normalizedServerId == null) {
                    val resolvedAccountId = resolvedViewer?.accountId ?: if (!principal.isAdmin()) principal.accountId else null
                    val scopeKey = resolveViewerScopeKey(resolvedAccountId, scopedUserIds)
                    wrappedPatternsService
                        .getOrComputePatterns(
                            viewerScopeKey = scopeKey,
                            userIds = scopedUserIds,
                            year = year,
                            timeZone = timeZone,
                            dailyBuckets = effectiveDailyBuckets,
                        ).bind()
                } else {
                    null
                }

            val resolvedTopMovies = scopeSupport.resolveTopMovieCandidates(topMedia.topMovies, scopeServerId = normalizedServerId)
            val resolvedTopShows = scopeSupport.resolveTopShowCandidates(topMedia.topShows, scopeServerId = normalizedServerId)
            val resolvedTopTracks = scopeSupport.resolveTopTrackCandidates(topMusic.topTracks, scopeServerId = normalizedServerId)
            val resolvedMostRewatched = scopeSupport.resolveRewatchedMovieCandidates(mostRewatched, scopeServerId = normalizedServerId)
            val resolvedHighlights = scopeSupport.resolveHighlightsMovieTargets(highlightsResult, scopeServerId = normalizedServerId)
            val resolvedPatterns =
                storedPatterns?.let {
                    resolveStoredPatternTargets(it, libraryRepository, scopeServerId = normalizedServerId)
                }

            val decisionSummary = summarizeDecisions(dailyPlayback.decisions, metric, dailyPlayback.completionExcludedPlays)
            val calendar = summarizeWrappedCalendar(effectiveDailyBuckets, metric)
            val availabilityKeys =
                collectAvailabilityKeys(
                    topMovies = resolvedTopMovies,
                    topShows = resolvedTopShows,
                    topTracks = resolvedTopTracks,
                    mostRewatched = resolvedMostRewatched,
                    highlights = resolvedHighlights,
                    patterns = resolvedPatterns,
                    normalizedServerId = normalizedServerId,
                )
            val mediaAvailability = scopeSupport.resolveMediaAvailability(availabilityKeys)
            val patternDtos =
                resolvedPatterns
                    ?.map { it.pattern.toDto(mediaAvailability, it.resolvedTarget) }
                    ?.takeIf { it.isNotEmpty() }

            val includeViewerCounts = scopedUserIds == null && principal.isAdmin()
            WrappedStats(
                year = year,
                userId = resolvedViewer?.canonicalId,
                accountId = resolvedViewer?.accountId,
                username = resolvedViewer?.primaryProfile?.username,
                displayName = resolvedViewer?.primaryDisplayName,
                totalPlays = decisionSummary.totalPlays,
                totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                completedPlays = decisionSummary.completedPlays,
                averageCompletionPercent = decisionSummary.averageCompletionPercent,
                longestBingeStreakDays = calendar.longestBingeStreakDays,
                activeDaysCount = calendar.activeDaysCount,
                uniqueMoviesCount = topMedia.uniqueMoviesCount,
                uniqueShowsCount = topMedia.uniqueShowsCount,
                uniqueTracksCount = topMusic.uniqueTracksCount,
                totalMusicPlays = topMusic.totalPlays,
                totalListenDurationSec = topMusic.totalListenDurationSec,
                peakMonth = calendar.peakMonth,
                peakDayOfWeek = calendar.peakDayOfWeek,
                topMovies = buildTopMediaDtos(resolvedTopMovies, mediaAvailability, normalizedServerId, includeViewerCounts),
                topShows = buildTopMediaDtos(resolvedTopShows, mediaAvailability, normalizedServerId, includeViewerCounts),
                topTracks = buildTopTrackDtos(resolvedTopTracks, mediaAvailability, normalizedServerId, includeViewerCounts),
                mostRewatched = buildMostRewatchedDtos(resolvedMostRewatched, mediaAvailability, normalizedServerId, includeViewerCounts),
                topPlatforms =
                    buildTopPlatformsFromRollup(
                        platforms = dimensions.platforms,
                        totalPlays = decisionSummary.totalPlays,
                        totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                        metric = metric,
                    ),
                topClients =
                    buildTopClientsFromRollup(
                        clients = dimensions.clients,
                        totalPlays = decisionSummary.totalPlays,
                        totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                        metric = metric,
                    ),
                decisionBreakdown = decisionSummary.decisionBreakdown,
                playsByMonth = calendar.playsByMonth,
                topMoviesRankingMode = topMedia.topMoviesRankingMode?.code,
                highlights = resolvedHighlights?.toDto(mediaAvailability, normalizedServerId),
                patterns = patternDtos,
                timeZone = normalizedTimeZoneId(effectiveZone),
            )
        }

    @Suppress("LongParameterList")
    private suspend fun fetchWrappedStatsBundle(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long,
        toMs: Long,
        sortMetric: TopMediaSortMetric,
        includeLocalStreakPlays: Boolean,
        localCalendarZone: ZoneId?,
    ): WrappedStatsQueryResults =
        coroutineScope {
            val dailyDeferred =
                async {
                    analyticsQueryRepository.aggregateDailyPlaybackStats(
                        serverId = serverId,
                        userIds = userIds,
                        fromMs = fromMs,
                        toMs = toMs,
                        includePerDayUsers = false,
                    )
                }
            val dimDeferred =
                async {
                    analyticsQueryRepository.aggregateDailyDimensionStats(
                        serverId = serverId,
                        userIds = userIds,
                        fromMs = fromMs,
                        toMs = toMs,
                        includeLibraries = false,
                        includeClients = true,
                    )
                }
            val topDeferred =
                async {
                    analyticsQueryRepository.aggregateTopMediaStats(
                        serverId = serverId,
                        userIds = userIds,
                        fromMs = fromMs,
                        toMs = toMs,
                        metric = sortMetric,
                        movieMetric = TopMediaSortMetric.PLAYS,
                        showMetric = sortMetric,
                        rankingStrategy = TopMediaRankingStrategy.WRAPPED,
                        watchedThresholdPercent = watchedThresholdPercent,
                    )
                }
            val topMusicDeferred =
                if (featurePolicy.isMusicEnabled) {
                    async {
                        analyticsQueryRepository.aggregateTopMusicStats(
                            serverId = serverId,
                            userIds = userIds,
                            fromMs = fromMs,
                            toMs = toMs,
                            metric = sortMetric,
                        )
                    }
                } else {
                    null
                }
            val rewatchDeferred =
                async {
                    analyticsQueryRepository.aggregateMostRewatched(
                        serverId = serverId,
                        userIds = userIds,
                        fromMs = fromMs,
                        toMs = toMs,
                        metric = TopMediaSortMetric.PLAYS,
                        watchedThresholdPercent = watchedThresholdPercent,
                    )
                }
            val personalMoviePlaysDeferred =
                if (!userIds.isNullOrEmpty()) {
                    async {
                        analyticsQueryRepository.listPersonalMoviePlaysForHighlights(
                            serverId = serverId,
                            userIds = userIds,
                            fromMs = fromMs,
                            toMs = toMs,
                        )
                    }
                } else {
                    null
                }
            val willFetchPersonalPatternPlays = includeLocalStreakPlays && !userIds.isNullOrEmpty()
            val personalPatternPlaysDeferred =
                if (willFetchPersonalPatternPlays) {
                    async {
                        analyticsQueryRepository.listPersonalPlaysForPatterns(
                            userIds = userIds,
                            fromMs = fromMs,
                            toMs = toMs,
                        )
                    }
                } else {
                    null
                }
            val localDailyBucketsDeferred =
                if (localCalendarZone != null && !willFetchPersonalPatternPlays) {
                    async {
                        aggregateLocalDailyBuckets(
                            analyticsQueryRepository = analyticsQueryRepository,
                            serverId = serverId,
                            userIds = userIds,
                            fromMs = fromMs,
                            toMs = toMs,
                            zone = localCalendarZone,
                        )
                    }
                } else {
                    null
                }
            WrappedStatsQueryResults(
                daily = dailyDeferred.await(),
                dimensions = dimDeferred.await(),
                topMedia = topDeferred.await(),
                topMusic = topMusicDeferred?.await() ?: Either.Right(TopMusicStatsRollup.EMPTY),
                rewatched = rewatchDeferred.await(),
                personalMoviePlays = personalMoviePlaysDeferred?.await(),
                personalPatternPlays = personalPatternPlaysDeferred?.await(),
                localDailyBuckets = localDailyBucketsDeferred?.await(),
            )
        }

    private fun buildLocalDailyBucketsFromPatternPlays(
        plays: List<PersonalPatternPlayRow>,
        zone: ZoneId,
    ): List<DailyUserRollupBucket> {
        if (plays.isEmpty()) return emptyList()
        val byDay = HashMap<Long, CountDuration>()
        for (play in plays) {
            val epochDay = localEpochDay(play.stoppedAtMs, zone)
            byDay.getOrPut(epochDay) { CountDuration() }.add(play.watchedDurationSec.toLong())
        }
        return byDay.entries.map { (epochDay, totals) ->
            DailyUserRollupBucket(
                utcDay = epochDay,
                userId = null,
                playCount = totals.playCount,
                watchDurationSec = totals.watchDurationSec,
            )
        }
    }

    private fun collectAvailabilityKeys(
        topMovies: List<app.hononeko.miru.persistence.model.TopMediaRollupCandidate>,
        topShows: List<app.hononeko.miru.persistence.model.TopMediaRollupCandidate>,
        topTracks: List<app.hononeko.miru.persistence.model.TopTrackRollupCandidate>,
        mostRewatched: List<app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate>,
        highlights: WrappedHighlightsResult?,
        patterns: List<ResolvedStoredWrappedPattern>?,
        normalizedServerId: String?,
    ): Set<Pair<String?, String>> {
        val keys = HashSet<Pair<String?, String>>()
        topMovies.forEach { keys += (it.serverId ?: normalizedServerId) to it.ratingKey }
        topShows.forEach { keys += (it.serverId ?: normalizedServerId) to it.ratingKey }
        topTracks.forEach { keys += (it.serverId ?: normalizedServerId) to it.ratingKey }
        mostRewatched.forEach { keys += (it.serverId ?: normalizedServerId) to it.ratingKey }
        highlights?.referencedMediaKeys(normalizedServerId)?.forEach { keys += it }
        patterns?.forEach { resolved ->
            resolved.pattern.mediaRef?.let { ref ->
                keys += (ref.serverId.ifBlank { null }) to ref.ratingKey
            }
        }
        return keys
    }

    private suspend fun resolveWrappedTimeZone(
        principal: MiruPrincipal,
        tzRaw: String?,
        viewerId: String?,
        resolvedViewerAccountId: String? = null,
    ): Either<MiruError, ZoneId?> =
        either {
            val explicit = parseTimeZone(tzRaw).bind()
            if (explicit != null) return@either explicit

            val canUseCallerPreference =
                when {
                    viewerId == null -> true
                    resolvedViewerAccountId != null -> resolvedViewerAccountId == principal.accountId
                    else -> viewerId == principal.accountId || viewerId in principal.linkedMediaUserIds
                }
            if (!canUseCallerPreference) {
                return@either null
            }

            val repo = userPreferencesRepository ?: return@either null
            val storedTz =
                repo
                    .findByAccountId(principal.accountId)
                    .bind()
                    ?.timeZone
            parseStoredIanaTimeZone(storedTz)
        }
}
