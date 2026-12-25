package app.hononeko.miru.http

import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.analytics.http.ClientStatsResponse
import app.hononeko.miru.analytics.http.HeatmapStatsResponse
import app.hononeko.miru.analytics.http.OverviewStatsResponse
import app.hononeko.miru.analytics.http.PersonalHighlightsResponse
import app.hononeko.miru.analytics.http.TranscodeCausesStatsResponse
import app.hononeko.miru.analytics.http.UserStatsResponse
import app.hononeko.miru.analytics.http.WrappedStatsResponse
import app.hononeko.miru.analytics.http.toResponse
import app.hononeko.miru.analytics.service.ClientBreakdownItem
import app.hononeko.miru.analytics.service.ClientStats
import app.hononeko.miru.analytics.service.DailyMediaPlay
import app.hononeko.miru.analytics.service.DailyPlayStat
import app.hononeko.miru.analytics.service.DailyUserPlay
import app.hononeko.miru.analytics.service.DecisionBreakdown
import app.hononeko.miru.analytics.service.HeatmapCell
import app.hononeko.miru.analytics.service.HeatmapStats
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
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.library.LibraryStorageRoi
import app.hononeko.miru.library.SectionStorageRoi
import app.hononeko.miru.library.SectionStorageRoiSummary
import app.hononeko.miru.library.StorageRoiQualityTier
import app.hononeko.miru.persistence.port.isUniqueConstraintError
import app.hononeko.miru.persistence.model.GuardrailMode
import app.hononeko.miru.persistence.model.GuardrailRuleType
import app.hononeko.miru.persistence.model.TerminationAuditAction
import app.hononeko.miru.persistence.model.TerminationAuditSource
import app.hononeko.miru.persistence.model.WebhookDeliveryStatus
import app.hononeko.miru.persistence.model.WebhookServerScope
import app.hononeko.miru.service.AdminServerStatus
import app.hononeko.miru.service.AdminServersListResult
import app.hononeko.miru.service.ConnectMediaServerResult
import app.hononeko.miru.service.DisconnectServerResult
import app.hononeko.miru.service.GuardrailRuleItem
import app.hononeko.miru.service.GuardrailRulesListResult
import app.hononeko.miru.service.JellyfinQuickConnectPollResult
import app.hononeko.miru.service.JellyfinQuickConnectStartResult
import app.hononeko.miru.service.JellyfinQuickConnectState
import app.hononeko.miru.service.MediaServerSummary
import app.hononeko.miru.service.MediaServersListResult
import app.hononeko.miru.service.PlexConnectionOption
import app.hononeko.miru.service.PlexDiscoveredServerItem
import app.hononeko.miru.service.PlexDiscoveredServersResult
import app.hononeko.miru.service.PlexOAuthPinState
import app.hononeko.miru.service.PlexOAuthPollResult
import app.hononeko.miru.service.PlexOAuthStartResult
import app.hononeko.miru.service.PlexSelectServerResult
import app.hononeko.miru.service.ReleaseInfo
import app.hononeko.miru.service.RemoveServerResult
import app.hononeko.miru.service.ServerDataSummary
import app.hononeko.miru.service.SystemUpdateStatus
import app.hononeko.miru.service.TerminateStreamResult
import app.hononeko.miru.service.TerminationAuditEntry
import app.hononeko.miru.service.TerminationAuditListResult
import app.hononeko.miru.service.WebhookDeliveriesListResult
import app.hononeko.miru.service.WebhookDeliveryItem
import app.hononeko.miru.service.WebhookTargetItem
import app.hononeko.miru.service.WebhookTargetsListResult
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe

