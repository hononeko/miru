package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.analytics.rollup.effectiveCompletions
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.normalizeMovieKey
import app.hononeko.miru.domain.normalizeShowTitle
import app.hononeko.miru.analytics.rollup.watchRatioToBp
import app.hononeko.miru.persistence.model.DailyUserRollupBucket
import app.hononeko.miru.persistence.model.MovieImportDayBucket
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.PriorHistoryPatternSummary
import app.hononeko.miru.persistence.model.PriorMediaPlayRow
import app.hononeko.miru.persistence.model.PriorTitlePatternSummary
import java.time.Instant
import java.time.LocalDate
import java.time.Month
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.max
import kotlin.math.min

/** Increment whenever detector logic or payload semantics change to auto-invalidate persisted snapshots. */
const val CURRENT_DETECTOR_VERSION = 10

internal fun isMusicMediaType(mediaType: String?): Boolean =
    !MediaPlaybackSemantics.isVodForPatternsAndRewatches(mediaType)

private const val MILLIS_PER_SECOND_LONG = 1_000L
private const val SANITIZED_DURATION_MILLIS_DIVISOR = 800L
private const val LEGACY_MISSING_DURATION_CAP_SEC = 14_400L

/**
 * Caps implausibly inflated `watched_duration_sec` values caused by stalled/overnight stuck client sessions.
 *
 * - Non-positive inputs return `0L`.
 * - When `durationMs > 0L`, caps to exact integer `ceil(durationMs / 1000 * 1.25) = ((durationMs - 1) / 800) + 1`
 *   so brief rewinds and scene replays are preserved while multi-hour stuck sessions are neutralized and SQL
 *   aggregations match Kotlin bit-for-bit.
 * - When `durationMs <= 0L` (legacy rows missing media runtime), caps to 4 hours (`14_400L`).
 */
internal fun sanitizedWatchedDurationSec(
    watchedDurationSec: Int,
    durationMs: Long,
): Long {
    if (watchedDurationSec <= 0) return 0L
    val raw = watchedDurationSec.toLong()
    val cap =
        if (durationMs > 0L) {
            ((durationMs - 1L) / SANITIZED_DURATION_MILLIS_DIVISOR) + 1L
        } else {
            LEGACY_MISSING_DURATION_CAP_SEC
        }
    return min(raw, cap)
}

/**
 * Computes deduplicated watch seconds within a single local calendar day `[dayStartMs, dayEndMs)`.
 *
 * Each play's duration is first sanitized via [sanitizedWatchedDurationSec], then clamped to both the play's
 * `[startedAtMs, stoppedAtMs]` wall-clock bounds and the local calendar day boundaries. Overlapping intervals
 * (e.g., concurrent multi-device streams) are merged so a single calendar day can never exceed real elapsed
 * wall-clock time or be inflated by stuck sessions or cross-midnight spillovers.
 */
internal fun mergedLocalDayWatchSec(
    plays: List<PersonalPatternPlayRow>,
    date: LocalDate,
    zone: ZoneId,
): Long {
    if (plays.isEmpty()) return 0L
    val dayStartMs = date.atStartOfDay(zone).toInstant().toEpochMilli()
    val dayEndMs = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

    val intervals = ArrayList<Pair<Long, Long>>(plays.size)
    var sumOfSanitizedSec = 0L
    for (play in plays) {
        val sanitizedSec = sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
        if (sanitizedSec <= 0L) continue
        val end = min(dayEndMs, play.stoppedAtMs)
        val start = max(dayStartMs, max(play.startedAtMs, play.stoppedAtMs - sanitizedSec * MILLIS_PER_SECOND_LONG))
        if (end > start) {
            intervals += start to end
            sumOfSanitizedSec += sanitizedSec
        }
    }
    if (intervals.isEmpty()) return 0L

    intervals.sortWith(compareBy<Pair<Long, Long>> { it.first }.thenBy { it.second })
    var mergedSec = 0L
    var curStart = intervals[0].first
    var curEnd = intervals[0].second
    for (i in 1 until intervals.size) {
        val (nextStart, nextEnd) = intervals[i]
        if (nextStart <= curEnd) {
            if (nextEnd > curEnd) {
                curEnd = nextEnd
            }
        } else {
            mergedSec += (curEnd - curStart) / MILLIS_PER_SECOND_LONG
            curStart = nextStart
            curEnd = nextEnd
        }
    }
    mergedSec += (curEnd - curStart) / MILLIS_PER_SECOND_LONG
    return min(sumOfSanitizedSec, mergedSec)
}

