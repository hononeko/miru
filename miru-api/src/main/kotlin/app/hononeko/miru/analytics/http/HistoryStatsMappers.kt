@file:Suppress("TooManyFunctions")

package app.hononeko.miru.analytics.http

import app.hononeko.miru.analytics.service.ClientBreakdownItem
import app.hononeko.miru.analytics.service.ClientStats
import app.hononeko.miru.analytics.service.DailyMediaPlay
import app.hononeko.miru.analytics.service.DailyMediaResult
import app.hononeko.miru.analytics.service.DailyPlayStat
import app.hononeko.miru.analytics.service.DailyUserPlay
import app.hononeko.miru.analytics.service.DecisionBreakdown
import app.hononeko.miru.analytics.service.HeatmapCell
import app.hononeko.miru.analytics.service.HeatmapStats
import app.hononeko.miru.analytics.service.HistoryDetailResult
import app.hononeko.miru.analytics.service.HistoryFilterOptionsResult
import app.hononeko.miru.analytics.service.HistoryListResult
import app.hononeko.miru.analytics.service.LibraryBreakdown
import app.hononeko.miru.analytics.service.OverviewStats
import app.hononeko.miru.analytics.service.PersonalHighlights
import app.hononeko.miru.analytics.service.PlatformStat
import app.hononeko.miru.analytics.service.PlayerPlatformStat
import app.hononeko.miru.analytics.service.RewatchedMediaStat
import app.hononeko.miru.analytics.service.TopMediaStat
import app.hononeko.miru.analytics.service.TopTrackStat
import app.hononeko.miru.analytics.service.TranscodeAffectedFormat
import app.hononeko.miru.analytics.service.TranscodeCauseDetail
import app.hononeko.miru.analytics.service.TranscodeCauseItem
import app.hononeko.miru.analytics.service.TranscodeCauseTakeaway
import app.hononeko.miru.analytics.service.TranscodeCausesStats
import app.hononeko.miru.analytics.service.TranscodeClientCause
import app.hononeko.miru.analytics.service.UserStats
import app.hononeko.miru.analytics.service.WrappedFavoriteDecade
import app.hononeko.miru.analytics.service.WrappedHighlights
import app.hononeko.miru.analytics.service.WrappedInstantWatch
import app.hononeko.miru.analytics.service.WrappedLongestUnbroken
import app.hononeko.miru.analytics.service.WrappedMonthStat
import app.hononeko.miru.analytics.service.WrappedMovieMarathon
import app.hononeko.miru.analytics.service.WrappedNightOwl
import app.hononeko.miru.analytics.service.WrappedPattern
import app.hononeko.miru.analytics.service.WrappedPatternMediaRef
import app.hononeko.miru.analytics.service.WrappedStandoutPick
import app.hononeko.miru.analytics.service.WrappedStats

internal fun HistoryListResult.toResponse(): HistoryListResponse =
    HistoryListResponse(
        items =
            items.map { entry ->
                entry.record.toHistoryItemDto(
                    user = entry.user,
                    server = entry.server,
                    mediaAvailable = entry.mediaAvailable,
                    grandparentRatingKey = entry.grandparentRatingKey,
                )
            },
        page = page,
        pageSize = pageSize,
        totalCount = totalCount,
        totalPages = totalPages,
        nextCursor = nextCursor,
    )

internal fun HistoryFilterOptionsResult.toResponse(): HistoryFilterOptionsResponse =
    HistoryFilterOptionsResponse(players = players, platforms = platforms)

internal fun HistoryDetailResult.toResponse(): HistoryDetailResponse =
    record.toHistoryDetailResponse(
        user = user,
        server = server,
        mediaAvailable = mediaAvailable,
        grandparentRatingKey = grandparentRatingKey,
    )

