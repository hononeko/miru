package app.hononeko.miru.analytics.service

import app.hononeko.miru.analytics.http.ClientBreakdownItemDto
import app.hononeko.miru.analytics.http.DecisionBreakdownDto
import app.hononeko.miru.analytics.http.LibraryBreakdownDto
import app.hononeko.miru.analytics.http.PlatformStatDto
import app.hononeko.miru.analytics.http.PlayerPlatformStatDto
import app.hononeko.miru.analytics.http.RewatchedMediaStatDto
import app.hononeko.miru.analytics.http.TopMediaStatDto
import app.hononeko.miru.analytics.http.TopTrackStatDto
import app.hononeko.miru.analytics.http.WrappedMonthStatDto
import app.hononeko.miru.analytics.rollup.averageCompletionPercentFromBp
import app.hononeko.miru.analytics.rollup.normalizePlatformKey
import app.hononeko.miru.http.buildThumbUrl
import app.hononeko.miru.library.LibraryNormalizer
import app.hononeko.miru.persistence.model.ClientStatsGroup
import app.hononeko.miru.persistence.model.ClientStatsRow
import app.hononeko.miru.persistence.model.DailyUserRollupBucket
import app.hononeko.miru.persistence.model.DecisionRollupBucket
import app.hononeko.miru.persistence.model.DimensionCountDuration
import app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopTrackRollupCandidate
import java.time.LocalDate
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

internal fun utcEpochDay(epochMillis: Long): Long = Math.floorDiv(epochMillis, MILLIS_PER_DAY_UTC)

internal fun utcDayOfWeekIndex(epochDay: Long): Int =
    Math.floorMod(epochDay + EPOCH_THURSDAY_OFFSET, DAYS_PER_WEEK.toLong()).toInt()

internal fun utcHourOfDay(epochMillis: Long): Int =
    (Math.floorMod(epochMillis, MILLIS_PER_DAY_UTC) / MILLIS_PER_HOUR_UTC).toInt()

internal fun computeStatsPercent(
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
    val decisionBreakdown: DecisionBreakdownDto,
)