enum class PatternFamily(
    val code: String,
) {
    MULTI_YEAR("multi_year"),
    SEASONAL("seasonal"),
    HABITS("habits"),
    LIBRARY_ERA("library_era"),
    TELEMETRY("telemetry"),
    FALLBACK("fallback"),
}

enum class SeasonTheme(
    val code: String,
) {
    FESTIVE("festive"),
    HALLOWEEN("halloween"),
    VALENTINES("valentines"),
    NEW_YEAR("new_year"),
    SPRING("spring"),
    SUMMER("summer"),
    AUTUMN("autumn"),
    WINTER("winter"),
}

enum class Hemisphere {
    NORTHERN,
    SOUTHERN,
    UNKNOWN,
}

data class MediaItemKey(
    val serverId: String,
    val ratingKey: String,
)

/** Enriched library metadata loaded from `media_items_cache` for metadata-driven pattern detectors. */
data class EnrichedMediaMetadata(
    val genres: List<String> = emptyList(),
    val directors: List<String> = emptyList(),
    val cast: List<String> = emptyList(),
    val studio: String? = null,
)

data class WrappedPatternMediaRef(
    val serverId: String,
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val year: Int? = null,
    val thumbPath: String? = null,
)

internal fun resolvedMediaDedupeKey(
    mediaType: String,
    title: String,
    year: Int?,
): String =
    if (mediaType.equals("movie", ignoreCase = true)) {
        "movie:${normalizeMovieKey(title, year)}"
    } else {
        "${mediaType.lowercase()}:${title.trim().lowercase()}"
    }

data class WrappedPatternCandidate(
    val id: String,
    val kind: String,
    val family: PatternFamily,
    val theme: SeasonTheme? = null,
    val surpriseScore: Double,
    val headline: String,
    val subtitle: String,
    val metricLabel: String,
    val mediaRef: WrappedPatternMediaRef? = null,
    /** Optional explicit deduplication key; falls back to normalized `(mediaType, title, year)` of [mediaRef]. */
    val dedupeKey: String? = null,
    val eyebrow: String? = null,
) {
    fun resolvedDedupeKey(): String? =
        dedupeKey
            ?: mediaRef?.let { resolvedMediaDedupeKey(it.mediaType, it.title, it.year) }
}

fun interface WrappedPatternDetector {
    fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate>
}

internal data class CompletedTitleAggregate(
    val mediaType: String,
    val mediaKey: String,
    val serverId: String,
    val ratingKey: String,
    val title: String,
    val year: Int?,
    val thumbPath: String?,
    val plays: List<PersonalPatternPlayRow>,
    val effectiveCompletions: Long,
    val totalWatchDurationSec: Long,
    val totalPauseDurationSec: Long,
    val maxDurationMs: Long,
    val maxCompletionPercent: Double,
)