internal fun DailyMediaPlay.toDto(): DailyMediaPlayDto =
    DailyMediaPlayDto(
        ratingKey = ratingKey,
        mediaType = mediaType,
        title = title,
        grandparentTitle = grandparentTitle,
        playCount = playCount,
        watchDurationSec = watchDurationSec,
        users = users,
        mediaAvailable = mediaAvailable,
        serverId = serverId,
    )

internal fun DailyUserPlay.toDto(): DailyUserPlayDto =
    DailyUserPlayDto(
        userId = userId,
        username = username,
        displayName = displayName,
        deactivated = deactivated,
        playCount = playCount,
        watchDurationSec = watchDurationSec,
    )

internal fun DailyPlayStat.toDto(): DailyPlayStatDto =
    DailyPlayStatDto(
        date = date,
        endDate = endDate,
        playCount = playCount,
        watchDurationSec = watchDurationSec,
        media = media.map { it.toDto() },
        users = users.map { it.toDto() },
    )

internal fun DailyMediaResult.toResponse(): DailyMediaResponse =
    DailyMediaResponse(
        date = date,
        timeZone = timeZone,
        metric = metric,
        media = media.map { it.toDto() },
    )

internal fun TopMediaStat.toDto(): TopMediaStatDto =
    TopMediaStatDto(
        ratingKey = ratingKey,
        title = title,
        playCount = playCount,
        watchDurationSec = watchDurationSec,
        thumbUrl = thumbUrl,
        mediaAvailable = mediaAvailable,
        completedPlayCount = completedPlayCount,
        uniqueViewers = uniqueViewers,
        year = year,
        serverId = serverId,
    )

internal fun TopTrackStat.toDto(): TopTrackStatDto =
    TopTrackStatDto(
        ratingKey = ratingKey,
        title = title,
        artist = artist,
        album = album,
        playCount = playCount,
        listenDurationSec = listenDurationSec,
        thumbUrl = thumbUrl,
        mediaAvailable = mediaAvailable,
        uniqueListeners = uniqueListeners,
        serverId = serverId,
    )

internal fun DecisionBreakdown.toDto(): DecisionBreakdownDto =
    DecisionBreakdownDto(
        directPlay = directPlay,
        directStream = directStream,
        transcode = transcode,
        hwTranscode = hwTranscode,
        total = total,
        directPlayPercent = directPlayPercent,
        directStreamPercent = directStreamPercent,
        transcodePercent = transcodePercent,
        hwTranscodePercent = hwTranscodePercent,
        audioTranscode = audioTranscode,
        audioTranscodePercent = audioTranscodePercent,
    )

internal fun PlatformStat.toDto(): PlatformStatDto =
    PlatformStatDto(
        platform = platform,
        playCount = playCount,
        watchDurationSec = watchDurationSec,
        percent = percent,
    )

internal fun PlayerPlatformStat.toDto(): PlayerPlatformStatDto =
    PlayerPlatformStatDto(
        player = player,
        platform = platform,
        playCount = playCount,
        watchDurationSec = watchDurationSec,
        percent = percent,
    )

internal fun LibraryBreakdown.toDto(): LibraryBreakdownDto =
    LibraryBreakdownDto(
        librarySectionKey = librarySectionKey,
        librarySectionTitle = librarySectionTitle,
        playCount = playCount,
        watchDurationSec = watchDurationSec,
        percent = percent,
    )

internal fun RewatchedMediaStat.toDto(): RewatchedMediaStatDto =
    RewatchedMediaStatDto(
        ratingKey = ratingKey,
        mediaType = mediaType,
        title = title,
        grandparentTitle = grandparentTitle,
        playCount = playCount,
        watchDurationSec = watchDurationSec,
        thumbUrl = thumbUrl,
        mediaAvailable = mediaAvailable,
        completedPlayCount = completedPlayCount,
        rewatchCount = rewatchCount,
        uniqueRewatchers = uniqueRewatchers,
        serverId = serverId,
    )

