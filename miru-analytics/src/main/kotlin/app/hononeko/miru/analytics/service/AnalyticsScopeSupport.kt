package app.hononeko.miru.analytics.service

import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.analytics.cache.AnalyticsReadBulkhead
import app.hononeko.miru.analytics.cache.CachedEncodedStatsExecutor
import app.hononeko.miru.analytics.cache.CachedStatsPlan
import app.hononeko.miru.analytics.cache.StatsCacheKey
import app.hononeko.miru.analytics.cache.StatsHttpResponse
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.DailyUserRollupBucket
import app.hononeko.miru.persistence.model.MovieTargetLookup
import app.hononeko.miru.persistence.model.ResolvedMediaTarget
import app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate
import app.hononeko.miru.persistence.model.ShowTargetLookup
import app.hononeko.miru.persistence.model.TopMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopTrackRollupCandidate
import app.hononeko.miru.persistence.model.TrackTargetLookup
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.LibraryCatalogRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.identity.ResolvedViewer
import app.hononeko.miru.identity.ViewerIdentityResolver
import app.hononeko.miru.persistence.repository.resolveOptionalServerId
import arrow.core.Either
import arrow.core.getOrElse
import arrow.core.raise.Raise
import arrow.core.raise.either
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

internal const val MILLIS_PER_DAY = 86_400_000L
internal const val SECONDS_PER_HOUR = 3_600L
internal const val DEFAULT_HEATMAP_RANGE = "7d"
internal val HEATMAP_RANGE_DAYS = mapOf("7d" to 7, "30d" to 30)
internal val SHORT_DAILY_MEDIA_RANGES = setOf("1d", "7d", "30d", "90d")
private val AVAILABLE_IANA_ZONE_IDS: Set<String> = ZoneId.getAvailableZoneIds()
private val ISO_DATE_REGEX = Regex("""^\d{4}-\d{2}-\d{2}$""")

internal fun parseIsoDate(dateRaw: String?): Either<MiruError.ValidationError, LocalDate> =
    either {
        val trimmed = dateRaw?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmed == null || !ISO_DATE_REGEX.matches(trimmed)) {
            raise(
                MiruError.ValidationError(
                    message = "Invalid date parameter",
                    fieldErrors = mapOf("date" to "Must be a valid ISO-8601 calendar date (YYYY-MM-DD)"),
                ),
            )
        }
        Either.catch { LocalDate.parse(trimmed) }.getOrElse {
            raise(
                MiruError.ValidationError(
                    message = "Invalid date parameter",
                    fieldErrors = mapOf("date" to "Must be a valid ISO-8601 calendar date (YYYY-MM-DD)"),
                ),
            )
        }
    }

internal fun parseOptionalBoolean(
    raw: String?,
    fieldName: String,
    default: Boolean = false,
): Either<MiruError.ValidationError, Boolean> =
    either {
        val normalized = raw?.trim()?.takeIf { it.isNotEmpty() }?.lowercase() ?: return@either default
        when (normalized) {
            "true" -> true
            "false" -> false
            else ->
                raise(
                    MiruError.ValidationError(
                        message = "Invalid $fieldName parameter",
                        fieldErrors = mapOf(fieldName to "Must be true or false"),
                    ),
                )
        }
    }

internal fun localDayBoundsMs(
    date: LocalDate,
    zone: ZoneId,
): Pair<Long, Long> {
    val fromMs = date.atStartOfDay(zone).toInstant().toEpochMilli()
    val toMs = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1L
    return fromMs to toMs
}

enum class AnalyticsMetric(
    val code: String,
) {
    PLAYS("plays"),
    DURATION("duration"),
}

enum class StatsGranularity(
    val code: String,
) {
    DAY("day"),
    WEEK("week"),
    MONTH("month"),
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
                "1d" -> nowMs - 1L * MILLIS_PER_DAY
                "7d" -> nowMs - 7L * MILLIS_PER_DAY
                "30d" -> nowMs - 30L * MILLIS_PER_DAY
                "90d" -> nowMs - 90L * MILLIS_PER_DAY
                "365d" -> nowMs - 365L * MILLIS_PER_DAY
                "all" -> null
                else ->
                    raise(
                        MiruError.ValidationError(
                            message = "Invalid stats range",
                            fieldErrors = mapOf("range" to "Must be one of: 1d, 7d, 30d, 90d, 365d, all"),
                        ),
                    )
            }
        StatsRange(label = normalized, fromMs = fromMs)
    }