data class WrappedPatternContext(
    val year: Int,
    val timeZone: ZoneId?,
    val hemisphere: Hemisphere = inferHemisphere(timeZone),
    val plays: List<PersonalPatternPlayRow>,
    val priorPlays: List<PriorMediaPlayRow> = emptyList(),
    val priorSummary: PriorHistoryPatternSummary? = null,
    val dailyBuckets: List<DailyUserRollupBucket> = emptyList(),
    val bulkImportedDays: Set<MovieImportDayBucket> = emptySet(),
    val watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
    val enrichedMetadata: Map<MediaItemKey, EnrichedMediaMetadata> = emptyMap(),
    val referenceDate: LocalDate = LocalDate.of(year, Month.DECEMBER, 31),
) {
    val effectiveZone: ZoneId
        get() = timeZone ?: ZoneOffset.UTC

    internal val isFullYearForSeasonalStats: Boolean
        get() = year < referenceDate.year || (year == referenceDate.year && referenceDate.month == Month.DECEMBER)

    internal val orderedPlays: List<PersonalPatternPlayRow> by lazy {
        plays.sortedWith(compareBy<PersonalPatternPlayRow> { it.stoppedAtMs }.thenBy { it.startedAtMs })
    }

    /** Non-music plays for watch/viewing pattern detectors; music tracks are excluded from "watched" narratives. */
    internal val watchedMediaPlays: List<PersonalPatternPlayRow> by lazy {
        orderedPlays.filterNot { isMusicMediaType(it.mediaType) }
    }

    internal val effectivePriorSummary: PriorHistoryPatternSummary by lazy {
        priorSummary ?: buildPriorHistorySummaryFromRows(priorPlays, effectiveZone, enrichedMetadata)
    }

    internal val moviePlays: List<PersonalPatternPlayRow> by lazy {
        orderedPlays.filter { it.mediaType.equals("movie", ignoreCase = true) }
    }

    internal val episodePlays: List<PersonalPatternPlayRow> by lazy {
        orderedPlays.filter { it.mediaType.equals("episode", ignoreCase = true) }
    }

    internal val completedMovies: List<CompletedTitleAggregate> by lazy {
        aggregateCompletedTitles(moviePlays, isMovie = true, watchedThresholdPercent = watchedThresholdPercent)
    }

    internal val completedShows: List<CompletedTitleAggregate> by lazy {
        aggregateCompletedTitles(episodePlays, isMovie = false, watchedThresholdPercent = watchedThresholdPercent)
    }
}

private val SOUTHERN_HEMISPHERE_PREFIXES =
    listOf(
        "Australia/",
        "Antarctica/",
        "America/Argentina/",
    )

private val SOUTHERN_HEMISPHERE_ZONES =
    setOf(
        "Pacific/Auckland",
        "Pacific/Chatham",
        "Pacific/Fiji",
        "Pacific/Tongatapu",
        "Pacific/Apia",
        "Pacific/Tahiti",
        "Pacific/Noumea",
        "Pacific/Port_Moresby",
        "Pacific/Norfolk",
        "America/Sao_Paulo",
        "America/Santiago",
        "America/Montevideo",
        "America/Asuncion",
        "America/La_Paz",
        "America/Lima",
        "America/Buenos_Aires",
        "America/Cordoba",
        "America/Mendoza",
        "America/Rio_Branco",
        "America/Manaus",
        "America/Cuiaba",
        "America/Fortaleza",
        "America/Recife",
        "America/Bahia",
        "Africa/Johannesburg",
        "Africa/Windhoek",
        "Africa/Maputo",
        "Africa/Harare",
        "Africa/Lusaka",
        "Africa/Gaborone",
        "Africa/Maseru",
        "Africa/Mbabane",
        "Africa/Luanda",
        "Indian/Antananarivo",
        "Indian/Mauritius",
        "Indian/Reunion",
        "Asia/Jakarta",
        "Asia/Makassar",
        "Asia/Jayapura",
        "Asia/Dili",
        "NZ",
        "NZ-CHAT",
        "Chile/Continental",
        "Brazil/East",
    )

private val EQUATORIAL_OR_NEUTRAL_ZONES =
    setOf(
        "UTC",
        "GMT",
        "Z",
        "Asia/Singapore",
        "Asia/Kuala_Lumpur",
        "Africa/Nairobi",
        "Africa/Kampala",
        "Africa/Kigali",
        "Africa/Lagos",
        "Africa/Accra",
        "America/Bogota",
        "America/Guayaquil",
        "America/Caracas",
        "America/Panama",
        "Pacific/Galapagos",
        "Indian/Maldives",
    )

private val NEUTRAL_ZONE_PREFIXES = listOf("Etc/", "UTC", "GMT", "+", "-")

fun inferHemisphere(timeZone: ZoneId?): Hemisphere {
    val id = timeZone?.id?.trim()?.takeIf { it.isNotEmpty() } ?: return Hemisphere.UNKNOWN
    if (id in EQUATORIAL_OR_NEUTRAL_ZONES || NEUTRAL_ZONE_PREFIXES.any { id.startsWith(it) }) {
        return Hemisphere.UNKNOWN
    }
    if (id in SOUTHERN_HEMISPHERE_ZONES || SOUTHERN_HEMISPHERE_PREFIXES.any { id.startsWith(it) }) {
        return Hemisphere.SOUTHERN
    }
    return if ('/' in id) Hemisphere.NORTHERN else Hemisphere.UNKNOWN
}