internal fun HeatmapCell.toDto(): HeatmapCellDto =
    HeatmapCellDto(
        date = date,
        dayOfWeek = dayOfWeek,
        dayName = dayName,
        hour = hour,
        playCount = playCount,
        watchDurationSec = watchDurationSec,
        fromMs = fromMs,
        toMs = toMs,
    )

internal fun HeatmapStats.toResponse(): HeatmapStatsResponse =
    HeatmapStatsResponse(
        range = range,
        fromMs = fromMs,
        timeZone = timeZone,
        totalPlays = totalPlays,
        totalWatchDurationSec = totalWatchDurationSec,
        maxCellPlays = maxCellPlays,
        maxCellWatchDurationSec = maxCellWatchDurationSec,
        peakDate = peakDate,
        peakDayName = peakDayName,
        peakHour = peakHour,
        cells = cells.map { it.toDto() },
    )

internal fun ClientBreakdownItem.toDto(): ClientBreakdownItemDto =
    ClientBreakdownItemDto(
        name = name,
        playCount = playCount,
        watchDurationSec = watchDurationSec,
        percent = percent,
    )

internal fun ClientStats.toResponse(): ClientStatsResponse =
    ClientStatsResponse(
        range = range,
        fromMs = fromMs,
        totalPlays = totalPlays,
        totalWatchDurationSec = totalWatchDurationSec,
        transcodeOrRemuxPlays = transcodeOrRemuxPlays,
        players = players.map { it.toDto() },
        platforms = platforms.map { it.toDto() },
        videoCodecs = videoCodecs.map { it.toDto() },
        audioCodecs = audioCodecs.map { it.toDto() },
        transcodeReasons = transcodeReasons.map { it.toDto() },
    )

internal fun TranscodeCauseTakeaway.toDto(): TranscodeCauseTakeawayDto =
    TranscodeCauseTakeawayDto(
        text = text,
        cause = cause,
        player = player,
        platform = platform,
    )

internal fun TranscodeCauseDetail.toDto(): TranscodeCauseDetailDto =
    TranscodeCauseDetailDto(
        label = label,
        playCount = playCount,
        watchDurationSec = watchDurationSec,
    )

internal fun TranscodeCauseItem.toDto(): TranscodeCauseItemDto =
    TranscodeCauseItemDto(
        cause = cause,
        label = label,
        playCount = playCount,
        watchDurationSec = watchDurationSec,
        percent = percent,
        hwCount = hwCount,
        swCount = swCount,
        topDetails = topDetails.map { it.toDto() },
        topPlayers = topPlayers,
    )

internal fun TranscodeClientCause.toDto(): TranscodeClientCauseDto =
    TranscodeClientCauseDto(
        player = player,
        platform = platform,
        cause = cause,
        causeLabel = causeLabel,
        playCount = playCount,
        watchDurationSec = watchDurationSec,
        percent = percent,
        topDetail = topDetail,
    )

internal fun TranscodeAffectedFormat.toDto(): TranscodeAffectedFormatDto =
    TranscodeAffectedFormatDto(
        kind = kind,
        format = format,
        playCount = playCount,
        watchDurationSec = watchDurationSec,
        percent = percent,
    )

internal fun TranscodeCausesStats.toResponse(): TranscodeCausesStatsResponse =
    TranscodeCausesStatsResponse(
        range = range,
        fromMs = fromMs,
        scope = scope,
        totalPlays = totalPlays,
        analyzedPlays = analyzedPlays,
        analyzedWatchDurationSec = analyzedWatchDurationSec,
        videoTranscodePlays = videoTranscodePlays,
        hwTranscodePlays = hwTranscodePlays,
        swTranscodePlays = swTranscodePlays,
        lightweightConversionPlays = lightweightConversionPlays,
        takeaways = takeaways.map { it.toDto() },
        causes = causes.map { it.toDto() },
        clientCauses = clientCauses.map { it.toDto() },
        affectedFormats = affectedFormats.map { it.toDto() },
    )