class DtoMapperParityTest :
    FunSpec({
        val sampleDecisions =
            DecisionBreakdown(
                directPlay = 8L,
                directStream = 1L,
                transcode = 1L,
                hwTranscode = 1L,
                total = 10L,
                directPlayPercent = 80.0,
                directStreamPercent = 10.0,
                transcodePercent = 10.0,
                hwTranscodePercent = 10.0,
                audioTranscode = 0L,
                audioTranscodePercent = 0.0,
            )

        val sampleDaily =
            DailyPlayStat(
                date = "2026-04-01",
                endDate = "2026-04-07",
                playCount = 2L,
                watchDurationSec = 3600L,
                media =
                    listOf(
                        DailyMediaPlay(
                            ratingKey = "rk-1",
                            mediaType = "movie",
                            title = "Arrival",
                            playCount = 1L,
                            watchDurationSec = 1800L,
                            users = listOf("alice"),
                            mediaAvailable = true,
                            serverId = "srv-1",
                        ),
                    ),
                users =
                    listOf(
                        DailyUserPlay(
                            userId = "u-1",
                            username = "alice",
                            displayName = "Alice",
                            deactivated = false,
                            playCount = 2L,
                            watchDurationSec = 3600L,
                        ),
                    ),
            )

        val sampleTopMedia =
            TopMediaStat(
                ratingKey = "rk-1",
                title = "Arrival",
                playCount = 3L,
                watchDurationSec = 7200L,
                thumbUrl = "/api/v1/media/rk-1/thumb?serverId=srv-1",
                mediaAvailable = true,
                completedPlayCount = 2L,
                uniqueViewers = 2,
                year = 2016,
                serverId = "srv-1",
            )

        val sampleRewatched =
            RewatchedMediaStat(
                ratingKey = "rk-1",
                mediaType = "movie",
                title = "Arrival",
                playCount = 3L,
                watchDurationSec = 7200L,
                thumbUrl = "/api/v1/media/rk-1/thumb?serverId=srv-1",
                mediaAvailable = true,
                completedPlayCount = 3L,
                rewatchCount = 2L,
                uniqueRewatchers = 1,
                serverId = "srv-1",
            )

        val samplePattern =
            WrappedPattern(
                id = "pat-1",
                kind = "late_night",
                family = "habit",
                theme = "midnight",
                eyebrow = "Habit",
                surpriseScore = 0.9,
                headline = "Night watcher",
                subtitle = "After midnight",
                metricLabel = "4 plays",
                mediaRef =
                    WrappedPatternMediaRef(
                        serverId = "srv-1",
                        ratingKey = "rk-1",
                        mediaType = "movie",
                        title = "Arrival",
                        year = 2016,
                        thumbUrl = "/api/v1/media/rk-1/thumb?serverId=srv-1",
                        thumbPath = "/library/metadata/rk-1/thumb/1",
                        mediaAvailable = true,
                        primaryTranscodeCause = null,
                    ),
            )

        test("cached analytics domain models serialize identically to HTTP wire DTOs") {
            val overview =
                OverviewStats(
                    range = "30d",
                    fromMs = 1_000L,
                    timeZone = "UTC",
                    granularity = "day",
                    totalPlays = 10L,
                    totalWatchDurationSec = 36_000L,
                    activeUsers = 2,
                    playsPerDay = listOf(sampleDaily),
                    topMovies = listOf(sampleTopMedia),
                    topShows = emptyList(),
                    decisionBreakdown = sampleDecisions,
                )
            MiruJson.encodeToString(OverviewStats.serializer(), overview) shouldBe
                MiruJson.encodeToString(OverviewStatsResponse.serializer(), overview.toResponse())

            val userStats =
                UserStats(
                    userId = "u-1",
                    accountId = "acc-1",
                    username = "alice",
                    displayName = "Alice",
                    range = "30d",
                    fromMs = 1_000L,
                    totalPlays = 10L,
                    totalWatchDurationSec = 36_000L,
                    averageCompletionPercent = 95.0,
                    completedPlays = 9L,
                    longestBingeStreakDays = 3,
                    maxDailyPlays = 4,
                    playsPerDay = listOf(sampleDaily),
                    topMovies = listOf(sampleTopMedia),
                    topShows = emptyList(),
                    mostRewatched = listOf(sampleRewatched),
                    decisionBreakdown = sampleDecisions,
                    topPlatforms = listOf(PlatformStat("tvOS", 10L, 36_000L, 100.0)),
                    topPlayerPlatforms = listOf(PlayerPlatformStat("Plex", "tvOS", 10L, 36_000L, 100.0)),
                    libraryBreakdown = listOf(LibraryBreakdown("1", "Movies", 10L, 36_000L, 100.0)),
                )
            MiruJson.encodeToString(UserStats.serializer(), userStats) shouldBe
                MiruJson.encodeToString(UserStatsResponse.serializer(), userStats.toResponse())

            val heatmap =
                HeatmapStats(
                    range = "7d",
                    fromMs = 1_000L,
                    timeZone = "UTC",
                    totalPlays = 1L,
                    totalWatchDurationSec = 1800L,
                    maxCellPlays = 1L,
                    maxCellWatchDurationSec = 1800L,
                    peakDate = "2026-04-01",
                    peakDayName = "Wed",
                    peakHour = 21,
                    cells = listOf(HeatmapCell("2026-04-01", 3, "Wed", 21, 1L, 1800L, 1000L, 4600L)),
                )
            MiruJson.encodeToString(HeatmapStats.serializer(), heatmap) shouldBe
                MiruJson.encodeToString(HeatmapStatsResponse.serializer(), heatmap.toResponse())

            val clientStats =
                ClientStats(
                    range = "30d",
                    fromMs = 1_000L,
                    totalPlays = 10L,
                    totalWatchDurationSec = 36_000L,
                    transcodeOrRemuxPlays = 2L,
                    players = listOf(ClientBreakdownItem("Plex", 10L, 36_000L, 100.0)),
                    platforms = listOf(ClientBreakdownItem("tvOS", 10L, 36_000L, 100.0)),
                    videoCodecs = listOf(ClientBreakdownItem("hevc", 10L, 36_000L, 100.0)),
                    audioCodecs = listOf(ClientBreakdownItem("eac3", 10L, 36_000L, 100.0)),
                    transcodeReasons = listOf(ClientBreakdownItem("subtitle_burn", 1L, 1800L, 50.0)),
                )
            MiruJson.encodeToString(ClientStats.serializer(), clientStats) shouldBe
                MiruJson.encodeToString(ClientStatsResponse.serializer(), clientStats.toResponse())

            val transcodeCauses =
                TranscodeCausesStats(
                    range = "30d",
                    fromMs = 1_000L,
                    scope = "video_transcode",
                    totalPlays = 10L,
                    analyzedPlays = 2L,
                    analyzedWatchDurationSec = 3600L,
                    videoTranscodePlays = 2L,
                    hwTranscodePlays = 1L,
                    swTranscodePlays = 1L,
                    lightweightConversionPlays = 1L,
                    takeaways = listOf(TranscodeCauseTakeaway("PGS burn-in", "subtitle_burn", "Plex", "Web")),
                    causes =
                        listOf(
                            TranscodeCauseItem(
                                cause = "subtitle_burn",
                                label = "Subtitle burn-in",
                                playCount = 2L,
                                watchDurationSec = 3600L,
                                percent = 100.0,
                                hwCount = 1L,
                                swCount = 1L,
                                topDetails = listOf(TranscodeCauseDetail("PGS", 2L, 3600L)),
                                topPlayers = listOf("Plex"),
                            ),
                        ),
                    clientCauses =
                        listOf(
                            TranscodeClientCause("Plex", "Web", "subtitle_burn", "Subtitle burn-in", 2L, 3600L, 100.0, "PGS"),
                        ),
                    affectedFormats = listOf(TranscodeAffectedFormat("subtitle", "PGS", 2L, 3600L, 100.0)),
                )
            MiruJson.encodeToString(TranscodeCausesStats.serializer(), transcodeCauses) shouldBe
                MiruJson.encodeToString(TranscodeCausesStatsResponse.serializer(), transcodeCauses.toResponse())

            val wrapped =
                WrappedStats(
                    year = 2026,
                    userId = "u-1",
                    accountId = "acc-1",
                    username = "alice",
                    displayName = "Alice",
                    totalPlays = 10L,
                    totalWatchDurationSec = 36_000L,
                    completedPlays = 9L,
                    averageCompletionPercent = 95.0,
                    longestBingeStreakDays = 3,
                    activeDaysCount = 5,
                    uniqueMoviesCount = 4,
                    uniqueShowsCount = 2,
                    uniqueTracksCount = 1,
                    totalMusicPlays = 1L,
                    totalListenDurationSec = 240L,
                    peakMonth = "Apr",
                    peakDayOfWeek = "Wed",
                    topMovies = listOf(sampleTopMedia),
                    topShows = emptyList(),
                    topTracks = listOf(TopTrackStat("t-1", "Song", "Artist", "Album", 1L, 240L, null, true, 1, "srv-1")),
                    mostRewatched = listOf(sampleRewatched),
                    topPlatforms = listOf(PlatformStat("tvOS", 10L, 36_000L, 100.0)),
                    topClients = listOf(ClientBreakdownItem("Plex", 10L, 36_000L, 100.0)),
                    decisionBreakdown = sampleDecisions,
                    playsByMonth = listOf(WrappedMonthStat(4, "Apr", 10L, 36_000L)),
                    topMoviesRankingMode = "watches",
                    highlights =
                        WrappedHighlights(
                            standoutPick =
                                WrappedStandoutPick(
                                    "rk-1", "Arrival", 2016, null, true, "instant_watch", 7200L, 2.5, 0L, 1, 100.0, "srv-1",
                                ),
                            instantWatch = WrappedInstantWatch("rk-1", "Arrival", 2016, null, true, 3600L, 1000L, 4600L, "srv-1"),
                            longestUnbroken =
                                WrappedLongestUnbroken("rk-1", "Arrival", 2016, null, true, 7200L, 7200L, 0L, 100.0, "srv-1"),
                            movieMarathon = WrappedMovieMarathon(2, 1000L, 20_000L, 14_400L, listOf("Arrival", "Dune")),
                            favoriteDecade = WrappedFavoriteDecade(2010, "2010s", 3, 4, 2010, 2019),
                            nightOwl = WrappedNightOwl("rk-1", "Arrival", 2016, null, true, 50_000L, "02:15", "UTC", "srv-1"),
                        ),
                    patterns = listOf(samplePattern),
                    timeZone = "UTC",
                )
            MiruJson.encodeToString(WrappedStats.serializer(), wrapped) shouldBe
                MiruJson.encodeToString(WrappedStatsResponse.serializer(), wrapped.toResponse())

            val highlights =
                PersonalHighlights(
                    window = "evergreen",
                    windowKey = "2026-W14",
                    title = "Your highlights",
                    theme = "default",
                    isYearInReviewSeason = false,
                    yearInReviewYear = 2025,
                    patterns = listOf(samplePattern),
                    computedAtMs = 1_000L,
                )
            MiruJson.encodeToString(PersonalHighlights.serializer(), highlights) shouldBe
                MiruJson.encodeToString(PersonalHighlightsResponse.serializer(), highlights.toResponse())

            val tier =
                StorageRoiQualityTier(
                    tier = "4K",
                    itemCount = 5,
                    sizeBytes = 100_000L,
                    sizeSharePercent = 100.0,
                    watchDurationSec = 3600L,
                    watchSharePercent = 100.0,
                    playCount = 2L,
                    watchHoursPerTiB = 10.0,
                    activeSizeBytes = 50_000L,
                    archiveSizeBytes = 25_000L,
                    neverPlayedSizeBytes = 25_000L,
                    dormantSizeBytes = 50_000L,
                    activePercent = 50.0,
                    archivePercent = 25.0,
                    neverPlayedPercent = 25.0,
                    directVideoPlayCount = 1L,
                    videoTranscodePlayCount = 1L,
                    downscaledPlayCount = 0L,
                    videoTranscodePercent = 50.0,
                    downscaledPercent = 0.0,
                )
            val sectionSummary =
                SectionStorageRoiSummary(
                    serverId = "srv-1",
                    serverName = "Home",
                    serverType = "plex",
                    sectionKey = "1",
                    title = "Movies",
                    sectionType = "movie",
                    itemCount = 5,
                    totalSizeBytes = 100_000L,
                    watchDurationSec = 3600L,
                    playCount = 2L,
                    watchHoursPerTiB = 10.0,
                    activeSizeBytes = 50_000L,
                    archiveSizeBytes = 25_000L,
                    neverPlayedSizeBytes = 25_000L,
                    dormantSizeBytes = 50_000L,
                    activePercent = 50.0,
                    archivePercent = 25.0,
                    neverPlayedPercent = 25.0,
                )
            val libraryRoi =
                LibraryStorageRoi(
                    range = "365d",
                    totalSizeBytes = 100_000L,
                    itemCount = 5,
                    watchDurationSec = 3600L,
                    playCount = 2L,
                    watchHoursPerTiB = 10.0,
                    activeSizeBytes = 50_000L,
                    archiveSizeBytes = 25_000L,
                    neverPlayedSizeBytes = 25_000L,
                    dormantSizeBytes = 50_000L,
                    activePercent = 50.0,
                    archivePercent = 25.0,
                    neverPlayedPercent = 25.0,
                    sections = listOf(sectionSummary),
                    qualityTiers = listOf(tier),
                )
            MiruJson.encodeToString(LibraryStorageRoi.serializer(), libraryRoi) shouldBe
                MiruJson.encodeToString(LibraryStorageRoiResponse.serializer(), libraryRoi.toResponse())

            val sectionRoi =
                SectionStorageRoi(
                    range = "365d",
                    serverId = "srv-1",
                    serverName = "Home",
                    serverType = "plex",
                    sectionKey = "1",
                    title = "Movies",
                    sectionType = "movie",
                    itemCount = 5,
                    totalSizeBytes = 100_000L,
                    watchDurationSec = 3600L,
                    playCount = 2L,
                    watchHoursPerTiB = 10.0,
                    activeSizeBytes = 50_000L,
                    archiveSizeBytes = 25_000L,
                    neverPlayedSizeBytes = 25_000L,
                    dormantSizeBytes = 50_000L,
                    activePercent = 50.0,
                    archivePercent = 25.0,
                    neverPlayedPercent = 25.0,
                    qualityTiers = listOf(tier),
                )
            MiruJson.encodeToString(SectionStorageRoi.serializer(), sectionRoi) shouldBe
                MiruJson.encodeToString(SectionStorageRoiResponse.serializer(), sectionRoi.toResponse())
        }

        test("service result and command mappers preserve all fields across core HTTP DTOs") {
            val update =
                SystemUpdateStatus(
                    currentVersion = "1.0.0",
                    updateAvailable = true,
                    latestRelease = ReleaseInfo("1.1.0", "v1.1.0", "v1.1.0", "Notes", "https://github.com/hononeko/miru/releases", 10L),
                    checkedAtMs = 20L,
                ).toResponse()
            update.latestRelease?.version shouldBe "1.1.0"

            JellyfinQuickConnectState.entries.forEach { state ->
                state.toDto().name shouldBe state.name
            }
            JellyfinQuickConnectStartResult("a1", "1234", "JF", "10.10", 50L).toResponse().attemptId shouldBe "a1"
            JellyfinQuickConnectPollResult("a1", JellyfinQuickConnectState.AUTHORIZED, 50L, serverId = "s1")
                .toResponse()
                .serverId shouldBe "s1"

            PlexOAuthPinState.entries.forEach { state ->
                state.toDto().name shouldBe state.name
            }
            PlexOAuthStartResult(1L, "https://app.plex.tv", 50L).toResponse().pinId shouldBe 1L
            PlexOAuthPollResult(1L, PlexOAuthPinState.AUTHORIZED, 50L).toResponse().status shouldBe PlexOAuthPinStatus.AUTHORIZED
            PlexDiscoveredServersResult(
                pinId = 1L,
                servers =
                    listOf(
                        PlexDiscoveredServerItem(
                            name = "Home",
                            machineId = "m1",
                            owned = true,
                            presence = true,
                            connections = listOf(PlexConnectionOption("http://plex:32400", "http", true, false, false)),
                        ),
                    ),
            ).toResponse().servers.single().connections.single().uri shouldBe "http://plex:32400"
            PlexSelectServerResult("s1", "home", true, true, "Home", "m1", "http://plex:32400", CredentialSource.STORED_ENCRYPTED)
                .toResponse()
                .slug shouldBe "home"

            MediaServersListResult(
                listOf(MediaServerSummary("s1", "home", "Home", "plex", true, true, true, "connected")),
            ).toResponse().servers.single().id shouldBe "s1"
            AdminServersListResult(
                servers =
                    listOf(
                        AdminServerStatus(
                            id = "s1",
                            name = "Home",
                            serverType = "plex",
                            configured = true,
                            credentialSource = CredentialSource.STORED_ENCRYPTED,
                            reachable = true,
                            websocketEnabled = true,
                            websocketState = "connected",
                            dataSummary = ServerDataSummary(1L, 2L, 3L),
                        ),
                    ),
                activeCount = 1,
            ).toResponse().servers.single().dataSummary?.plays shouldBe 1L
            ConnectMediaServerRequest("plex", "http://plex:32400", "secret").toCommand().toString().contains("secret").shouldBeFalse()
            ConnectMediaServerResult("s1", "home", "Home", "plex", "m1", "http://plex:32400", null, true, true)
                .toResponse()
                .serverId shouldBe "s1"
            DisconnectServerResult("s1", "Home", "plex", true, 0, true).toResponse().disconnected.shouldBeTrue()
            RemoveServerResult("s1", "Home", "plex", true, 1L, 2L, 3L).toResponse().deletedPlays shouldBe 1L

            TerminateStreamResult("sess-1", "k1", "reason", "aud-1", 100L).toResponse().auditEventId shouldBe "aud-1"
            GuardrailRulesListResult(
                listOf(
                    GuardrailRuleItem(
                        ruleType = GuardrailRuleType.TRANSCODE_4K,
                        mode = GuardrailMode.ENFORCE,
                        message = "msg",
                        defaultMessage = "default",
                        isOverridden = true,
                    ),
                ),
            ).toResponse().rules.single().mode shouldBe GuardrailMode.ENFORCE
            UpdateGuardrailRuleRequest(GuardrailMode.WARN, 15, "warn").toCommand().threshold shouldBe 15
            TerminationAuditListResult(
                items =
                    listOf(
                        TerminationAuditEntry(
                            id = "a1",
                            createdAtMs = 1L,
                            sessionId = "s1",
                            source = TerminationAuditSource.MANUAL,
                            action = TerminationAuditAction.TERMINATED,
                            actorName = "admin",
                            mediaTitle = "Movie",
                            reason = "stop",
                        ),
                    ),
                totalCount = 1L,
                limit = 25,
                offset = 0,
            ).toResponse().items.single().id shouldBe "a1"

            WebhookTargetsListResult(
                targets =
                    listOf(
                        WebhookTargetItem(
                            id = "w1",
                            name = "Hook",
                            url = "https://example.com/hook",
                            enabled = true,
                            subscribedEvents = listOf("playback.started"),
                            hasSigningSecret = false,
                            hasAuthHeader = false,
                            cooldownSeconds = 0,
                            concurrentStreamThreshold = 2,
                            bufferingSpikeThreshold = 3,
                            bufferingWindowSeconds = 60,
                            transcode4kOnly = false,
                            createdAtMs = 1L,
                            updatedAtMs = 2L,
                        ),
                    ),
                encryptionKeyConfigured = true,
            ).toResponse().targets.single().id shouldBe "w1"
            CreateWebhookTargetRequest(
                name = "Hook",
                url = "https://example.com/hook",
                subscribedEvents = listOf("playback.started"),
                signingSecret = "super-secret",
                authHeaderValue = "bearer-secret",
            ).toCommand().toString().let { rendered ->
                rendered.contains("super-secret").shouldBeFalse()
                rendered.contains("bearer-secret").shouldBeFalse()
            }
            UpdateWebhookTargetRequest(name = "Renamed", signingSecret = "s").toCommand().toString().contains("=s").shouldBeFalse()
            TestWebhookDraftRequest(url = "https://example.com/hook", serverScope = WebhookServerScope.ALL)
                .toCommand()
                .serverScope shouldBe WebhookServerScope.ALL
            WebhookDeliveriesListResult(
                items =
                    listOf(
                        WebhookDeliveryItem(
                            id = "d1",
                            targetId = "w1",
                            targetName = "Hook",
                            eventId = "e1",
                            eventType = "playback.started",
                            status = WebhookDeliveryStatus.DELIVERED,
                            attemptCount = 1,
                            createdAtMs = 1L,
                        ),
                    ),
                totalCount = 1L,
                limit = 25,
                offset = 0,
            ).toResponse().items.single().id shouldBe "d1"

            isUniqueConstraintError(MiruError.PersistenceError("op", "err", isUniqueViolation = true)).shouldBeTrue()
            isUniqueConstraintError(
                MiruError.PersistenceError("op", "err", cause = RuntimeException("UNIQUE constraint failed: users.id")),
            ).shouldBeTrue()
            isUniqueConstraintError(
                MiruError.PersistenceError("op", "err", cause = RuntimeException("duplicate key value violates unique constraint")),
            ).shouldBeTrue()
            isUniqueConstraintError(MiruError.PersistenceError("op", "err", cause = RuntimeException("other"))).shouldBeFalse()
        }
    })
