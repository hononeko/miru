package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.analytics.rollup.MILLIS_PER_UTC_DAY
import app.hononeko.miru.analytics.rollup.rollupUtcDay
import app.hononeko.miru.persistence.model.MovieImportDayBucket
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow

private const val MAX_PATTERN_CARDS = 6
private const val MAX_CARDS_PER_FAMILY = 2
private const val INSTANT_WATCH_MAX_DAYS = 14L
private const val INSTANT_WATCH_MAX_MS = INSTANT_WATCH_MAX_DAYS * MILLIS_PER_UTC_DAY
private const val DUST_COLLECTOR_MIN_DAYS = 365L
private const val DUST_COLLECTOR_MIN_MS = DUST_COLLECTOR_MIN_DAYS * MILLIS_PER_UTC_DAY

/**
 * Surprise-scored Personal Wrapped Highlights & Patterns selection engine.
 *
 * Runs all registered [WrappedPatternDetector] instances against a [WrappedPatternContext], sorts candidates
 * by `surpriseScore DESC` (tie-broken deterministically by `id ASC`), enforces max [maxCards] total cards,
 * max [maxPerFamily] cards per [PatternFamily], and deduplicates media titles across cards.
 */
class WrappedPatternEngine(
    private val detectors: List<WrappedPatternDetector> = defaultDetectors(),
    private val maxCards: Int = MAX_PATTERN_CARDS,
    private val maxPerFamily: Int = MAX_CARDS_PER_FAMILY,
) {
    fun evaluate(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        if (ctx.plays.isEmpty() || maxCards <= 0) return emptyList()
        val allCandidates =
            detectors
                .flatMap { detector -> detector.detect(ctx) }
                .sortedWith(
                    compareByDescending<WrappedPatternCandidate> { it.surpriseScore }
                        .thenBy { it.id },
                )

        val selected = ArrayList<WrappedPatternCandidate>(maxCards)
        val familyCounts = HashMap<PatternFamily, Int>()
        val seenMediaKeys = HashSet<String>()

        for (candidate in allCandidates) {
            if (selected.size >= maxCards) break
            val familyCount = familyCounts[candidate.family] ?: 0
            if (familyCount >= maxPerFamily) continue
            val dedupeKey = candidate.resolvedDedupeKey()
            if (dedupeKey != null && dedupeKey in seenMediaKeys) continue

            selected += candidate
            familyCounts[candidate.family] = familyCount + 1
            if (dedupeKey != null) {
                seenMediaKeys += dedupeKey
            }
        }
        return selected
    }

    companion object {
        fun defaultDetectors(): List<WrappedPatternDetector> =
            listOf(
                AnnualRitualDetector,
                AllTimeMilestoneDetector,
                RecordYearPaceDetector,
                LongTimeNoSeeDetector,
                MultiYearSlowBurnDetector,
                DiscoveryRateDetector,
                PeakSeasonDetector,
                SeasonalFormatShiftDetector,
                OccasionSpikeDetector,
                InstantWatchDetector,
                MovieMarathonDetector,
                SeasonSpeedrunDetector,
                BusiestSingleDayDetector,
                SeasonFinisherDetector,
                MovieCompletionRateDetector,
                LongestUnbrokenDetector,
                MultiSittingEpicDetector,
                StreakAndDrySpellDetector,
                NightOwlDetector,
                ClockworkSlotDetector,
                DustCollectorDetector,
                FavoriteDecadeDetector,
                WidestTimeJumpDetector,
                DirectorObsessionDetector,
                SignatureGenreDetector,
                FrequentFaceDetector,
                StudioAffinityDetector,
                Cinema4KRatioDetector,
                DeviceLoyaltyDetector,
                AwayFromHomeDetector,
                DataStreamedDetector,
                YearBookendsDetector,
            )

        /**
         * Collects `(serverId, sectionKey, utcAddedDay)` buckets for movie plays that could trigger either
         * Instant Watch (<= 14d) or Dust Collector (>= 365d), so bulk-import checks stay bounded.
         */
        fun candidateBulkImportDayBuckets(plays: List<PersonalPatternPlayRow>): Set<MovieImportDayBucket> {
            if (plays.isEmpty()) return emptySet()
            val buckets = HashSet<MovieImportDayBucket>()
            for (play in plays) {
                if (!play.mediaType.equals("movie", ignoreCase = true)) continue
                val addedAtMs = play.addedAtMs ?: continue
                val sectionKey = play.cachedSectionKey?.takeIf { it.isNotBlank() } ?: continue
                val deltaMs = play.startedAtMs - addedAtMs
                if (deltaMs in 0L..INSTANT_WATCH_MAX_MS || deltaMs >= DUST_COLLECTOR_MIN_MS) {
                    buckets += MovieImportDayBucket(play.serverId, sectionKey, rollupUtcDay(addedAtMs))
                }
            }
            return buckets
        }
    }
}
