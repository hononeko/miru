package app.hononeko.miru.analytics.service

import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.analytics.rollup.averageCompletionPercentFromBp
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.buildThumbUrl
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.normalizePlatformKey
import app.hononeko.miru.library.LibraryNormalizer
import app.hononeko.miru.persistence.model.ClientStatsGroup
import app.hononeko.miru.persistence.model.ClientStatsRow
import app.hononeko.miru.persistence.model.DailyUserRollupBucket
import app.hononeko.miru.persistence.model.DecisionRollupBucket
import app.hononeko.miru.persistence.model.DimensionCountDuration
import app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopTrackRollupCandidate
import arrow.core.Either
import arrow.core.raise.either
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlin.math.roundToLong

private const val MILLIS_PER_DAY_UTC = 86_400_000L
private const val MILLIS_PER_HOUR_UTC = 3_600_000L
private const val EPOCH_THURSDAY_OFFSET = 3L
private const val DAYS_PER_WEEK = 7
private const val TOP_MEDIA_CAP = 10
private const val PERCENT_SCALE_FACTOR = 100.0
private const val ROUND_SCALE_FACTOR = 100.0
private const val MIN_NONZERO_PERCENT = 0.01

private val UTC_DAY_NAMES = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
private val UTC_MONTH_NAMES = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
private val COPY_STREAM_DECISIONS = setOf("copy", "direct_stream", "directstream")

fun utcEpochDay(epochMillis: Long): Long = Math.floorDiv(epochMillis, MILLIS_PER_DAY_UTC)

internal fun utcDayOfWeekIndex(epochDay: Long): Int =
    Math.floorMod(epochDay + EPOCH_THURSDAY_OFFSET, DAYS_PER_WEEK.toLong()).toInt()

fun utcHourOfDay(epochMillis: Long): Int =
    (Math.floorMod(epochMillis, MILLIS_PER_DAY_UTC) / MILLIS_PER_HOUR_UTC).toInt()

fun computeStatsPercent(
    part: Long,
    total: Long,
): Double {
    if (total <= 0L || part <= 0L) return 0.0
    val rounded = ((part * PERCENT_SCALE_FACTOR / total) * ROUND_SCALE_FACTOR).roundToLong() / ROUND_SCALE_FACTOR
    return rounded.coerceAtLeast(MIN_NONZERO_PERCENT)
}

internal fun computeLongestStreakFromEpochDays(epochDays: Set<Long>): Int {
    if (epochDays.isEmpty()) return 0
    val sorted = epochDays.sorted()
    var longest = 1
    var current = 1
    for (idx in 1 until sorted.size) {
        if (sorted[idx] == sorted[idx - 1] + 1L) {
            current++
            if (current > longest) {
                longest = current
            }
        } else {
            current = 1
        }
    }
    return longest
}

internal class CountDuration(
    var playCount: Long = 0L,
    var watchDurationSec: Long = 0L,
) {
    fun add(durationSec: Long) {
        playCount++
        watchDurationSec += durationSec
    }

    fun add(
        plays: Long,
        durationSec: Long,
    ) {
        playCount += plays
        watchDurationSec += durationSec
    }
}

internal data class DecisionSummary(
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
    val completedPlays: Long,
    val averageCompletionPercent: Double,
    val decisionBreakdown: DecisionBreakdown,
)

