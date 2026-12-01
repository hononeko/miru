package app.hononeko.miru.analytics.service

import app.hononeko.miru.analytics.cache.StatsCacheKey
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.ViewerIdentityResolver
import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either

internal const val MILLIS_PER_DAY = 86_400_000L
internal const val DEFAULT_HEATMAP_RANGE = "7d"
internal val HEATMAP_RANGE_DAYS = mapOf("7d" to 7, "30d" to 30)
internal val SHORT_DAILY_MEDIA_RANGES = setOf("7d", "30d", "90d")

enum class AnalyticsMetric(
    val code: String,
) {
    PLAYS("plays"),
    DURATION("duration"),
}

internal fun AnalyticsMetric.toTopMediaSortMetric(): TopMediaSortMetric =
    when (this) {
        AnalyticsMetric.PLAYS -> TopMediaSortMetric.PLAYS
        AnalyticsMetric.DURATION -> TopMediaSortMetric.DURATION
    }

internal data class StatsRange(
    val label: String,
    val fromMs: Long?,
)

data class AnalyticsServices(
    val history: HistoryQueryService,
    val statsOverview: StatsOverviewService,
    val wrapped: WrappedStatsService,
    val personalHighlights: PersonalHighlightsService,
)

internal fun normalizeOptionalId(value: String?): String? = value?.trim()?.takeIf { it.isNotEmpty() }

internal fun parseMetric(metricRaw: String?): Either<MiruError.ValidationError, AnalyticsMetric> =
    either {
        val normalized = metricRaw?.trim()?.takeIf { it.isNotEmpty() }?.lowercase() ?: AnalyticsMetric.PLAYS.code
        when (normalized) {
            AnalyticsMetric.PLAYS.code -> AnalyticsMetric.PLAYS
            AnalyticsMetric.DURATION.code -> AnalyticsMetric.DURATION
            else ->
                raise(
                    MiruError.ValidationError(
                        message = "Invalid analytics metric",
                        fieldErrors = mapOf("metric" to "Must be one of: plays, duration"),
                    ),
                )
        }
    }

internal fun parseStatsRange(
    rangeRaw: String?,
    nowMs: Long,
    defaultRange: String = "30d",
): Either<MiruError.ValidationError, StatsRange> =
    either {
        val normalized = rangeRaw?.trim()?.takeIf { it.isNotEmpty() }?.lowercase() ?: defaultRange
        val fromMs =
            when (normalized) {
                "7d" -> nowMs - 7L * MILLIS_PER_DAY
                "30d" -> nowMs - 30L * MILLIS_PER_DAY
                "90d" -> nowMs - 90L * MILLIS_PER_DAY
                "365d" -> nowMs - 365L * MILLIS_PER_DAY
                "all" -> null
                else ->
                    raise(
                        MiruError.ValidationError(
                            message = "Invalid stats range",
                            fieldErrors = mapOf("range" to "Must be one of: 7d, 30d, 90d, 365d, all"),
                        ),
                    )
            }
        StatsRange(label = normalized, fromMs = fromMs)
    }

internal fun parseHeatmapRange(rangeRaw: String?): Either<MiruError.ValidationError, Pair<String, Int>> =
    either {
        val normalized = rangeRaw?.trim()?.takeIf { it.isNotEmpty() }?.lowercase() ?: DEFAULT_HEATMAP_RANGE
        val days =
            HEATMAP_RANGE_DAYS[normalized]
                ?: raise(
                    MiruError.ValidationError(
                        message = "Invalid heatmap range",
                        fieldErrors = mapOf("range" to "Must be one of: ${HEATMAP_RANGE_DAYS.keys.joinToString(", ")}"),
                    ),
                )
        normalized to days
    }

/**
 * Shared scope resolution, media-availability lookup, and stats-cache execution helpers used by
 * [StatsOverviewService] and [WrappedStatsService].
 */
internal class AnalyticsScopeSupport(
    private val userRepository: UserRepository,
    private val authAccountRepository: AuthAccountRepository? = null,
    private val statsCache: StatsResultCache? = null,
    private val libraryRepository: LibraryRepository? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /**
     * Serves a stats payload from [statsCache] when there is one. [resolveKey] runs on every call, hit or miss,
     * so the caller's access checks still apply and the key holds the scope they resolve to. Any failure there
     * falls through to [compute], which reports it, and errors are never cached.
     */
    suspend fun <T : Any> cachedStats(
        compute: suspend () -> Either<MiruError, T>,
        resolveKey: suspend Raise<MiruError>.(generation: Long) -> StatsCacheKey<T>,
    ): Either<MiruError, T> {
        val cache = statsCache?.takeIf { it.enabled } ?: return compute()
        // Read before any lookup, so a payload built from rows a later write changes is filed under a stale key
        val generation = cache.currentGeneration()
        val key = either { resolveKey(generation) }.getOrNull() ?: return compute()
        return cache.getOrCompute(key, nowMs = clock(), compute = compute)
    }

    suspend fun resolveScopedStatsUserIds(
        principal: MiruPrincipal,
        userId: String?,
    ): Either<MiruError, Set<String>?> =
        either {
            val trimmed = userId?.trim()?.takeIf { it.isNotEmpty() }
            if (trimmed != null) {
                ViewerIdentityResolver.requireTargetViewerAccess(principal, trimmed).bind()
                ViewerIdentityResolver.resolveScopedFilterUserIds(authAccountRepository, trimmed).bind()
            } else if (principal.isAdmin()) {
                null
            } else {
                principal.linkedMediaUserIds
            }
        }

    suspend fun resolveViewerScope(
        principal: MiruPrincipal,
        viewerId: String,
        serverId: String?,
    ): Either<MiruError, Set<String>> =
        either {
            ViewerIdentityResolver.requireTargetViewerAccess(principal, viewerId).bind()
            ViewerIdentityResolver
                .resolveViewer(
                    userRepository = userRepository,
                    authAccountRepository = authAccountRepository,
                    targetId = viewerId,
                    serverId = serverId,
                ).bind()
                .targetMediaUserIds
        }

    suspend fun resolveMediaAvailability(
        keys: Set<Pair<String?, String>>,
    ): Map<Pair<String?, String>, Boolean> {
        if (keys.isEmpty()) return emptyMap()
        return libraryRepository?.findMediaAvailability(keys)?.getOrNull().orEmpty()
    }

    suspend fun loadLibrarySectionTitleResolver(serverId: String?): (String, String) -> String? {
        val sections =
            if (serverId != null) {
                libraryRepository?.findSectionsByServer(serverId)?.getOrNull()
            } else {
                libraryRepository?.findAllSections()?.getOrNull()
            }.orEmpty()
        if (sections.isEmpty()) return { _, _ -> null }
        val byServerAndKey = sections.associate { (it.serverId to it.sectionKey) to it.title }
        val uniqueTitleByKey =
            sections
                .groupBy { it.sectionKey }
                .mapNotNull { (key, list) ->
                    val distinctTitles = list.map { it.title }.distinct()
                    if (distinctTitles.size == 1) key to distinctTitles.first() else null
                }.toMap()
        return { sid, key -> byServerAndKey[sid to key] ?: uniqueTitleByKey[key] }
    }

    fun rollingWindowDay(range: StatsRange): Long? = range.fromMs?.let { utcEpochDay(clock()) }
}