internal fun parseStatsGranularity(
    granularityRaw: String?,
    range: StatsRange,
): Either<MiruError.ValidationError, StatsGranularity> =
    either {
        val normalized = granularityRaw?.trim()?.takeIf { it.isNotEmpty() }?.lowercase() ?: "auto"
        when (normalized) {
            "auto" ->
                when (range.label) {
                    "365d" -> StatsGranularity.WEEK
                    "all" -> StatsGranularity.MONTH
                    else -> StatsGranularity.DAY
                }
            StatsGranularity.DAY.code -> StatsGranularity.DAY
            StatsGranularity.WEEK.code -> StatsGranularity.WEEK
            StatsGranularity.MONTH.code -> StatsGranularity.MONTH
            else ->
                raise(
                    MiruError.ValidationError(
                        message = "Invalid granularity parameter",
                        fieldErrors = mapOf("granularity" to "Must be one of: auto, day, week, month"),
                    ),
                )
        }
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

internal fun parseTimeZone(tzRaw: String?): Either<MiruError.ValidationError, ZoneId?> =
    either {
        val trimmed = tzRaw?.trim()?.takeIf { it.isNotEmpty() } ?: return@either null
        if (trimmed !in AVAILABLE_IANA_ZONE_IDS) {
            raise(
                MiruError.ValidationError(
                    message = "Invalid time zone",
                    fieldErrors = mapOf("tz" to "Must be a valid IANA time zone identifier (e.g. America/New_York, UTC)"),
                ),
            )
        }
        Either.catch { ZoneId.of(trimmed) }.getOrElse {
            raise(
                MiruError.ValidationError(
                    message = "Invalid time zone",
                    fieldErrors = mapOf("tz" to "Must be a valid IANA time zone identifier (e.g. America/New_York, UTC)"),
                ),
            )
        }
    }

internal fun parseStoredIanaTimeZone(raw: String?): ZoneId? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (trimmed !in AVAILABLE_IANA_ZONE_IDS) return null
    return Either.catch { ZoneId.of(trimmed) }.getOrNull()
}

internal fun isUtcZone(zone: ZoneId): Boolean =
    zone == ZoneOffset.UTC || (zone.rules.isFixedOffset && zone.rules.getOffset(Instant.EPOCH) == ZoneOffset.UTC)

internal fun normalizedTimeZoneId(zone: ZoneId): String = if (isUtcZone(zone)) "UTC" else zone.id

internal fun localEpochDay(
    epochMillis: Long,
    zone: ZoneId,
): Long =
    if (isUtcZone(zone)) {
        utcEpochDay(epochMillis)
    } else {
        Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDate().toEpochDay()
    }