internal fun aggregateCompletedTitles(
    orderedPlays: List<PersonalPatternPlayRow>,
    isMovie: Boolean,
    watchedThresholdPercent: Int,
): List<CompletedTitleAggregate> {
    if (orderedPlays.isEmpty()) return emptyList()
    val grouped = LinkedHashMap<String, MutableList<PersonalPatternPlayRow>>()
    for (play in orderedPlays) {
        val key =
            if (isMovie) {
                normalizeMovieKey(play.title, play.year)
            } else {
                normalizeShowTitle(play.grandparentTitle, play.title).lowercase()
            }
        grouped.getOrPut(key) { ArrayList() } += play
    }
    val results = ArrayList<CompletedTitleAggregate>()
    for ((mediaKey, groupPlays) in grouped) {
        val completedPlays = groupPlays.count { it.isWatched }.toLong()
        val watchRatioBp = groupPlays.sumOf { watchRatioToBp(it.watchedDurationSec, it.durationMs, it.isWatched) }
        val eff = effectiveCompletions(completedPlays, watchRatioBp, watchedThresholdPercent)
        if (eff < 1L) continue
        val latest = groupPlays.last()
        val showTargetPlay =
            if (!isMovie) {
                groupPlays.lastOrNull { !it.grandparentRatingKey.isNullOrBlank() }
            } else {
                null
            }
        val resolvedServerId = showTargetPlay?.serverId ?: latest.serverId
        val resolvedRatingKey = showTargetPlay?.grandparentRatingKey?.trim() ?: latest.ratingKey
        val thumbPath = groupPlays.lastOrNull { !it.thumbPath.isNullOrBlank() }?.thumbPath
        val displayTitle =
            if (isMovie) {
                latest.title
            } else {
                normalizeShowTitle(latest.grandparentTitle, latest.title)
            }
        results +=
            CompletedTitleAggregate(
                mediaType = if (isMovie) "movie" else "show",
                mediaKey = mediaKey,
                serverId = resolvedServerId,
                ratingKey = resolvedRatingKey,
                title = displayTitle,
                year = if (isMovie) latest.year else null,
                thumbPath = thumbPath,
                plays = groupPlays,
                effectiveCompletions = eff,
                totalWatchDurationSec = groupPlays.sumOf { sanitizedWatchedDurationSec(it.watchedDurationSec, it.durationMs) },
                totalPauseDurationSec = groupPlays.sumOf { it.pausedDurationSec.coerceAtLeast(0).toLong() },
                maxDurationMs = groupPlays.maxOfOrNull { it.durationMs } ?: 0L,
                maxCompletionPercent = groupPlays.maxOfOrNull { it.completionPercent } ?: 0.0,
            )
    }
    return results
}

private class MutablePriorTitleBuilder(
    val mediaType: String,
    val mediaKey: String,
) {
    var latestCompletedAtMs: Long? = null
    val completedDates = HashSet<LocalDate>()
    val episodeProgressYears = HashSet<Int>()
    var maxSeason: Int? = null
    var maxEpisode: Int? = null

    fun recordCompleted(
        stoppedAtMs: Long,
        date: LocalDate,
    ) {
        val existing = latestCompletedAtMs
        if (existing == null || stoppedAtMs > existing) {
            latestCompletedAtMs = stoppedAtMs
        }
        completedDates += date
    }

    fun recordEpisodeProgress(
        year: Int,
        season: Int,
        episode: Int,
    ) {
        episodeProgressYears += year
        val prevS = maxSeason
        val prevE = maxEpisode
        val isNewer = prevS == null || prevE == null || season > prevS || (season == prevS && episode > prevE)
        if (isNewer) {
            maxSeason = season
            maxEpisode = episode
        }
    }

    fun build(): PriorTitlePatternSummary =
        PriorTitlePatternSummary(
            mediaType = mediaType,
            mediaKey = mediaKey,
            latestCompletedAtMs = latestCompletedAtMs,
            completedDates = completedDates,
            episodeProgressYears = episodeProgressYears,
            maxSeason = maxSeason,
            maxEpisode = maxEpisode,
        )
}