internal fun summarizeDecisions(
    decisions: List<DecisionRollupBucket>,
    metric: AnalyticsMetric,
    completionExcludedPlays: Long = 0L,
): DecisionSummary {
    var totalPlays = 0L
    var totalWatchDurationSec = 0L
    var completedPlays = 0L
    var completionBpSum = 0L
    var directPlay = 0L
    var directStream = 0L
    var transcode = 0L
    var hwTranscode = 0L
    var audioTranscode = 0L
    var directPlayDurationSec = 0L
    var directStreamDurationSec = 0L
    var transcodeDurationSec = 0L
    var hwTranscodeDurationSec = 0L
    var audioTranscodeDurationSec = 0L

    for (bucket in decisions) {
        totalPlays += bucket.playCount
        totalWatchDurationSec += bucket.watchDurationSec
        completedPlays += bucket.completedPlays
        completionBpSum += bucket.completionPercentBp
        when (bucket.streamDecision.lowercase()) {
            "direct_play" -> {
                directPlay += bucket.playCount
                directPlayDurationSec += bucket.watchDurationSec
            }
            "direct_stream" -> {
                directStream += bucket.playCount
                directStreamDurationSec += bucket.watchDurationSec
            }
            "audio_transcode" -> {
                transcode += bucket.playCount
                transcodeDurationSec += bucket.watchDurationSec
                audioTranscode += bucket.playCount
                audioTranscodeDurationSec += bucket.watchDurationSec
            }
            "transcode" -> {
                transcode += bucket.playCount
                transcodeDurationSec += bucket.watchDurationSec
                if (bucket.hwTranscode) {
                    hwTranscode += bucket.playCount
                    hwTranscodeDurationSec += bucket.watchDurationSec
                }
            }
        }
    }

    val decisionBreakdown =
        when (metric) {
            AnalyticsMetric.PLAYS ->
                DecisionBreakdown(
                    directPlay = directPlay,
                    directStream = directStream,
                    transcode = transcode,
                    hwTranscode = hwTranscode,
                    audioTranscode = audioTranscode,
                    total = totalPlays,
                    directPlayPercent = computeStatsPercent(directPlay, totalPlays),
                    directStreamPercent = computeStatsPercent(directStream, totalPlays),
                    transcodePercent = computeStatsPercent(transcode, totalPlays),
                    hwTranscodePercent = computeStatsPercent(hwTranscode, totalPlays),
                    audioTranscodePercent = computeStatsPercent(audioTranscode, totalPlays),
                )
            AnalyticsMetric.DURATION ->
                DecisionBreakdown(
                    directPlay = directPlay,
                    directStream = directStream,
                    transcode = transcode,
                    hwTranscode = hwTranscode,
                    audioTranscode = audioTranscode,
                    total = totalPlays,
                    directPlayPercent = computeStatsPercent(directPlayDurationSec, totalWatchDurationSec),
                    directStreamPercent = computeStatsPercent(directStreamDurationSec, totalWatchDurationSec),
                    transcodePercent = computeStatsPercent(transcodeDurationSec, totalWatchDurationSec),
                    hwTranscodePercent = computeStatsPercent(hwTranscodeDurationSec, totalWatchDurationSec),
                    audioTranscodePercent = computeStatsPercent(audioTranscodeDurationSec, totalWatchDurationSec),
                )
        }

    val completionPlays = (totalPlays - completionExcludedPlays).coerceAtLeast(0L)
    return DecisionSummary(
        totalPlays = totalPlays,
        totalWatchDurationSec = totalWatchDurationSec,
        completedPlays = completedPlays,
        averageCompletionPercent = averageCompletionPercentFromBp(completionBpSum, completionPlays).coerceIn(0.0, 100.0),
        decisionBreakdown = decisionBreakdown,
    )
}

internal fun buildTopMediaDtos(
    candidates: List<TopMediaRollupCandidate>,
    availability: Map<Pair<String?, String>, Boolean> = emptyMap(),
    fallbackServerId: String? = null,
    includeViewerCounts: Boolean = false,
): List<TopMediaStat> =
    candidates.map { candidate ->
        val effectiveServerId = candidate.serverId ?: fallbackServerId
        TopMediaStat(
            ratingKey = candidate.ratingKey,
            title = candidate.title,
            playCount = candidate.playCount,
            watchDurationSec = candidate.watchDurationSec,
            thumbUrl = buildThumbUrl(candidate.ratingKey, candidate.thumbPath, effectiveServerId),
            mediaAvailable = availability[effectiveServerId to candidate.ratingKey],
            completedPlayCount = candidate.completedPlayCount,
            uniqueViewers = if (includeViewerCounts) candidate.uniqueViewers else null,
            year = candidate.year,
            serverId = effectiveServerId,
        )
    }

internal fun buildTopTrackDtos(
    candidates: List<TopTrackRollupCandidate>,
    availability: Map<Pair<String?, String>, Boolean> = emptyMap(),
    fallbackServerId: String? = null,
    includeListenerCounts: Boolean = false,
): List<TopTrackStat> =
    candidates.map { candidate ->
        val effectiveServerId = candidate.serverId ?: fallbackServerId
        TopTrackStat(
            ratingKey = candidate.ratingKey,
            title = candidate.title,
            artist = candidate.artist,
            album = candidate.album,
            playCount = candidate.playCount,
            listenDurationSec = candidate.listenDurationSec,
            thumbUrl = buildThumbUrl(candidate.ratingKey, candidate.thumbPath, effectiveServerId),
            mediaAvailable = availability[effectiveServerId to candidate.ratingKey],
            uniqueListeners = if (includeListenerCounts) candidate.uniqueListeners else null,
            serverId = effectiveServerId,
        )
    }