internal fun WrappedMonthStat.toDto(): WrappedMonthStatDto =
    WrappedMonthStatDto(
        month = month,
        monthName = monthName,
        playCount = playCount,
        watchDurationSec = watchDurationSec,
    )

internal fun WrappedStandoutPick.toDto(): WrappedStandoutPickDto =
    WrappedStandoutPickDto(
        ratingKey = ratingKey,
        title = title,
        year = year,
        thumbUrl = thumbUrl,
        mediaAvailable = mediaAvailable,
        reasonCode = reasonCode,
        watchDurationSec = watchDurationSec,
        arrivalDeltaHours = arrivalDeltaHours,
        pauseDurationSec = pauseDurationSec,
        sessionCount = sessionCount,
        completionPercent = completionPercent,
        serverId = serverId,
    )

internal fun WrappedInstantWatch.toDto(): WrappedInstantWatchDto =
    WrappedInstantWatchDto(
        ratingKey = ratingKey,
        title = title,
        year = year,
        thumbUrl = thumbUrl,
        mediaAvailable = mediaAvailable,
        arrivalDeltaSec = arrivalDeltaSec,
        addedAtMs = addedAtMs,
        startedAtMs = startedAtMs,
        serverId = serverId,
    )

internal fun WrappedLongestUnbroken.toDto(): WrappedLongestUnbrokenDto =
    WrappedLongestUnbrokenDto(
        ratingKey = ratingKey,
        title = title,
        year = year,
        thumbUrl = thumbUrl,
        mediaAvailable = mediaAvailable,
        durationSec = durationSec,
        watchDurationSec = watchDurationSec,
        pauseDurationSec = pauseDurationSec,
        completionPercent = completionPercent,
        serverId = serverId,
    )

internal fun WrappedMovieMarathon.toDto(): WrappedMovieMarathonDto =
    WrappedMovieMarathonDto(
        movieCount = movieCount,
        windowStartMs = windowStartMs,
        windowEndMs = windowEndMs,
        totalWatchDurationSec = totalWatchDurationSec,
        titles = titles,
    )

internal fun WrappedFavoriteDecade.toDto(): WrappedFavoriteDecadeDto =
    WrappedFavoriteDecadeDto(
        decade = decade,
        label = label,
        movieCount = movieCount,
        totalDatedMovies = totalDatedMovies,
        oldestYear = oldestYear,
        newestYear = newestYear,
    )

internal fun WrappedNightOwl.toDto(): WrappedNightOwlDto =
    WrappedNightOwlDto(
        ratingKey = ratingKey,
        title = title,
        year = year,
        thumbUrl = thumbUrl,
        mediaAvailable = mediaAvailable,
        stoppedAtMs = stoppedAtMs,
        localTime = localTime,
        timeZone = timeZone,
        serverId = serverId,
    )

internal fun WrappedHighlights.toDto(): WrappedHighlightsDto =
    WrappedHighlightsDto(
        standoutPick = standoutPick?.toDto(),
        instantWatch = instantWatch?.toDto(),
        longestUnbroken = longestUnbroken?.toDto(),
        movieMarathon = movieMarathon?.toDto(),
        favoriteDecade = favoriteDecade?.toDto(),
        nightOwl = nightOwl?.toDto(),
    )

internal fun WrappedPatternMediaRef.toDto(): WrappedPatternMediaRefDto =
    WrappedPatternMediaRefDto(
        serverId = serverId,
        ratingKey = ratingKey,
        mediaType = mediaType,
        title = title,
        year = year,
        thumbUrl = thumbUrl,
        thumbPath = thumbPath,
        mediaAvailable = mediaAvailable,
        primaryTranscodeCause = primaryTranscodeCause,
    )