internal fun localYearBoundsMs(
    year: Int,
    zone: ZoneId,
): Pair<Long, Long> {
    val fromMs = LocalDate.of(year, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli()
    val toMs = LocalDate.of(year + 1, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli() - 1L
    return fromMs to toMs
}

/**
 * Returns `true` when every UTC offset active across `[fromMs, toMs]` in [zone] is a whole number of hours,
 * allowing UTC-hour SQL pushdown to be mapped directly to local hours without splitting buckets.
 */
fun isWholeHourZoneInWindow(
    zone: ZoneId,
    fromMs: Long,
    toMs: Long,
): Boolean {
    if (isUtcZone(zone)) return true
    val rules = zone.rules
    val start = Instant.ofEpochMilli(fromMs)
    val end = Instant.ofEpochMilli(toMs)
    var whole =
        rules.getOffset(start).totalSeconds % SECONDS_PER_HOUR == 0L &&
            rules.getOffset(end).totalSeconds % SECONDS_PER_HOUR == 0L
    var transition = if (whole) rules.nextTransition(start) else null
    while (whole && transition != null && !transition.instant.isAfter(end)) {
        whole =
            transition.offsetBefore.totalSeconds % SECONDS_PER_HOUR == 0L &&
            transition.offsetAfter.totalSeconds % SECONDS_PER_HOUR == 0L &&
            transition.instant.epochSecond % SECONDS_PER_HOUR == 0L
        transition = rules.nextTransition(transition.instant)
    }
    return whole
}

/**
 * Computes the inclusive UTC epoch ms bounds for a single local `(date, hour)` cell in [zone].
 * Intersects `[date hour:00, date (hour+1):00)` against each constant-offset segment of [date]
 * so 30-minute/45-minute/60-minute/midnight DST gaps and overlaps (e.g. `Australia/Lord_Howe`,
 * `Pacific/Chatham`, `America/Havana`, `America/Santiago`) and skipped calendar days are exact.
 */
fun localHourBoundsMs(
    date: LocalDate,
    hour: Int,
    zone: ZoneId,
): Pair<Long?, Long?> {
    val localStart = LocalDateTime.of(date, LocalTime.of(hour, 0))
    val localEnd = localStart.plusHours(1)
    val dayStart = date.atStartOfDay(zone).toInstant()
    val dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant()
    val rules = zone.rules

    var minStart: Instant? = null
    var maxEnd: Instant? = null
    var segStart = dayStart
    while (segStart.isBefore(dayEnd)) {
        val nextTransition = rules.nextTransition(segStart)
        val segEnd =
            if (nextTransition != null && nextTransition.instant.isBefore(dayEnd)) {
                nextTransition.instant
            } else {
                dayEnd
            }
        val offset = rules.getOffset(segStart)
        val lo = maxOf(localStart.toInstant(offset), segStart)
        val hi = minOf(localEnd.toInstant(offset), segEnd)
        if (lo.isBefore(hi)) {
            if (minStart == null || lo.isBefore(minStart)) minStart = lo
            if (maxEnd == null || hi.isAfter(maxEnd)) maxEnd = hi
        }
        segStart = segEnd
    }
    return if (minStart != null && maxEnd != null) {
        minStart.toEpochMilli() to (maxEnd.toEpochMilli() - 1L)
    } else {
        null to null
    }
}

private const val MILLIS_PER_APPROX_YEAR = 366L * 86_400_000L

/**
 * Returns `true` when [zone] uses strictly whole-hour UTC offsets and whole-hour transition boundaries
 * across `[fromMs, toMs]` (or across the modern era `1969..now+1y` when either bound is open).
 */
internal fun isWholeHourZoneForQuery(
    zone: ZoneId,
    fromMs: Long?,
    toMs: Long?,
    nowMs: Long = System.currentTimeMillis(),
): Boolean {
    if (zone is ZoneOffset) {
        return zone.totalSeconds % SECONDS_PER_HOUR == 0L
    }
    val effectiveFrom = fromMs ?: -MILLIS_PER_APPROX_YEAR
    val effectiveTo = toMs ?: (nowMs + MILLIS_PER_APPROX_YEAR)
    if (effectiveFrom > effectiveTo) return true
    return isWholeHourZoneInWindow(zone, effectiveFrom, effectiveTo)
}

/**
 * Aggregates local-calendar-day playback totals (without per-user breakdown) for a non-UTC [zone].
 * Uses SQL UTC-hour pushdown for whole-hour zones and streams raw `(stoppedAtMs, watchedSec)` samples
 * for fractional-hour zones (e.g. `Asia/Kolkata`, `Asia/Kathmandu`).
 */
internal suspend fun aggregateLocalDailyBuckets(
    analyticsQueryRepository: AnalyticsQueryRepository,
    serverId: String?,
    userIds: Set<String>?,
    fromMs: Long?,
    toMs: Long?,
    zone: ZoneId,
    nowMs: Long = System.currentTimeMillis(),
): Either<MiruError.PersistenceError, List<DailyUserRollupBucket>> {
    val byDay = HashMap<Long, CountDuration>()
    val useHourlyPushdown = isWholeHourZoneForQuery(zone, fromMs, toMs, nowMs)
    val result =
        if (useHourlyPushdown) {
            analyticsQueryRepository
                .aggregatePlaysByUtcHour(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs)
                .map { buckets ->
                    for (bucket in buckets) {
                        val epochDay = Instant.ofEpochSecond(bucket.utcHour * SECONDS_PER_HOUR).atZone(zone).toLocalDate().toEpochDay()
                        byDay.getOrPut(epochDay) { CountDuration() }.add(bucket.playCount, bucket.watchDurationSec)
                    }
                }
        } else {
            analyticsQueryRepository.forEachHeatmapSample(
                serverId = serverId,
                userIds = userIds,
                fromMs = fromMs,
                toMs = toMs,
            ) { stoppedAtMs, watchedSec ->
                val epochDay = localEpochDay(stoppedAtMs, zone)
                byDay.getOrPut(epochDay) { CountDuration() }.add(1L, watchedSec.toLong())
            }
        }
    return result.map {
        byDay.entries.map { (epochDay, totals) ->
            DailyUserRollupBucket(
                utcDay = epochDay,
                userId = null,
                playCount = totals.playCount,
                watchDurationSec = totals.watchDurationSec,
            )
        }
    }
}

/**
 * Aggregates local-calendar-day per-user playback totals for a non-UTC [zone] (`365d`/`all` overview).
 * Uses SQL `GROUP BY utc_hour, user_id` pushdown for whole-hour zones and an unordered 3-column scan
 * for fractional-hour zones.
 */
internal suspend fun aggregateLocalDailyUserBuckets(
    analyticsQueryRepository: AnalyticsQueryRepository,
    serverId: String?,
    userIds: Set<String>?,
    fromMs: Long?,
    toMs: Long?,
    zone: ZoneId,
    nowMs: Long = System.currentTimeMillis(),
): Either<MiruError.PersistenceError, List<DailyUserRollupBucket>> {
    val byDayUser = HashMap<Pair<Long, String>, CountDuration>()
    val useHourlyPushdown = isWholeHourZoneForQuery(zone, fromMs, toMs, nowMs)
    val result =
        if (useHourlyPushdown) {
            analyticsQueryRepository
                .aggregatePlaysByUtcHourAndUser(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs)
                .map { buckets ->
                    for (bucket in buckets) {
                        val epochDay = Instant.ofEpochSecond(bucket.utcHour * SECONDS_PER_HOUR).atZone(zone).toLocalDate().toEpochDay()
                        byDayUser.getOrPut(epochDay to bucket.userId) { CountDuration() }.add(bucket.playCount, bucket.watchDurationSec)
                    }
                }
        } else {
            analyticsQueryRepository.forEachLocalDayUserSample(
                serverId = serverId,
                userIds = userIds,
                fromMs = fromMs,
                toMs = toMs,
            ) { stoppedAtMs, userId, watchedSec ->
                val epochDay = localEpochDay(stoppedAtMs, zone)
                byDayUser.getOrPut(epochDay to userId) { CountDuration() }.add(1L, watchedSec.toLong())
            }
        }
    return result.map {
        byDayUser.entries.map { (key, totals) ->
            DailyUserRollupBucket(
                utcDay = key.first,
                userId = key.second,
                playCount = totals.playCount,
                watchDurationSec = totals.watchDurationSec,
            )
        }
    }
}

/**
 * Shared scope resolution, media-availability lookup, and stats-cache execution helpers used by
 * [StatsOverviewService] and [WrappedStatsService].
 */
internal class AnalyticsScopeSupport(
    private val userRepository: UserRepository,
    private val authAccountRepository: AuthAccountRepository? = null,
    private val statsCache: StatsResultCache? = null,
    private val mediaGraphReadRepository: MediaGraphReadRepository? = null,
    private val libraryCatalogRepository: LibraryCatalogRepository? = null,
    private val userPreferencesRepository: UserPreferencesRepository? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    readBulkhead: AnalyticsReadBulkhead? = statsCache?.readBulkhead,
    analyticsTelemetry: AnalyticsQueryTelemetry? = statsCache?.analyticsTelemetry,
    private val mediaServerRepository: MediaServerRepository? = null,
) {
    internal val statsExecutor =
        CachedEncodedStatsExecutor(
            statsCache = statsCache,
            readBulkhead = readBulkhead,
            analyticsTelemetry = analyticsTelemetry,
            clock = clock,
        )

    suspend fun resolveServerId(serverId: String?): Either<MiruError.PersistenceError, String?> =
        mediaServerRepository.resolveOptionalServerId(serverId)
    /**
     * Resolves the caller's effective IANA [ZoneId]: explicit `?tz=` takes precedence, otherwise falls back
     * to the authenticated caller's saved `user_preferences.time_zone`, or `null` when unset.
     */
    suspend fun resolveCallerTimeZone(
        principal: MiruPrincipal,
        tzRaw: String?,
    ): Either<MiruError, ZoneId?> =
        either {
            val explicit = parseTimeZone(tzRaw).bind()
            if (explicit != null) return@either explicit
            val repo = userPreferencesRepository ?: return@either null
            val storedTz =
                repo
                    .findByAccountId(principal.accountId)
                    .bind()
                    ?.timeZone
            parseStoredIanaTimeZone(storedTz)
        }
    suspend fun <C, T : Any> executePlan(plan: CachedStatsPlan<C, T>): Either<MiruError, T> =
        statsExecutor.executePlan(plan)

    suspend fun <C, T : Any> executePlanEncoded(plan: CachedStatsPlan<C, T>): Either<MiruError, StatsHttpResponse<T>> =
        statsExecutor.executePlanEncoded(plan)

    /**
     * Serves a stats payload from [statsCache] when there is one. [resolveKey] runs on every call, hit or miss,
     * so the caller's access checks still apply and the key holds the scope they resolve to. Any failure there
     * falls through to [compute], which reports it, and errors are never cached.
     */
    suspend fun <T : Any> cachedStats(
        endpoint: String = "other",
        range: String? = null,
        compute: suspend () -> Either<MiruError, T>,
        resolveKey: suspend Raise<MiruError>.(generation: Long) -> StatsCacheKey<T>,
    ): Either<MiruError, T> = statsExecutor.execute(endpoint, range, resolveKey, compute)

    /**
     * Variant of [cachedStats] that passes resolved key-building context (such as caller timezone,
     * viewer scope, or parsed range) straight into [compute] on a cache miss so DB lookups are not repeated.
     */
    suspend fun <C, T : Any> cachedStatsWithContext(
        endpoint: String = "other",
        range: String? = null,
        resolveKeyAndContext: suspend Raise<MiruError>.(generation: Long) -> Pair<StatsCacheKey<T>, C>,
        compute: suspend (C?) -> Either<MiruError, T>,
    ): Either<MiruError, T> = statsExecutor.executeWithContext(endpoint, range, resolveKeyAndContext, compute)

    /** Pre-encoded HTTP fast-path variant of [cachedStats]. */
    suspend fun <T : Any> cachedStatsEncoded(
        endpoint: String = "other",
        range: String? = null,
        compute: suspend () -> Either<MiruError, T>,
        resolveKey: suspend Raise<MiruError>.(generation: Long) -> StatsCacheKey<T>,
    ): Either<MiruError, StatsHttpResponse<T>> = statsExecutor.executeEncoded(endpoint, range, resolveKey, compute)

    /** Pre-encoded HTTP fast-path variant of [cachedStatsWithContext]. */
    suspend fun <C, T : Any> cachedStatsEncodedWithContext(
        endpoint: String = "other",
        range: String? = null,
        resolveKeyAndContext: suspend Raise<MiruError>.(generation: Long) -> Pair<StatsCacheKey<T>, C>,
        compute: suspend (C?) -> Either<MiruError, T>,
    ): Either<MiruError, StatsHttpResponse<T>> = statsExecutor.executeEncodedWithContext(endpoint, range, resolveKeyAndContext, compute)

    internal suspend fun <T : Any> runUncachedStatsEncoded(
        endpoint: String,
        range: String?,
        compute: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, StatsHttpResponse<T>> = statsExecutor.executeUncachedEncoded(endpoint, range, compute)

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

    suspend fun resolveViewer(
        principal: MiruPrincipal,
        viewerId: String,
        serverId: String?,
    ): Either<MiruError, ResolvedViewer> =
        either {
            ViewerIdentityResolver.requireTargetViewerAccess(principal, viewerId).bind()
            ViewerIdentityResolver
                .resolveViewer(
                    userRepository = userRepository,
                    authAccountRepository = authAccountRepository,
                    targetId = viewerId,
                    serverId = serverId,
                ).bind()
        }

    suspend fun resolveViewerScope(
        principal: MiruPrincipal,
        viewerId: String,
        serverId: String?,
    ): Either<MiruError, Set<String>> =
        resolveViewer(principal, viewerId, serverId).map { it.targetMediaUserIds }

    suspend fun resolveMediaAvailability(
        keys: Set<Pair<String?, String>>,
    ): Map<Pair<String?, String>, Boolean> {
        if (keys.isEmpty()) return emptyMap()
        return mediaGraphReadRepository?.findMediaAvailability(keys)?.getOrNull().orEmpty()
    }

    suspend fun resolveLiveShowTargets(
        lookups: Collection<ShowTargetLookup>,
        scopeServerId: String? = null,
    ): Map<ShowTargetLookup, ResolvedMediaTarget> {
        if (lookups.isEmpty()) return emptyMap()
        return mediaGraphReadRepository?.resolveLiveShowTargets(lookups, scopeServerId)?.getOrNull().orEmpty()
    }

    suspend fun resolveLiveMovieTargets(
        lookups: Collection<MovieTargetLookup>,
        scopeServerId: String? = null,
    ): Map<MovieTargetLookup, ResolvedMediaTarget> {
        if (lookups.isEmpty()) return emptyMap()
        return mediaGraphReadRepository?.resolveLiveMovieTargets(lookups, scopeServerId)?.getOrNull().orEmpty()
    }

    suspend fun resolveTopShowCandidates(
        candidates: List<TopMediaRollupCandidate>,
        scopeServerId: String? = null,
    ): List<TopMediaRollupCandidate> {
        if (candidates.isEmpty() || mediaGraphReadRepository == null) return candidates
        val lookups = candidates.map { showLookupFor(it, scopeServerId) }
        val targets = resolveLiveShowTargets(lookups, scopeServerId)
        return applyShowTargets(candidates, targets, scopeServerId)
    }

    internal fun showLookupFor(
        candidate: TopMediaRollupCandidate,
        scopeServerId: String?,
    ): ShowTargetLookup =
        ShowTargetLookup(
            preferredServerId = candidate.serverId ?: scopeServerId,
            ratingKey = candidate.ratingKey,
            title = candidate.title,
        )

    internal fun applyShowTargets(
        candidates: List<TopMediaRollupCandidate>,
        targets: Map<ShowTargetLookup, ResolvedMediaTarget>,
        scopeServerId: String?,
    ): List<TopMediaRollupCandidate> {
        if (candidates.isEmpty() || targets.isEmpty()) return candidates
        return candidates.map { candidate ->
            val resolved = targets[showLookupFor(candidate, scopeServerId)] ?: return@map candidate
            candidate.copy(
                serverId = resolved.serverId,
                ratingKey = resolved.ratingKey,
                thumbPath = resolvedThumbPath(resolved, candidate.thumbPath),
            )
        }
    }

    suspend fun resolveTopMovieCandidates(
        candidates: List<TopMediaRollupCandidate>,
        scopeServerId: String? = null,
    ): List<TopMediaRollupCandidate> {
        if (candidates.isEmpty() || mediaGraphReadRepository == null) return candidates
        val lookups = candidates.map { movieLookupFor(it, scopeServerId) }
        val targets = resolveLiveMovieTargets(lookups, scopeServerId)
        return applyMovieTargets(candidates, targets, scopeServerId)
    }

    internal fun movieLookupFor(
        candidate: TopMediaRollupCandidate,
        scopeServerId: String?,
    ): MovieTargetLookup =
        MovieTargetLookup(
            preferredServerId = candidate.serverId ?: scopeServerId,
            ratingKey = candidate.ratingKey,
            title = candidate.title,
            year = candidate.year,
        )

    internal fun applyMovieTargets(
        candidates: List<TopMediaRollupCandidate>,
        targets: Map<MovieTargetLookup, ResolvedMediaTarget>,
        scopeServerId: String?,
    ): List<TopMediaRollupCandidate> {
        if (candidates.isEmpty() || targets.isEmpty()) return candidates
        return candidates.map { candidate ->
            val resolved = targets[movieLookupFor(candidate, scopeServerId)] ?: return@map candidate
            candidate.copy(
                serverId = resolved.serverId,
                ratingKey = resolved.ratingKey,
                thumbPath = resolvedThumbPath(resolved, candidate.thumbPath),
            )
        }
    }

    suspend fun resolveTopTrackCandidates(
        candidates: List<TopTrackRollupCandidate>,
        scopeServerId: String? = null,
    ): List<TopTrackRollupCandidate> {
        val repo = mediaGraphReadRepository
        if (candidates.isEmpty() || repo == null) return candidates
        val lookups =
            candidates.map {
                TrackTargetLookup(
                    preferredServerId = it.serverId ?: scopeServerId,
                    ratingKey = it.ratingKey,
                    title = it.title,
                    artist = it.artist,
                )
            }
        val targets =
            repo
                .resolveLiveTrackTargets(lookups, scopeServerId)
                .getOrNull()
                .orEmpty()
        if (targets.isEmpty()) return candidates
        return candidates.mapIndexed { idx, candidate ->
            val resolved = targets[lookups[idx]] ?: return@mapIndexed candidate
            candidate.copy(
                serverId = resolved.serverId,
                ratingKey = resolved.ratingKey,
                thumbPath = resolvedThumbPath(resolved, candidate.thumbPath),
            )
        }
    }

    suspend fun resolveRewatchedMovieCandidates(
        candidates: List<RewatchedMediaRollupCandidate>,
        scopeServerId: String? = null,
    ): List<RewatchedMediaRollupCandidate> {
        if (candidates.isEmpty() || mediaGraphReadRepository == null) return candidates
        val movieLookups = candidates.mapNotNull { rewatchedMovieLookupFor(it, scopeServerId) }
        if (movieLookups.isEmpty()) return candidates
        val targets = resolveLiveMovieTargets(movieLookups, scopeServerId)
        return applyRewatchedMovieTargets(candidates, targets, scopeServerId)
    }

    internal fun rewatchedMovieLookupFor(
        candidate: RewatchedMediaRollupCandidate,
        scopeServerId: String?,
    ): MovieTargetLookup? {
        if (!candidate.mediaType.equals("movie", ignoreCase = true)) return null
        return MovieTargetLookup(
            preferredServerId = candidate.serverId ?: scopeServerId,
            ratingKey = candidate.ratingKey,
            title = candidate.title,
        )
    }

    internal fun applyRewatchedMovieTargets(
        candidates: List<RewatchedMediaRollupCandidate>,
        targets: Map<MovieTargetLookup, ResolvedMediaTarget>,
        scopeServerId: String?,
    ): List<RewatchedMediaRollupCandidate> {
        if (candidates.isEmpty() || targets.isEmpty()) return candidates
        return candidates.map { candidate ->
            val lookup = rewatchedMovieLookupFor(candidate, scopeServerId) ?: return@map candidate
            val resolved = targets[lookup] ?: return@map candidate
            candidate.copy(
                serverId = resolved.serverId,
                ratingKey = resolved.ratingKey,
                thumbPath = resolvedThumbPath(resolved, candidate.thumbPath),
            )
        }
    }

    suspend fun resolveHighlightsMovieTargets(
        highlights: WrappedHighlightsResult?,
        scopeServerId: String? = null,
    ): WrappedHighlightsResult? {
        if (highlights == null || mediaGraphReadRepository == null) return highlights
        val lookups = LinkedHashSet<MovieTargetLookup>()
        highlights.standoutPick?.let {
            lookups += MovieTargetLookup(it.serverId.ifBlank { scopeServerId }, it.ratingKey, it.title, it.year)
        }
        highlights.instantWatch?.let {
            lookups += MovieTargetLookup(it.serverId.ifBlank { scopeServerId }, it.ratingKey, it.title, it.year)
        }
        highlights.longestUnbroken?.let {
            lookups += MovieTargetLookup(it.serverId.ifBlank { scopeServerId }, it.ratingKey, it.title, it.year)
        }
        highlights.nightOwl?.let {
            lookups += MovieTargetLookup(it.serverId.ifBlank { scopeServerId }, it.ratingKey, it.title, it.year)
        }
        if (lookups.isEmpty()) return highlights
        val targets = resolveLiveMovieTargets(lookups, scopeServerId)
        if (targets.isEmpty()) return highlights
        return highlights.copy(
            standoutPick =
                highlights.standoutPick?.let { pick ->
                    val resolved =
                        targets[MovieTargetLookup(pick.serverId.ifBlank { scopeServerId }, pick.ratingKey, pick.title, pick.year)]
                            ?: return@let pick
                    pick.copy(
                        serverId = resolved.serverId,
                        ratingKey = resolved.ratingKey,
                        thumbPath = resolvedThumbPath(resolved, pick.thumbPath),
                    )
                },
            instantWatch =
                highlights.instantWatch?.let { iw ->
                    val resolved =
                        targets[MovieTargetLookup(iw.serverId.ifBlank { scopeServerId }, iw.ratingKey, iw.title, iw.year)]
                            ?: return@let iw
                    iw.copy(
                        serverId = resolved.serverId,
                        ratingKey = resolved.ratingKey,
                        thumbPath = resolvedThumbPath(resolved, iw.thumbPath),
                    )
                },
            longestUnbroken =
                highlights.longestUnbroken?.let { lu ->
                    val resolved =
                        targets[MovieTargetLookup(lu.serverId.ifBlank { scopeServerId }, lu.ratingKey, lu.title, lu.year)]
                            ?: return@let lu
                    lu.copy(
                        serverId = resolved.serverId,
                        ratingKey = resolved.ratingKey,
                        thumbPath = resolvedThumbPath(resolved, lu.thumbPath),
                    )
                },
            nightOwl =
                highlights.nightOwl?.let { no ->
                    val resolved =
                        targets[MovieTargetLookup(no.serverId.ifBlank { scopeServerId }, no.ratingKey, no.title, no.year)]
                            ?: return@let no
                    no.copy(
                        serverId = resolved.serverId,
                        ratingKey = resolved.ratingKey,
                        thumbPath = resolvedThumbPath(resolved, no.thumbPath),
                    )
                },
        )
    }

    suspend fun loadLibrarySectionTitleResolver(serverId: String?): (String, String) -> String? {
        val sections =
            if (serverId != null) {
                libraryCatalogRepository?.findSectionsByServer(serverId)?.getOrNull()
            } else {
                libraryCatalogRepository?.findAllSections()?.getOrNull()
            }.orEmpty()
        if (sections.isEmpty()) return { _, _ -> null }
        val byServerAndKey = sections.associate { (it.serverId to it.sectionKey) to it.title }
        return { sid, key -> byServerAndKey[sid to key] }
    }

    fun rollingWindowDay(
        range: StatsRange,
        zone: ZoneId = ZoneOffset.UTC,
    ): Long? = range.fromMs?.let { localEpochDay(clock(), zone) }
}

internal fun resolvedThumbPath(
    resolved: ResolvedMediaTarget,
    originalThumbPath: String?,
): String? =
    if (resolved.hasThumb || !originalThumbPath.isNullOrBlank()) {
        "/library/metadata/${resolved.ratingKey}/thumb"
    } else {
        null
    }

internal data class ResolvedStoredWrappedPattern(
    val pattern: StoredWrappedPattern,
    val resolvedTarget: ResolvedMediaTarget? = null,
)

internal suspend fun resolveStoredPatternTargets(
    patterns: List<StoredWrappedPattern>,
    libraryRepository: MediaGraphReadRepository?,
    scopeServerId: String? = null,
): List<ResolvedStoredWrappedPattern> {
    if (patterns.isEmpty() || libraryRepository == null) {
        return patterns.map { ResolvedStoredWrappedPattern(it) }
    }
    val showLookups = LinkedHashSet<ShowTargetLookup>()
    val movieLookups = LinkedHashSet<MovieTargetLookup>()
    for (pattern in patterns) {
        val ref = pattern.mediaRef ?: continue
        val pref = ref.serverId.trim().takeIf { it.isNotEmpty() } ?: scopeServerId
        when {
            ref.mediaType.equals("show", ignoreCase = true) || ref.mediaType.equals("episode", ignoreCase = true) ->
                showLookups += ShowTargetLookup(pref, ref.ratingKey, ref.title)
            ref.mediaType.equals("movie", ignoreCase = true) ->
                movieLookups += MovieTargetLookup(pref, ref.ratingKey, ref.title, ref.year)
        }
    }
    val showTargets =
        if (showLookups.isNotEmpty()) {
            libraryRepository.resolveLiveShowTargets(showLookups, scopeServerId).getOrNull().orEmpty()
        } else {
            emptyMap()
        }
    val movieTargets =
        if (movieLookups.isNotEmpty()) {
            libraryRepository.resolveLiveMovieTargets(movieLookups, scopeServerId).getOrNull().orEmpty()
        } else {
            emptyMap()
        }
    return patterns.map { pattern ->
        val ref = pattern.mediaRef ?: return@map ResolvedStoredWrappedPattern(pattern)
        val pref = ref.serverId.trim().takeIf { it.isNotEmpty() } ?: scopeServerId
        val resolved =
            when {
                ref.mediaType.equals("show", ignoreCase = true) || ref.mediaType.equals("episode", ignoreCase = true) ->
                    showTargets[ShowTargetLookup(pref, ref.ratingKey, ref.title)]
                ref.mediaType.equals("movie", ignoreCase = true) ->
                    movieTargets[MovieTargetLookup(pref, ref.ratingKey, ref.title, ref.year)]
                else -> null
            }
        if (resolved == null) {
            ResolvedStoredWrappedPattern(pattern)
        } else {
            ResolvedStoredWrappedPattern(
                pattern = pattern.copy(mediaRef = ref.copy(serverId = resolved.serverId, ratingKey = resolved.ratingKey)),
                resolvedTarget = resolved,
            )
        }
    }
}