internal fun buildMostRewatchedDtos(
    candidates: List<RewatchedMediaRollupCandidate>,
    availability: Map<Pair<String?, String>, Boolean> = emptyMap(),
    fallbackServerId: String? = null,
    includeViewerCounts: Boolean = false,
): List<RewatchedMediaStat> =
    candidates.map { candidate ->
        val effectiveServerId = candidate.serverId ?: fallbackServerId
        RewatchedMediaStat(
            ratingKey = candidate.ratingKey,
            mediaType = candidate.mediaType,
            title = candidate.title,
            grandparentTitle = candidate.grandparentTitle,
            playCount = candidate.playCount,
            watchDurationSec = candidate.watchDurationSec,
            thumbUrl = buildThumbUrl(candidate.ratingKey, candidate.thumbPath, effectiveServerId),
            mediaAvailable = availability[effectiveServerId to candidate.ratingKey],
            completedPlayCount = candidate.completedPlayCount,
            rewatchCount = candidate.rewatchCount,
            uniqueRewatchers = if (includeViewerCounts) candidate.uniqueRewatchers else null,
            serverId = effectiveServerId,
        )
    }

internal fun buildTopPlatformsFromRollup(
    platforms: Map<String, DimensionCountDuration>,
    totalPlays: Long,
    totalWatchDurationSec: Long,
    metric: AnalyticsMetric,
): List<PlatformStat> =
    platforms.entries
        .map { (platform, stats) ->
            val pct =
                when (metric) {
                    AnalyticsMetric.PLAYS -> computeStatsPercent(stats.playCount, totalPlays)
                    AnalyticsMetric.DURATION -> computeStatsPercent(stats.watchDurationSec, totalWatchDurationSec)
                }
            PlatformStat(
                platform = platform,
                playCount = stats.playCount,
                watchDurationSec = stats.watchDurationSec,
                percent = pct,
            )
        }.sortedWith(platformComparator(metric))
        .take(TOP_MEDIA_CAP)

internal fun buildTopPlayerPlatformsFromRollup(
    playerPlatforms: Map<Pair<String, String?>, DimensionCountDuration>,
    totalPlays: Long,
    totalWatchDurationSec: Long,
    metric: AnalyticsMetric,
): List<PlayerPlatformStat> =
    playerPlatforms.entries
        .map { (pair, stats) ->
            val (player, platform) = pair
            val pct =
                when (metric) {
                    AnalyticsMetric.PLAYS -> computeStatsPercent(stats.playCount, totalPlays)
                    AnalyticsMetric.DURATION -> computeStatsPercent(stats.watchDurationSec, totalWatchDurationSec)
                }
            PlayerPlatformStat(
                player = player,
                platform = platform,
                playCount = stats.playCount,
                watchDurationSec = stats.watchDurationSec,
                percent = pct,
            )
        }.sortedWith(playerPlatformComparator(metric))
        .take(TOP_MEDIA_CAP)

internal fun buildLibraryBreakdownFromRollup(
    libraries: Map<Pair<String, String?>, DimensionCountDuration>,
    totalPlays: Long,
    totalWatchDurationSec: Long,
    metric: AnalyticsMetric,
    sectionTitleResolver: (serverId: String, sectionKey: String) -> String? = { _, _ -> null },
): List<LibraryBreakdown> {
    val grouped = LinkedHashMap<Triple<String, String?, String?>, CountDuration>()
    var libraryTotalPlays = 0L
    var libraryTotalWatchDurationSec = 0L
    for ((keyPair, stats) in libraries) {
        val (serverId, sectionKey) = keyPair
        val title = sectionKey?.let { sectionTitleResolver(serverId, it) }?.trim()?.takeIf { it.isNotEmpty() }
        grouped.getOrPut(Triple(serverId, sectionKey, title)) { CountDuration() }.add(stats.playCount, stats.watchDurationSec)
        libraryTotalPlays += stats.playCount
        libraryTotalWatchDurationSec += stats.watchDurationSec
    }
    val effectiveTotalPlays = if (libraryTotalPlays > 0L) libraryTotalPlays else totalPlays
    val effectiveTotalWatchSec = if (libraryTotalWatchDurationSec > 0L) libraryTotalWatchDurationSec else totalWatchDurationSec
    return grouped.entries
        .map { (sectionTriple, stats) ->
            val (_, librarySectionKey, librarySectionTitle) = sectionTriple
            val pct =
                when (metric) {
                    AnalyticsMetric.PLAYS -> computeStatsPercent(stats.playCount, effectiveTotalPlays)
                    AnalyticsMetric.DURATION -> computeStatsPercent(stats.watchDurationSec, effectiveTotalWatchSec)
                }
            LibraryBreakdown(
                librarySectionKey = librarySectionKey,
                librarySectionTitle = librarySectionTitle,
                playCount = stats.playCount,
                watchDurationSec = stats.watchDurationSec,
                percent = pct,
            )
        }.sortedWith(libraryComparator(metric))
}