internal fun WrappedPattern.toDto(): WrappedPatternDto =
    WrappedPatternDto(
        id = id,
        kind = kind,
        family = family,
        theme = theme,
        eyebrow = eyebrow,
        surpriseScore = surpriseScore,
        headline = headline,
        subtitle = subtitle,
        metricLabel = metricLabel,
        mediaRef = mediaRef?.toDto(),
    )

internal fun PersonalHighlights.toResponse(): PersonalHighlightsResponse =
    PersonalHighlightsResponse(
        window = window,
        windowKey = windowKey,
        title = title,
        theme = theme,
        isYearInReviewSeason = isYearInReviewSeason,
        yearInReviewYear = yearInReviewYear,
        patterns = patterns.map { it.toDto() },
        computedAtMs = computedAtMs,
    )

internal fun WrappedStats.toResponse(): WrappedStatsResponse =
    WrappedStatsResponse(
        year = year,
        userId = userId,
        accountId = accountId,
        username = username,
        displayName = displayName,
        totalPlays = totalPlays,
        totalWatchDurationSec = totalWatchDurationSec,
        completedPlays = completedPlays,
        averageCompletionPercent = averageCompletionPercent,
        longestBingeStreakDays = longestBingeStreakDays,
        activeDaysCount = activeDaysCount,
        uniqueMoviesCount = uniqueMoviesCount,
        uniqueShowsCount = uniqueShowsCount,
        uniqueTracksCount = uniqueTracksCount,
        totalMusicPlays = totalMusicPlays,
        totalListenDurationSec = totalListenDurationSec,
        peakMonth = peakMonth,
        peakDayOfWeek = peakDayOfWeek,
        topMovies = topMovies.map { it.toDto() },
        topShows = topShows.map { it.toDto() },
        topTracks = topTracks.map { it.toDto() },
        mostRewatched = mostRewatched.map { it.toDto() },
        topPlatforms = topPlatforms.map { it.toDto() },
        topClients = topClients.map { it.toDto() },
        decisionBreakdown = decisionBreakdown.toDto(),
        playsByMonth = playsByMonth.map { it.toDto() },
        topMoviesRankingMode = topMoviesRankingMode,
        highlights = highlights?.toDto(),
        patterns = patterns?.map { it.toDto() },
        timeZone = timeZone,
    )

internal fun OverviewStats.toResponse(): OverviewStatsResponse =
    OverviewStatsResponse(
        range = range,
        fromMs = fromMs,
        timeZone = timeZone,
        granularity = granularity,
        totalPlays = totalPlays,
        totalWatchDurationSec = totalWatchDurationSec,
        activeUsers = activeUsers,
        playsPerDay = playsPerDay.map { it.toDto() },
        topMovies = topMovies.map { it.toDto() },
        topShows = topShows.map { it.toDto() },
        topChannels = topChannels.map { it.toDto() },
        decisionBreakdown = decisionBreakdown.toDto(),
    )

internal fun UserStats.toResponse(): UserStatsResponse =
    UserStatsResponse(
        userId = userId,
        accountId = accountId,
        username = username,
        displayName = displayName,
        range = range,
        fromMs = fromMs,
        timeZone = timeZone,
        granularity = granularity,
        totalPlays = totalPlays,
        totalWatchDurationSec = totalWatchDurationSec,
        averageCompletionPercent = averageCompletionPercent,
        completedPlays = completedPlays,
        longestBingeStreakDays = longestBingeStreakDays,
        maxDailyPlays = maxDailyPlays,
        playsPerDay = playsPerDay.map { it.toDto() },
        topMovies = topMovies.map { it.toDto() },
        topShows = topShows.map { it.toDto() },
        topChannels = topChannels.map { it.toDto() },
        mostRewatched = mostRewatched.map { it.toDto() },
        decisionBreakdown = decisionBreakdown.toDto(),
        topPlatforms = topPlatforms.map { it.toDto() },
        topPlayerPlatforms = topPlayerPlatforms.map { it.toDto() },
        libraryBreakdown = libraryBreakdown.map { it.toDto() },
    )
