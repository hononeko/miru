package app.hononeko.miru.analytics.service

import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsCacheKey
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.http.ClientStatsResponse
import app.hononeko.miru.analytics.http.HeatmapCellDto
import app.hononeko.miru.analytics.http.HeatmapStatsResponse
import app.hononeko.miru.analytics.http.OverviewStatsResponse
import app.hononeko.miru.analytics.http.UserStatsResponse
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.DailyDimensionStatsRollup
import app.hononeko.miru.persistence.model.DailyPlaybackStatsRollup
import app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.TopMediaStatsRollup
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.ViewerIdentityResolver
import app.hononeko.miru.service.ViewerIdentityResolver.withShownName
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.time.LocalDate

private const val HOURS_IN_DAY = 24
private val DAY_NAMES = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

private data class UserStatsQueryResults(
    val daily: Either<MiruError.PersistenceError, DailyPlaybackStatsRollup>,
    val dimensions: Either<MiruError.PersistenceError, DailyDimensionStatsRollup>,
    val topMedia: Either<MiruError.PersistenceError, TopMediaStatsRollup>,
    val rewatched: Either<MiruError.PersistenceError, List<RewatchedMediaRollupCandidate>>,
    val dailyMedia: Either<MiruError.PersistenceError, DailyMediaAccumulator>?,
    val sectionTitleResolver: (String, String) -> String?,
)