internal fun buildTopClientsFromRollup(
    clients: Map<String, DimensionCountDuration>,
    totalPlays: Long,
    totalWatchDurationSec: Long,
    metric: AnalyticsMetric,
): List<ClientBreakdownItem> =
    clients.entries
        .map { (name, stats) ->
            val pct =
                when (metric) {
                    AnalyticsMetric.PLAYS -> computeStatsPercent(stats.playCount, totalPlays)
                    AnalyticsMetric.DURATION -> computeStatsPercent(stats.watchDurationSec, totalWatchDurationSec)
                }
            ClientBreakdownItem(
                name = name,
                playCount = stats.playCount,
                watchDurationSec = stats.watchDurationSec,
                percent = pct,
            )
        }.sortedWith(clientBreakdownComparator(metric))
        .take(TOP_MEDIA_CAP)

internal data class WrappedCalendarSummary(
    val playsByMonth: List<WrappedMonthStat>,
    val peakMonth: String?,
    val peakDayOfWeek: String?,
    val activeDaysCount: Int,
    val longestBingeStreakDays: Int,
)

internal fun summarizeWrappedCalendar(
    dailyBuckets: List<DailyUserRollupBucket>,
    metric: AnalyticsMetric,
): WrappedCalendarSummary {
    val monthCounts = LongArray(UTC_MONTH_NAMES.size)
    val monthDurations = LongArray(UTC_MONTH_NAMES.size)
    val dowCounts = LongArray(DAYS_PER_WEEK)
    val dowDurations = LongArray(DAYS_PER_WEEK)
    val activeDays = HashSet<Long>(dailyBuckets.size)

    for (bucket in dailyBuckets) {
        if (bucket.playCount <= 0L) continue
        activeDays += bucket.utcDay
        val monthIdx = (LocalDate.ofEpochDay(bucket.utcDay).monthValue - 1).coerceIn(0, UTC_MONTH_NAMES.lastIndex)
        monthCounts[monthIdx] += bucket.playCount
        monthDurations[monthIdx] += bucket.watchDurationSec

        val dayIdx = utcDayOfWeekIndex(bucket.utcDay)
        dowCounts[dayIdx] += bucket.playCount
        dowDurations[dayIdx] += bucket.watchDurationSec
    }

    val playsByMonth =
        UTC_MONTH_NAMES.mapIndexed { idx, name ->
            WrappedMonthStat(
                month = idx + 1,
                monthName = name,
                playCount = monthCounts[idx],
                watchDurationSec = monthDurations[idx],
            )
        }
    val peakMonthComparator =
        when (metric) {
            AnalyticsMetric.PLAYS -> compareBy<WrappedMonthStat> { it.playCount }.thenBy { it.watchDurationSec }
            AnalyticsMetric.DURATION -> compareBy<WrappedMonthStat> { it.watchDurationSec }.thenBy { it.playCount }
        }
    val peakMonth = playsByMonth.filter { it.playCount > 0L }.maxWithOrNull(peakMonthComparator)?.monthName

    var bestDowIdx = 0
    for (idx in 1 until DAYS_PER_WEEK) {
        val isHigher =
            when (metric) {
                AnalyticsMetric.PLAYS ->
                    dowCounts[idx] > dowCounts[bestDowIdx] ||
                        (dowCounts[idx] == dowCounts[bestDowIdx] && dowDurations[idx] > dowDurations[bestDowIdx])
                AnalyticsMetric.DURATION ->
                    dowDurations[idx] > dowDurations[bestDowIdx] ||
                        (dowDurations[idx] == dowDurations[bestDowIdx] && dowCounts[idx] > dowCounts[bestDowIdx])
            }
        if (isHigher) bestDowIdx = idx
    }
    val peakDayOfWeek = if (dowCounts[bestDowIdx] > 0L) UTC_DAY_NAMES[bestDowIdx] else null

    return WrappedCalendarSummary(
        playsByMonth = playsByMonth,
        peakMonth = peakMonth,
        peakDayOfWeek = peakDayOfWeek,
        activeDaysCount = activeDays.size,
        longestBingeStreakDays = computeLongestStreakFromEpochDays(activeDays),
    )
}

