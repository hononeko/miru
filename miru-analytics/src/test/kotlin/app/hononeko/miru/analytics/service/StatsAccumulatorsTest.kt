package app.hononeko.miru.analytics.service

import app.hononeko.miru.persistence.model.ClientStatsGroup
import app.hononeko.miru.persistence.model.ClientStatsRow
import app.hononeko.miru.persistence.model.DecisionRollupBucket
import app.hononeko.miru.persistence.model.TopTrackRollupCandidate
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class StatsAccumulatorsTest :
    FunSpec({
        test("UTC epoch day, day-of-week, and hour arithmetic match java.time across leap years and pre-epoch timestamps") {
            val timestamps =
                listOf(
                    "1969-12-31T23:59:59Z",
                    "1970-01-01T00:00:00Z",
                    "1970-01-04T12:30:00Z",
                    "1970-01-05T00:00:01Z",
                    "2024-02-29T18:45:10Z",
                    "2026-04-13T20:05:00Z",
                    "2026-12-31T23:59:59Z",
                )
            for (iso in timestamps) {
                val instant = Instant.parse(iso)
                val zdt = instant.atZone(ZoneOffset.UTC)
                val ms = instant.toEpochMilli()
                val epochDay = utcEpochDay(ms)
                LocalDate.ofEpochDay(epochDay) shouldBe zdt.toLocalDate()
                utcDayOfWeekIndex(epochDay) shouldBe (zdt.dayOfWeek.value - 1)
                utcHourOfDay(ms) shouldBe zdt.hour
            }
        }

        test("computeLongestStreakFromEpochDays handles empty, single, contiguous, and gapped sequences") {
            computeLongestStreakFromEpochDays(emptySet()) shouldBe 0
            computeLongestStreakFromEpochDays(setOf(100L)) shouldBe 1
            computeLongestStreakFromEpochDays(setOf(10L, 12L, 11L, 20L, 21L)) shouldBe 3
            computeLongestStreakFromEpochDays(setOf(1L, 5L, 10L)) shouldBe 1
        }

        test("ClientStatsAccumulator excludes audio-only tracks from videoCodecs and labels track transcodes as audio") {
            val acc = ClientStatsAccumulator()
            // 1. Movie direct play with HEVC + TrueHD
            acc.record(
                ClientStatsGroup(
                    client =
                        ClientStatsRow(
                            mediaType = "movie",
                            playerProduct = "Plex",
                            playerName = "Apple TV",
                            playerPlatform = "tvOS",
                            streamDecision = "direct_play",
                            videoDecision = "direct_play",
                            audioDecision = "direct_play",
                            subtitleDecision = null,
                            videoCodec = "hevc",
                            audioCodec = "truehd",
                            transcodeVideoCodec = null,
                            transcodeAudioCodec = null,
                            container = "mkv",
                            transcodeContainer = null,
                            watchedDurationSec = 7_200,
                        ),
                    playCount = 1L,
                    watchDurationSec = 7_200L,
                ),
            )
            // 2. Music track direct play (no videoCodec) -> must NOT pollute videoCodecs with "Unknown"
            acc.record(
                ClientStatsGroup(
                    client =
                        ClientStatsRow(
                            mediaType = "track",
                            playerProduct = "Plexamp",
                            playerName = "iPhone",
                            playerPlatform = "iOS",
                            streamDecision = "direct_play",
                            videoDecision = null,
                            audioDecision = "direct_play",
                            subtitleDecision = null,
                            videoCodec = null,
                            audioCodec = "flac",
                            transcodeVideoCodec = null,
                            transcodeAudioCodec = null,
                            container = "flac",
                            transcodeContainer = null,
                            watchedDurationSec = 0,
                        ),
                    playCount = 3L,
                    watchDurationSec = 600L,
                ),
            )
            // 3. Music track transcode where audioDecision is missing -> must report audio conversion, NOT "Video Transcode"
            acc.record(
                ClientStatsGroup(
                    client =
                        ClientStatsRow(
                            mediaType = "track",
                            playerProduct = "Plexamp",
                            playerName = "iPhone",
                            playerPlatform = "iOS",
                            streamDecision = "transcode",
                            videoDecision = null,
                            audioDecision = null,
                            subtitleDecision = null,
                            videoCodec = null,
                            audioCodec = "flac",
                            transcodeVideoCodec = null,
                            transcodeAudioCodec = "opus",
                            container = "flac",
                            transcodeContainer = "ogg",
                            watchedDurationSec = 240,
                        ),
                    playCount = 1L,
                    watchDurationSec = 240L,
                ),
            )
            // 4. Music track transcode with neither audioDecision nor codec detail -> "Audio Transcode"
            acc.record(
                ClientStatsGroup(
                    client =
                        ClientStatsRow(
                            mediaType = "track",
                            playerProduct = "Plexamp",
                            playerName = "iPhone",
                            playerPlatform = "iOS",
                            streamDecision = "transcode",
                            videoDecision = null,
                            audioDecision = null,
                            subtitleDecision = null,
                            videoCodec = null,
                            audioCodec = null,
                            transcodeVideoCodec = null,
                            transcodeAudioCodec = null,
                            container = null,
                            transcodeContainer = null,
                            watchedDurationSec = 180,
                        ),
                    playCount = 1L,
                    watchDurationSec = 180L,
                ),
            )

            acc.totalPlays shouldBe 6L
            // Only the 1 movie play belongs in videoCodecs at 100%
            val videoCodecs = acc.buildVideoCodecs(AnalyticsMetric.PLAYS)
            videoCodecs shouldHaveSize 1
            videoCodecs.single().let { codec ->
                codec.name shouldBe "HEVC"
                codec.playCount shouldBe 1L
                codec.percent shouldBe 100.0
            }
            // Audio codecs still include FLAC, TrueHD, and Unknown
            acc.buildAudioCodecs(AnalyticsMetric.PLAYS).map { it.name }.toSet() shouldBe setOf("FLAC", "TRUEHD", "Unknown")
            // Conversions must label music transcodes as Audio, never Video Transcode
            acc.buildTranscodeReasons(AnalyticsMetric.PLAYS).map { it.name }.toSet() shouldBe setOf("Audio FLAC → OPUS", "Audio Transcode")
        }

        test("summarizeDecisions excludes completionExcludedPlays from averageCompletionPercent and clamps to 0..100") {
            val decisions =
                listOf(
                    DecisionRollupBucket(
                        streamDecision = "direct_play",
                        hwTranscode = false,
                        playCount = 10L, // 2 movies at 90% + 8 live_tv plays at 0%
                        watchDurationSec = 20_000L,
                        completedPlays = 10L,
                        completionPercentBp = 18_000L, // 2 * 9000 bp = 180.00%
                    ),
                )

            val summary = summarizeDecisions(decisions, AnalyticsMetric.PLAYS, completionExcludedPlays = 8L)
            summary.totalPlays shouldBe 10L
            summary.averageCompletionPercent shouldBe 90.0

            // All plays excluded (Live TV only) -> 0.0%
            val allExcluded = summarizeDecisions(decisions, AnalyticsMetric.PLAYS, completionExcludedPlays = 10L)
            allExcluded.averageCompletionPercent shouldBe 0.0

            // Legacy row with stale non-zero completion BP cannot exceed 100.0%
            val clamped =
                summarizeDecisions(
                    listOf(
                        DecisionRollupBucket(
                            streamDecision = "direct_play",
                            hwTranscode = false,
                            playCount = 3L,
                            watchDurationSec = 5_000L,
                            completedPlays = 3L,
                            completionPercentBp = 25_000L,
                        ),
                    ),
                    AnalyticsMetric.PLAYS,
                    completionExcludedPlays = 2L,
                )
            clamped.averageCompletionPercent shouldBe 100.0
        }

        test("buildTopTrackDtos includes listener counts only when requested") {
            val candidate =
                TopTrackRollupCandidate(
                    serverId = "srv-plex",
                    ratingKey = "trk-1",
                    title = "Feather",
                    artist = "Nujabes",
                    album = "Modal Soul",
                    thumbPath = "/thumb/trk-1",
                    playCount = 7L,
                    listenDurationSec = 1_260L,
                    uniqueListeners = 2,
                )

            val serverWide = buildTopTrackDtos(listOf(candidate), includeListenerCounts = true)
            serverWide.single().let { dto ->
                dto.title shouldBe "Feather"
                dto.artist shouldBe "Nujabes"
                dto.album shouldBe "Modal Soul"
                dto.playCount shouldBe 7L
                dto.listenDurationSec shouldBe 1_260L
                dto.uniqueListeners shouldBe 2
            }

            val personal = buildTopTrackDtos(listOf(candidate), includeListenerCounts = false)
            personal.single().uniqueListeners shouldBe null
        }
    })