class StatsOverviewService(
    private val analyticsQueryRepository: AnalyticsQueryRepository,
    private val userRepository: UserRepository,
    private val clock: () -> Long = System::currentTimeMillis,
    private val authAccountRepository: AuthAccountRepository? = null,
    statsCache: StatsResultCache? = null,
    libraryRepository: LibraryRepository? = null,
    private val watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
) {
    private val scopeSupport =
        AnalyticsScopeSupport(
            userRepository = userRepository,
            authAccountRepository = authAccountRepository,
            statsCache = statsCache,
            libraryRepository = libraryRepository,
            clock = clock,
        )

    suspend fun getOverviewStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        metricRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, OverviewStatsResponse> =
        scopeSupport.cachedStats(compute = { computeOverviewStats(principal, rangeRaw, metricRaw, serverId) }) { generation ->
            val range = parseStatsRange(rangeRaw, nowMs = clock()).bind()
            StatsCacheKey(
                generation = generation,
                endpoint = StatsCacheEndpoint.Overview,
                serverId = normalizeOptionalId(serverId),
                scopedUserIds = principal.scopedMediaUserIds(),
                viewerId = null,
                period = range.label,
                metric = parseMetric(metricRaw).bind(),
                utcDay = scopeSupport.rollingWindowDay(range),
            )
        }

    suspend fun getUserStats(
        principal: MiruPrincipal,
        userId: String,
        rangeRaw: String?,
        metricRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, UserStatsResponse> =
        scopeSupport.cachedStats(compute = { computeUserStats(principal, userId, rangeRaw, metricRaw, serverId) }) { generation ->
            val viewerId = userId.trim().takeIf { it.isNotEmpty() } ?: raise(MiruError.ValidationError("Invalid user id"))
            val normalizedServerId = normalizeOptionalId(serverId)
            val range = parseStatsRange(rangeRaw, nowMs = clock()).bind()
            StatsCacheKey(
                generation = generation,
                endpoint = StatsCacheEndpoint.User,
                serverId = normalizedServerId,
                scopedUserIds = scopeSupport.resolveViewerScope(principal, viewerId, normalizedServerId).bind(),
                viewerId = viewerId,
                period = range.label,
                metric = parseMetric(metricRaw).bind(),
                utcDay = scopeSupport.rollingWindowDay(range),
            )
        }

    suspend fun getHeatmapStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, HeatmapStatsResponse> =
        scopeSupport.cachedStats(compute = { computeHeatmapStats(principal, rangeRaw, userId, metricRaw, serverId) }) { generation ->
            StatsCacheKey(
                generation = generation,
                endpoint = StatsCacheEndpoint.Heatmap,
                serverId = normalizeOptionalId(serverId),
                scopedUserIds = scopeSupport.resolveScopedStatsUserIds(principal, userId).bind(),
                viewerId = null,
                period = parseHeatmapRange(rangeRaw).bind().first,
                metric = parseMetric(metricRaw).bind(),
                // The grid is whole UTC days up to today
                utcDay = utcEpochDay(clock()),
            )
        }

    suspend fun getClientStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, ClientStatsResponse> =
        scopeSupport.cachedStats(compute = { computeClientStats(principal, rangeRaw, userId, metricRaw, serverId) }) { generation ->
            val range = parseStatsRange(rangeRaw, nowMs = clock(), defaultRange = "30d").bind()
            StatsCacheKey(
                generation = generation,
                endpoint = StatsCacheEndpoint.Clients,
                serverId = normalizeOptionalId(serverId),
                scopedUserIds = scopeSupport.resolveScopedStatsUserIds(principal, userId).bind(),
                viewerId = null,
                period = range.label,
                metric = parseMetric(metricRaw).bind(),
                utcDay = scopeSupport.rollingWindowDay(range),
            )
        }

    private suspend fun computeOverviewStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        metricRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, OverviewStatsResponse> =
        either {
            val range = parseStatsRange(rangeRaw, nowMs = clock()).bind()
            val metric = parseMetric(metricRaw).bind()
            val normalizedServerId = normalizeOptionalId(serverId)
            val scopedUserIds = if (principal.isAdmin()) null else principal.linkedMediaUserIds
            val allLinks =
                if (normalizedServerId == null && authAccountRepository != null) {
                    authAccountRepository.findAllMediaUserLinks().bind()
                } else {
                    emptyMap()
                }
            val canonicalUserIdFor: (String) -> String = { uid -> allLinks[uid] ?: uid }
            val sortMetric = metric.toTopMediaSortMetric()

            val (dailyPlaybackResult, topMediaResult, dailyMediaResult) =
                coroutineScope {
                    val dailyDeferred =
                        async {
                            analyticsQueryRepository.aggregateDailyPlaybackStats(
                                serverId = normalizedServerId,
                                userIds = scopedUserIds,
                                fromMs = range.fromMs,
                                includePerDayUsers = true,
                            )
                        }
                    val topDeferred =
                        async {
                            analyticsQueryRepository.aggregateTopMediaStats(
                                serverId = normalizedServerId,
                                userIds = scopedUserIds,
                                fromMs = range.fromMs,
                                metric = sortMetric,
                                watchedThresholdPercent = watchedThresholdPercent,
                            )
                        }
                    val dailyMediaDeferred =
                        if (range.label in SHORT_DAILY_MEDIA_RANGES) {
                            async {
                                val acc = DailyMediaAccumulator(canonicalUserIdFor)
                                analyticsQueryRepository
                                    .forEachDailyMediaPlay(
                                        serverId = normalizedServerId,
                                        userIds = scopedUserIds,
                                        fromMs = range.fromMs,
                                    ) { row -> acc.record(row) }
                                    .map { acc }
                            }
                        } else {
                            null
                        }
                    Triple(dailyDeferred.await(), topDeferred.await(), dailyMediaDeferred?.await())
                }
            val dailyPlayback = dailyPlaybackResult.bind()
            val topMedia = topMediaResult.bind()
            val dailyMedia = dailyMediaResult?.bind()

            val rawActiveUserIds = dailyPlayback.dailyBuckets.mapNotNullTo(HashSet()) { it.userId }
            val activeUserCount = rawActiveUserIds.mapTo(HashSet()) { canonicalUserIdFor(it) }.size
            val usersById =
                ViewerIdentityResolver
                    .resolveOverviewViewerMap(
                        userRepository = userRepository,
                        authAccountRepository = authAccountRepository,
                        rawUserIds = rawActiveUserIds,
                        serverId = normalizedServerId,
                        preloadedLinks = allLinks,
                    ).bind()
            val decisionSummary = summarizeDecisions(dailyPlayback.decisions, metric)
            val availabilityKeys = HashSet<Pair<String?, String>>()
            topMedia.topMovies.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            topMedia.topShows.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            dailyMedia?.collectAvailabilityKeys(metric, fallbackServerId = normalizedServerId, target = availabilityKeys)
            val mediaAvailability = scopeSupport.resolveMediaAvailability(availabilityKeys)

            val playsPerDay =
                buildDailyPlayStatsFromRollup(
                    dailyBuckets = dailyPlayback.dailyBuckets,
                    usersById = usersById,
                    metric = metric,
                    canonicalUserIdFor = canonicalUserIdFor,
                    dailyMedia = dailyMedia,
                    mediaAvailability = mediaAvailability,
                    fallbackServerId = normalizedServerId,
                )

            OverviewStatsResponse(
                range = range.label,
                fromMs = range.fromMs,
                totalPlays = decisionSummary.totalPlays,
                totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                activeUsers = activeUserCount,
                playsPerDay = playsPerDay,
                topMovies = buildTopMediaDtos(topMedia.topMovies, mediaAvailability, normalizedServerId),
                topShows = buildTopMediaDtos(topMedia.topShows, mediaAvailability, normalizedServerId),
                decisionBreakdown = decisionSummary.decisionBreakdown,
            )
        }

    private suspend fun computeUserStats(
        principal: MiruPrincipal,
        userId: String,
        rangeRaw: String?,
        metricRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, UserStatsResponse> =
        either {
            val trimmedUserId = userId.trim()
            ensure(trimmedUserId.isNotEmpty()) {
                MiruError.ValidationError("Invalid user id", mapOf("id" to "Must not be blank"))
            }

            ViewerIdentityResolver.requireTargetViewerAccess(principal, trimmedUserId).bind()
            val normalizedServerId = normalizeOptionalId(serverId)
            val resolved =
                ViewerIdentityResolver
                    .resolveViewer(
                        userRepository = userRepository,
                        authAccountRepository = authAccountRepository,
                        targetId = trimmedUserId,
                        serverId = normalizedServerId,
                    ).bind()

            val range = parseStatsRange(rangeRaw, nowMs = clock()).bind()
            val metric = parseMetric(metricRaw).bind()
            val userBundle =
                fetchUserStatsBundle(
                    serverId = normalizedServerId,
                    targetMediaUserIds = resolved.targetMediaUserIds,
                    canonicalId = resolved.canonicalId,
                    range = range,
                    sortMetric = metric.toTopMediaSortMetric(),
                )
            val dailyPlayback = userBundle.daily.bind()
            val dimensions = userBundle.dimensions.bind()
            val topMedia = userBundle.topMedia.bind()
            val mostRewatched = userBundle.rewatched.bind()
            val dailyMedia = userBundle.dailyMedia?.bind()
            val sectionTitleResolver = userBundle.sectionTitleResolver

            val canonicalViewerRecord =
                resolved.primaryProfile
                    .copy(
                        id = resolved.canonicalId,
                        deactivatedAtMs = if (resolved.accountId != null) null else resolved.primaryProfile.deactivatedAtMs,
                    ).withShownName(resolved.primaryDisplayName)
            val decisionSummary = summarizeDecisions(dailyPlayback.decisions, metric)
            val availabilityKeys = HashSet<Pair<String?, String>>()
            topMedia.topMovies.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            topMedia.topShows.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            mostRewatched.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            dailyMedia?.collectAvailabilityKeys(metric, fallbackServerId = normalizedServerId, target = availabilityKeys)
            val mediaAvailability = scopeSupport.resolveMediaAvailability(availabilityKeys)

            val playsPerDay =
                buildDailyPlayStatsFromRollup(
                    dailyBuckets = dailyPlayback.dailyBuckets,
                    usersById = mapOf(resolved.canonicalId to canonicalViewerRecord),
                    metric = metric,
                    fixedCanonicalUserId = resolved.canonicalId,
                    dailyMedia = dailyMedia,
                    mediaAvailability = mediaAvailability,
                    fallbackServerId = normalizedServerId,
                )
            val epochDays = dailyPlayback.dailyBuckets.mapTo(HashSet()) { it.utcDay }
            val longestStreak = computeLongestStreakFromEpochDays(epochDays)
            val maxDailyPlays = playsPerDay.maxOfOrNull { it.playCount.toInt() } ?: 0

            UserStatsResponse(
                userId = resolved.canonicalId,
                accountId = resolved.accountId,
                username = resolved.primaryProfile.username,
                displayName = resolved.primaryDisplayName,
                range = range.label,
                fromMs = range.fromMs,
                totalPlays = decisionSummary.totalPlays,
                totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                averageCompletionPercent = decisionSummary.averageCompletionPercent,
                completedPlays = decisionSummary.completedPlays,
                longestBingeStreakDays = longestStreak,
                maxDailyPlays = maxDailyPlays,
                playsPerDay = playsPerDay,
                topMovies = buildTopMediaDtos(topMedia.topMovies, mediaAvailability, normalizedServerId),
                topShows = buildTopMediaDtos(topMedia.topShows, mediaAvailability, normalizedServerId),
                mostRewatched = buildMostRewatchedDtos(mostRewatched, mediaAvailability, normalizedServerId),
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
    ): Either<MiruError, HeatmapStatsResponse> =
        either {
            val (rangeLabel, days) = parseHeatmapRange(rangeRaw).bind()
            val metric = parseMetric(metricRaw).bind()
            val normalizedServerId = normalizeOptionalId(serverId)
            val scopedUserIds = scopeSupport.resolveScopedStatsUserIds(principal, userId).bind()

            // Whole UTC days up to and including today, so every row of the grid is a calendar date
            val today = utcEpochDay(clock())
            val firstDay = today - (days - 1)
            val fromMs = firstDay * MILLIS_PER_DAY
            val toMs = (today + 1) * MILLIS_PER_DAY - 1L

            val playMatrix = Array(days) { LongArray(HOURS_IN_DAY) }
            val durationMatrix = Array(days) { LongArray(HOURS_IN_DAY) }
            var totalPlays = 0L
            var totalWatchDurationSec = 0L

            val hourlyBuckets =
                analyticsQueryRepository
                    .aggregatePlaysByUtcHour(
                        serverId = normalizedServerId,
                        userIds = scopedUserIds,
                        fromMs = fromMs,
                        toMs = toMs,
                    ).bind()
            for (bucket in hourlyBuckets) {
                val dayOffset = Math.floorDiv(bucket.utcHour, HOURS_IN_DAY.toLong()) - firstDay
                if (dayOffset !in 0L until days) continue
                val dayIdx = dayOffset.toInt()
                val hourIdx = Math.floorMod(bucket.utcHour, HOURS_IN_DAY.toLong()).toInt()
                playMatrix[dayIdx][hourIdx] += bucket.playCount
                durationMatrix[dayIdx][hourIdx] += bucket.watchDurationSec
                totalPlays += bucket.playCount
                totalWatchDurationSec += bucket.watchDurationSec
            }

            val cells = ArrayList<HeatmapCellDto>(days * HOURS_IN_DAY)
            var maxCellPlays = 0L
            var maxCellWatchDurationSec = 0L
            var peakCell: HeatmapCellDto? = null

            for (day in 0 until days) {
                val epochDay = firstDay + day
                val date = LocalDate.ofEpochDay(epochDay).toString()
                val dayOfWeek = utcDayOfWeekIndex(epochDay)
                for (hour in 0 until HOURS_IN_DAY) {
                    val cellPlays = playMatrix[day][hour]
                    val cellDuration = durationMatrix[day][hour]
                    val cell =
                        HeatmapCellDto(
                            date = date,
                            dayOfWeek = dayOfWeek,
                            dayName = DAY_NAMES[dayOfWeek],
                            hour = hour,
                            playCount = cellPlays,
                            watchDurationSec = cellDuration,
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

            HeatmapStatsResponse(
                range = rangeLabel,
                fromMs = fromMs,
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
    ): Either<MiruError, ClientStatsResponse> =
        either {
            val range = parseStatsRange(rangeRaw, nowMs = clock(), defaultRange = "30d").bind()
            val metric = parseMetric(metricRaw).bind()
            val normalizedServerId = normalizeOptionalId(serverId)
            val scopedUserIds = scopeSupport.resolveScopedStatsUserIds(principal, userId).bind()
            val acc = ClientStatsAccumulator()

            analyticsQueryRepository
                .forEachClientStatsGroup(serverId = normalizedServerId, userIds = scopedUserIds, fromMs = range.fromMs) { group ->
                    acc.record(group)
                }.bind()

            ClientStatsResponse(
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

    private suspend fun fetchUserStatsBundle(
        serverId: String?,
        targetMediaUserIds: Set<String>,
        canonicalId: String,
        range: StatsRange,
        sortMetric: TopMediaSortMetric,
    ): UserStatsQueryResults =
        coroutineScope {
            val dailyDeferred =
                async {
                    analyticsQueryRepository.aggregateDailyPlaybackStats(
                        serverId = serverId,
                        userIds = targetMediaUserIds,
                        fromMs = range.fromMs,
                        includePerDayUsers = false,
                    )
                }
            val dimDeferred =
                async {
                    analyticsQueryRepository.aggregateDailyDimensionStats(
                        serverId = serverId,
                        userIds = targetMediaUserIds,
                        fromMs = range.fromMs,
                        includeLibraries = true,
                        includeClients = false,
                        includePlayerPlatforms = true,
                    )
                }
            val topDeferred =
                async {
                    analyticsQueryRepository.aggregateTopMediaStats(
                        serverId = serverId,
                        userIds = targetMediaUserIds,
                        fromMs = range.fromMs,
                        metric = sortMetric,
                        watchedThresholdPercent = watchedThresholdPercent,
                    )
                }
            val rewatchDeferred =
                async {
                    analyticsQueryRepository.aggregateMostRewatched(
                        serverId = serverId,
                        userIds = targetMediaUserIds,
                        fromMs = range.fromMs,
                        metric = sortMetric,
                        watchedThresholdPercent = watchedThresholdPercent,
                    )
                }
            val dailyMediaDeferred =
                if (range.label in SHORT_DAILY_MEDIA_RANGES) {
                    async {
                        val acc = DailyMediaAccumulator { canonicalId }
                        analyticsQueryRepository
                            .forEachDailyMediaPlay(
                                serverId = serverId,
                                userIds = targetMediaUserIds,
                                fromMs = range.fromMs,
                            ) { row -> acc.record(row) }
                            .map { acc }
                    }
                } else {
                    null
                }
            val sectionsDeferred = async { scopeSupport.loadLibrarySectionTitleResolver(serverId) }
            UserStatsQueryResults(
                daily = dailyDeferred.await(),
                dimensions = dimDeferred.await(),
                topMedia = topDeferred.await(),
                rewatched = rewatchDeferred.await(),
                dailyMedia = dailyMediaDeferred?.await(),
                sectionTitleResolver = sectionsDeferred.await(),
            )
        }

    private fun isHigherHeatmapPeak(
        candidate: HeatmapCellDto,
        current: HeatmapCellDto?,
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
}