internal class ClientStatsAccumulator {
    var totalPlays: Long = 0L
        private set
    var totalWatchDurationSec: Long = 0L
        private set
    var nonDirectTotalPlays: Long = 0L
        private set
    var nonDirectTotalDuration: Long = 0L
        private set
    private var videoTotalPlays: Long = 0L
    private var videoTotalWatchDurationSec: Long = 0L

    private val players = HashMap<String, CountDuration>()
    private val platforms = HashMap<String, CountDuration>()
    private val videoCodecs = HashMap<String, CountDuration>()
    private val audioCodecs = HashMap<String, CountDuration>()
    private val transcodeReasons = HashMap<String, CountDuration>()

    /** Counts [ClientStatsGroup.playCount] plays that all read alike, as if each had been recorded on its own. */
    fun record(group: ClientStatsGroup) {
        val row = group.client
        val plays = group.playCount
        val duration = group.watchDurationSec
        totalPlays += plays
        totalWatchDurationSec += duration

        val playerKey =
            (row.playerProduct?.takeIf { it.isNotBlank() } ?: row.playerName?.takeIf { it.isNotBlank() } ?: "Unknown")
                .ifBlank { "Unknown" }
        players.getOrPut(playerKey) { CountDuration() }.add(plays, duration)

        val platformKey = normalizePlatformKey(row.playerPlatform, row.playerProduct, row.playerName)
        platforms.getOrPut(platformKey) { CountDuration() }.add(plays, duration)

        val isTrack = row.mediaType?.trim()?.equals("track", ignoreCase = true) == true
        if (!isTrack || !row.videoCodec.isNullOrBlank()) {
            videoTotalPlays += plays
            videoTotalWatchDurationSec += duration
            val videoCodecKey = LibraryNormalizer.normalizeCodec(row.videoCodec).ifBlank { "Unknown" }
            videoCodecs.getOrPut(videoCodecKey) { CountDuration() }.add(plays, duration)
        }

        val audioCodecKey = LibraryNormalizer.normalizeCodec(row.audioCodec).ifBlank { "Unknown" }
        audioCodecs.getOrPut(audioCodecKey) { CountDuration() }.add(plays, duration)

        val reasons = describeConversions(row)
        if (reasons.isNotEmpty()) {
            nonDirectTotalPlays += plays
            nonDirectTotalDuration += duration
            for (reason in reasons) {
                transcodeReasons.getOrPut(reason) { CountDuration() }.add(plays, duration)
            }
        }
    }

    fun buildPlayers(metric: AnalyticsMetric): List<ClientBreakdownItem> =
        buildClientBreakdownList(players, totalPlays, totalWatchDurationSec, metric)

    fun buildPlatforms(metric: AnalyticsMetric): List<ClientBreakdownItem> =
        buildClientBreakdownList(platforms, totalPlays, totalWatchDurationSec, metric)

    fun buildVideoCodecs(metric: AnalyticsMetric): List<ClientBreakdownItem> =
        buildClientBreakdownList(videoCodecs, videoTotalPlays, videoTotalWatchDurationSec, metric)

    fun buildAudioCodecs(metric: AnalyticsMetric): List<ClientBreakdownItem> =
        buildClientBreakdownList(audioCodecs, totalPlays, totalWatchDurationSec, metric)

    fun buildTranscodeReasons(metric: AnalyticsMetric): List<ClientBreakdownItem> =
        buildClientBreakdownList(transcodeReasons, nonDirectTotalPlays, nonDirectTotalDuration, metric)
}