internal fun buildPriorHistorySummaryFromRows(
    priorPlays: List<PriorMediaPlayRow>,
    zone: ZoneId,
    enrichedMetadata: Map<MediaItemKey, EnrichedMediaMetadata>,
): PriorHistoryPatternSummary {
    if (priorPlays.isEmpty()) return PriorHistoryPatternSummary.EMPTY
    var completedMovies = 0
    var completedEpisodes = 0
    var totalWatchSec = 0L
    val watchSecByYear = HashMap<Int, Long>()
    val titles = HashMap<String, MutablePriorTitleBuilder>()
    val priorGenres = LinkedHashMap<String, List<String>>()

    for (play in priorPlays) {
        val isMusic = isMusicMediaType(play.mediaType)
        val isMovie = play.mediaType.equals("movie", ignoreCase = true)
        val isEpisode = play.mediaType.equals("episode", ignoreCase = true)
        val localDate = Instant.ofEpochMilli(play.stoppedAtMs).atZone(zone).toLocalDate()

        if (!isMusic) {
            val sec = sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
            totalWatchSec += sec
            if (sec > 0L) {
                watchSecByYear[localDate.year] = (watchSecByYear[localDate.year] ?: 0L) + sec
            }
            if (play.isWatched) {
                if (isMovie) completedMovies++ else if (isEpisode) completedEpisodes++
            }
        }

        if (isMovie || isEpisode) {
            recordPriorPlayTitleAndGenres(
                play = play,
                isMovie = isMovie,
                isEpisode = isEpisode,
                localDate = localDate,
                enrichedMetadata = enrichedMetadata,
                titles = titles,
                priorGenres = priorGenres,
            )
        }
    }

    return PriorHistoryPatternSummary(
        hasAnyPriorPlays = true,
        completedMovieCount = completedMovies,
        completedEpisodeCount = completedEpisodes,
        totalWatchedDurationSec = totalWatchSec,
        watchedDurationSecByYear = watchSecByYear,
        titlesByKey = titles.mapValues { (_, b) -> b.build() },
        priorGenresByTitle = priorGenres,
    )
}

@Suppress("LongParameterList")
private fun recordPriorPlayTitleAndGenres(
    play: PriorMediaPlayRow,
    isMovie: Boolean,
    isEpisode: Boolean,
    localDate: LocalDate,
    enrichedMetadata: Map<MediaItemKey, EnrichedMediaMetadata>,
    titles: MutableMap<String, MutablePriorTitleBuilder>,
    priorGenres: MutableMap<String, List<String>>,
) {
    val mediaType = if (isMovie) "movie" else "show"
    val mediaKey =
        if (isMovie) normalizeMovieKey(play.title, play.year) else normalizeShowTitle(play.grandparentTitle, play.title).lowercase()
    val fullKey = "$mediaType:$mediaKey"
    val builder = titles.getOrPut(fullKey) { MutablePriorTitleBuilder(mediaType, mediaKey) }
    if (play.isWatched) {
        builder.recordCompleted(play.stoppedAtMs, localDate)
        if (fullKey !in priorGenres && enrichedMetadata.isNotEmpty()) {
            resolvePriorRowGenres(play, enrichedMetadata)?.let { priorGenres[fullKey] = it }
        }
    }
    if (isEpisode) {
        val season = play.parentIndex ?: return
        val episode = play.mediaIndex ?: return
        if (season >= 0 && episode >= 0) {
            builder.recordEpisodeProgress(localDate.year, season, episode)
        }
    }
}

private fun resolvePriorRowGenres(
    play: PriorMediaPlayRow,
    enrichedMetadata: Map<MediaItemKey, EnrichedMediaMetadata>,
): List<String>? {
    val serverId = play.serverId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val meta =
        if (play.mediaType.equals("episode", ignoreCase = true)) {
            val gpKey = play.grandparentRatingKey?.trim()?.takeIf { it.isNotEmpty() }
            val gpMeta = gpKey?.let { enrichedMetadata[MediaItemKey(serverId, it)] }
            gpMeta ?: play.ratingKey?.trim()?.takeIf { it.isNotEmpty() }?.let { enrichedMetadata[MediaItemKey(serverId, it)] }
        } else {
            play.ratingKey?.trim()?.takeIf { it.isNotEmpty() }?.let { enrichedMetadata[MediaItemKey(serverId, it)] }
        }
    val cleaned = meta?.genres?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
    return cleaned.takeIf { it.isNotEmpty() }
}