internal fun summarizeDecisions(
    decisions: List<DecisionRollupBucket>,
    metric: AnalyticsMetric,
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
                DecisionBreakdownDto(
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
                DecisionBreakdownDto(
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

    return DecisionSummary(
        totalPlays = totalPlays,
        totalWatchDurationSec = totalWatchDurationSec,
        completedPlays = completedPlays,
        averageCompletionPercent = averageCompletionPercentFromBp(completionBpSum, totalPlays),
        decisionBreakdown = decisionBreakdown,
    )
}

internal fun buildTopMediaDtos(
    candidates: List<TopMediaRollupCandidate>,
    availability: Map<Pair<String?, String>, Boolean> = emptyMap(),
    fallbackServerId: String? = null,
    includeViewerCounts: Boolean = false,
): List<TopMediaStatDto> =
    candidates.map { candidate ->
        val effectiveServerId = candidate.serverId ?: fallbackServerId
        TopMediaStatDto(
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
): List<TopTrackStatDto> =
    candidates.map { candidate ->
        val effectiveServerId = candidate.serverId ?: fallbackServerId
        TopTrackStatDto(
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
): List<RewatchedMediaStatDto> =
    candidates.map { candidate ->
        val effectiveServerId = candidate.serverId ?: fallbackServerId
        RewatchedMediaStatDto(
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
): List<PlatformStatDto> =
    platforms.entries
        .map { (platform, stats) ->
            val pct =
                when (metric) {
                    AnalyticsMetric.PLAYS -> computeStatsPercent(stats.playCount, totalPlays)
                    AnalyticsMetric.DURATION -> computeStatsPercent(stats.watchDurationSec, totalWatchDurationSec)
                }
            PlatformStatDto(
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
): List<PlayerPlatformStatDto> =
    playerPlatforms.entries
        .map { (pair, stats) ->
            val (player, platform) = pair
            val pct =
                when (metric) {
                    AnalyticsMetric.PLAYS -> computeStatsPercent(stats.playCount, totalPlays)
                    AnalyticsMetric.DURATION -> computeStatsPercent(stats.watchDurationSec, totalWatchDurationSec)
                }
            PlayerPlatformStatDto(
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
): List<LibraryBreakdownDto> {
    val grouped = LinkedHashMap<Triple<String, String?, String?>, CountDuration>()
    for ((keyPair, stats) in libraries) {
        val (serverId, sectionKey) = keyPair
        val title = sectionKey?.let { sectionTitleResolver(serverId, it) }?.trim()?.takeIf { it.isNotEmpty() }
        grouped.getOrPut(Triple(serverId, sectionKey, title)) { CountDuration() }.add(stats.playCount, stats.watchDurationSec)
    }
    return grouped.entries
        .map { (sectionTriple, stats) ->
            val (_, librarySectionKey, librarySectionTitle) = sectionTriple
            val pct =
                when (metric) {
                    AnalyticsMetric.PLAYS -> computeStatsPercent(stats.playCount, totalPlays)
                    AnalyticsMetric.DURATION -> computeStatsPercent(stats.watchDurationSec, totalWatchDurationSec)
                }
            LibraryBreakdownDto(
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
): List<ClientBreakdownItemDto> =
    clients.entries
        .map { (name, stats) ->
            val pct =
                when (metric) {
                    AnalyticsMetric.PLAYS -> computeStatsPercent(stats.playCount, totalPlays)
                    AnalyticsMetric.DURATION -> computeStatsPercent(stats.watchDurationSec, totalWatchDurationSec)
                }
            ClientBreakdownItemDto(
                name = name,
                playCount = stats.playCount,
                watchDurationSec = stats.watchDurationSec,
                percent = pct,
            )
        }.sortedWith(clientBreakdownComparator(metric))
        .take(TOP_MEDIA_CAP)

internal data class WrappedCalendarSummary(
    val playsByMonth: List<WrappedMonthStatDto>,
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
            WrappedMonthStatDto(
                month = idx + 1,
                monthName = name,
                playCount = monthCounts[idx],
                watchDurationSec = monthDurations[idx],
            )
        }
    val peakMonthComparator =
        when (metric) {
            AnalyticsMetric.PLAYS -> compareBy<WrappedMonthStatDto> { it.playCount }.thenBy { it.watchDurationSec }
            AnalyticsMetric.DURATION -> compareBy<WrappedMonthStatDto> { it.watchDurationSec }.thenBy { it.playCount }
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

    fun buildPlayers(metric: AnalyticsMetric): List<ClientBreakdownItemDto> =
        buildClientBreakdownList(players, totalPlays, totalWatchDurationSec, metric)

    fun buildPlatforms(metric: AnalyticsMetric): List<ClientBreakdownItemDto> =
        buildClientBreakdownList(platforms, totalPlays, totalWatchDurationSec, metric)

    fun buildVideoCodecs(metric: AnalyticsMetric): List<ClientBreakdownItemDto> =
        buildClientBreakdownList(videoCodecs, videoTotalPlays, videoTotalWatchDurationSec, metric)

    fun buildAudioCodecs(metric: AnalyticsMetric): List<ClientBreakdownItemDto> =
        buildClientBreakdownList(audioCodecs, totalPlays, totalWatchDurationSec, metric)

    fun buildTranscodeReasons(metric: AnalyticsMetric): List<ClientBreakdownItemDto> =
        buildClientBreakdownList(transcodeReasons, nonDirectTotalPlays, nonDirectTotalDuration, metric)
}

internal fun buildClientBreakdownList(
    buckets: Map<String, CountDuration>,
    totalPlays: Long,
    totalWatchDurationSec: Long,
    metric: AnalyticsMetric,
): List<ClientBreakdownItemDto> =
    buckets.entries
        .map { (name, stats) ->
            val pct =
                when (metric) {
                    AnalyticsMetric.PLAYS -> computeStatsPercent(stats.playCount, totalPlays)
                    AnalyticsMetric.DURATION -> computeStatsPercent(stats.watchDurationSec, totalWatchDurationSec)
                }
            ClientBreakdownItemDto(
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

private fun clientBreakdownComparator(metric: AnalyticsMetric): Comparator<ClientBreakdownItemDto> =
    when (metric) {
        AnalyticsMetric.PLAYS ->
            compareByDescending<ClientBreakdownItemDto> { it.playCount }
                .thenByDescending { it.watchDurationSec }
                .thenBy { it.name.lowercase() }
        AnalyticsMetric.DURATION ->
            compareByDescending<ClientBreakdownItemDto> { it.watchDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { it.name.lowercase() }
    }

private fun platformComparator(metric: AnalyticsMetric): Comparator<PlatformStatDto> =
    when (metric) {
        AnalyticsMetric.PLAYS ->
            compareByDescending<PlatformStatDto> { it.playCount }
                .thenByDescending { it.watchDurationSec }
                .thenBy { it.platform.lowercase() }
        AnalyticsMetric.DURATION ->
            compareByDescending<PlatformStatDto> { it.watchDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { it.platform.lowercase() }
    }

private fun playerPlatformComparator(metric: AnalyticsMetric): Comparator<PlayerPlatformStatDto> =
    when (metric) {
        AnalyticsMetric.PLAYS ->
            compareByDescending<PlayerPlatformStatDto> { it.playCount }
                .thenByDescending { it.watchDurationSec }
                .thenBy { it.player.lowercase() }
                .thenBy { it.platform.orEmpty().lowercase() }
        AnalyticsMetric.DURATION ->
            compareByDescending<PlayerPlatformStatDto> { it.watchDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { it.player.lowercase() }
                .thenBy { it.platform.orEmpty().lowercase() }
    }

private fun libraryComparator(metric: AnalyticsMetric): Comparator<LibraryBreakdownDto> =
    when (metric) {
        AnalyticsMetric.PLAYS ->
            compareByDescending<LibraryBreakdownDto> { it.playCount }
                .thenByDescending { it.watchDurationSec }
                .thenBy { (it.librarySectionTitle ?: it.librarySectionKey).orEmpty().lowercase() }
        AnalyticsMetric.DURATION ->
            compareByDescending<LibraryBreakdownDto> { it.watchDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { (it.librarySectionTitle ?: it.librarySectionKey).orEmpty().lowercase() }
    }