internal fun buildClientBreakdownList(
    buckets: Map<String, CountDuration>,
    totalPlays: Long,
    totalWatchDurationSec: Long,
    metric: AnalyticsMetric,
): List<ClientBreakdownItem> =
    buckets.entries
        .map { (name, stats) ->
            val pct =
                when (metric) {
                    AnalyticsMetric.PLAYS -> computeStatsPercent(stats.playCount, totalPlays)
                    AnalyticsMetric.DURATION -> computeStatsPercent(stats.watchDurationSec, totalWatchDurationSec)
                }
            ClientBreakdownItem(
                name = name,
                playCount = stats.playCount,
                watchDurationSec = stats.watchDurationSec,
                percent = pct,
            )
        }.sortedWith(clientBreakdownComparator(metric))
        .take(TOP_MEDIA_CAP)

/**
 * Names what a non-Direct-Play session changed, such as "Subtitle Burn-in", "Video HEVC → H.264",
 * "Audio TRUEHD → AAC" or "Container MKV → MPEGTS". Returns an empty list for Direct Play.
 */
private fun describeConversions(row: ClientStatsRow): List<String> {
    val streamDec = row.streamDecision.trim().lowercase()
    val videoDec = row.videoDecision?.trim()?.lowercase()
    val audioDec = row.audioDecision?.trim()?.lowercase()
    val subtitleDec = row.subtitleDecision?.trim()?.lowercase()
    val isTrack = row.mediaType?.trim()?.equals("track", ignoreCase = true) == true

    val isVideoTranscode = videoDec == "transcode"
    val isAudioTranscode = audioDec == "transcode"
    val isVideoCopy = videoDec in COPY_STREAM_DECISIONS
    val isAudioCopy = audioDec in COPY_STREAM_DECISIONS
    val burnsSubtitles = subtitleDec == "burn" && (isVideoTranscode || streamDec == "transcode")
    val transcodesSubtitles = subtitleDec == "transcode" && streamDec != "direct_play"

    val labels = mutableListOf<String>()
    if (burnsSubtitles) {
        labels += "Subtitle Burn-in"
    } else if (transcodesSubtitles) {
        labels += "Subtitle Transcode"
    }
    if (isVideoTranscode) {
        val from = knownCodec(row.videoCodec)
        val to = knownCodec(row.transcodeVideoCodec)
        val codecChanged = from != null && to != null && from != to
        if (!burnsSubtitles || codecChanged) {
            labels += describeCodecChange("Video", from, to)
        }
    }
    if (isAudioTranscode) {
        labels += describeCodecChange("Audio", knownCodec(row.audioCodec), knownCodec(row.transcodeAudioCodec))
    }
    if (labels.isEmpty()) {
        when {
            streamDec == "direct_stream" || isVideoCopy || isAudioCopy ->
                labels += describeContainerChange(row.container, row.transcodeContainer)
            streamDec == "transcode" && isTrack ->
                labels += describeCodecChange("Audio", knownCodec(row.audioCodec), knownCodec(row.transcodeAudioCodec))
            streamDec == "transcode" -> labels += "Video Transcode"
        }
    }
    return labels
}

private fun describeCodecChange(
    kind: String,
    from: String?,
    to: String?,
): String =
    when {
        from != null && to != null && from != to -> "$kind $from → $to"
        from != null && to != null -> "$kind Re-encode ($to)"
        to != null -> "$kind → $to"
        else -> "$kind Transcode"
    }

private fun knownCodec(raw: String?): String? =
    raw
        ?.takeIf { it.isNotBlank() && it.trim() != "*" }
        ?.let(LibraryNormalizer::normalizeCodec)
        ?.takeIf { !it.equals("unknown", ignoreCase = true) }

private fun describeContainerChange(
    sourceContainer: String?,
    targetContainer: String?,
): String {
    val from = sourceContainer?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
    val to = targetContainer?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
    return if (from != null && to != null && from != to) "Container $from → $to" else "Container Remux"
}

private fun clientBreakdownComparator(metric: AnalyticsMetric): Comparator<ClientBreakdownItem> =
    when (metric) {
        AnalyticsMetric.PLAYS ->
            compareByDescending<ClientBreakdownItem> { it.playCount }
                .thenByDescending { it.watchDurationSec }
                .thenBy { it.name.lowercase() }
        AnalyticsMetric.DURATION ->
            compareByDescending<ClientBreakdownItem> { it.watchDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { it.name.lowercase() }
    }

private fun platformComparator(metric: AnalyticsMetric): Comparator<PlatformStat> =
    when (metric) {
        AnalyticsMetric.PLAYS ->
            compareByDescending<PlatformStat> { it.playCount }
                .thenByDescending { it.watchDurationSec }
                .thenBy { it.platform.lowercase() }
        AnalyticsMetric.DURATION ->
            compareByDescending<PlatformStat> { it.watchDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { it.platform.lowercase() }
    }

private fun playerPlatformComparator(metric: AnalyticsMetric): Comparator<PlayerPlatformStat> =
    when (metric) {
        AnalyticsMetric.PLAYS ->
            compareByDescending<PlayerPlatformStat> { it.playCount }
                .thenByDescending { it.watchDurationSec }
                .thenBy { it.player.lowercase() }
                .thenBy { it.platform.orEmpty().lowercase() }
        AnalyticsMetric.DURATION ->
            compareByDescending<PlayerPlatformStat> { it.watchDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { it.player.lowercase() }
                .thenBy { it.platform.orEmpty().lowercase() }
    }

private fun libraryComparator(metric: AnalyticsMetric): Comparator<LibraryBreakdown> =
    when (metric) {
        AnalyticsMetric.PLAYS ->
            compareByDescending<LibraryBreakdown> { it.playCount }
                .thenByDescending { it.watchDurationSec }
                .thenBy { (it.librarySectionTitle ?: it.librarySectionKey).orEmpty().lowercase() }
        AnalyticsMetric.DURATION ->
            compareByDescending<LibraryBreakdown> { it.watchDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { (it.librarySectionTitle ?: it.librarySectionKey).orEmpty().lowercase() }
    }

private const val HEATMAP_HOURS_IN_DAY = 24

internal suspend fun computeHeatmapStatsHelper(
    analyticsQueryRepository: AnalyticsQueryRepository,
    scopeSupport: AnalyticsScopeSupport,
    clock: () -> Long,
    principal: MiruPrincipal,
    rangeRaw: String?,
    userId: String?,
    metricRaw: String?,
    serverId: String?,
    tzRaw: String?,
): Either<MiruError, HeatmapStats> =
    either {
        val (rangeLabel, days) = parseHeatmapRange(rangeRaw).bind()
        val metric = parseMetric(metricRaw).bind()
        val effectiveZone = scopeSupport.resolveCallerTimeZone(principal, tzRaw).bind() ?: ZoneOffset.UTC
        val normalizedServerId = scopeSupport.resolveServerId(serverId).bind()
        val scopedUserIds = scopeSupport.resolveScopedStatsUserIds(principal, userId).bind()

        val todayLocal = Instant.ofEpochMilli(clock()).atZone(effectiveZone).toLocalDate()
        val firstLocalDate = todayLocal.minusDays((days - 1).toLong())
        val fromMs = firstLocalDate.atStartOfDay(effectiveZone).toInstant().toEpochMilli()
        val toMs = todayLocal.plusDays(1).atStartOfDay(effectiveZone).toInstant().toEpochMilli() - 1L

        val playMatrix = Array(days) { LongArray(HEATMAP_HOURS_IN_DAY) }
        val durationMatrix = Array(days) { LongArray(HEATMAP_HOURS_IN_DAY) }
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

        val cells = ArrayList<HeatmapCell>(days * HEATMAP_HOURS_IN_DAY)
        var maxCellPlays = 0L
        var maxCellWatchDurationSec = 0L
        var peakCell: HeatmapCell? = null

        for (day in 0 until days) {
            val localDate = firstLocalDate.plusDays(day.toLong())
            val date = localDate.toString()
            val dayOfWeek = localDate.dayOfWeek.value - 1
            for (hour in 0 until HEATMAP_HOURS_IN_DAY) {
                val cellPlays = playMatrix[day][hour]
                val cellDuration = durationMatrix[day][hour]
                val (cellFromMs, cellToMs) = localHourBoundsMs(localDate, hour, effectiveZone)
                val cell =
                    HeatmapCell(
                        date = date,
                        dayOfWeek = dayOfWeek,
                        dayName = UTC_DAY_NAMES[dayOfWeek],
                        hour = hour,
                        playCount = cellPlays,
                        watchDurationSec = cellDuration,
                        fromMs = cellFromMs,
                        toMs = cellToMs,
                    )
                cells += cell
                if (cellPlays > maxCellPlays) maxCellPlays = cellPlays
                if (cellDuration > maxCellWatchDurationSec) maxCellWatchDurationSec = cellDuration
                if (isHigherHeatmapPeak(cell, peakCell, metric)) peakCell = cell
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
