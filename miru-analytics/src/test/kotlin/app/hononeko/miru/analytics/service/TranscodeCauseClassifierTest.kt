package app.hononeko.miru.analytics.service

import app.hononeko.miru.domain.TranscodeCause
import app.hononeko.miru.domain.TranscodeCauseClassification
import app.hononeko.miru.domain.TranscodeCauseClassifier
import app.hononeko.miru.domain.TranscodeCauseInput
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.TranscodeCauseStatsGroup
import app.hononeko.miru.persistence.model.TranscodeCauseStatsRow
import app.hononeko.miru.persistence.model.classify
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

class TranscodeCauseClassifierTest :
    FunSpec({
        test("returns NONE for direct play and unknown decisions") {
            TranscodeCauseClassifier
                .classify(StreamTechRecord(streamDecision = "direct_play"))
                .shouldBe(TranscodeCauseClassification.NONE)
            TranscodeCauseClassifier
                .classify(StreamTechRecord(streamDecision = "unknown_mode"))
                .shouldBe(TranscodeCauseClassification.NONE)
        }

        test("classifies multi-cause video transcode with deterministic primaryCause priority") {
            val classification =
                TranscodeCauseClassifier.classify(
                    StreamTechRecord(
                        streamDecision = "transcode",
                        videoDecision = "transcode",
                        audioDecision = "transcode",
                        hwTranscode = true,
                        videoCodec = "hevc",
                        transcodeVideoCodec = "h264",
                        videoResolution = "4k",
                        transcodeVideoResolution = "1080p",
                        audioCodec = "truehd",
                        transcodeAudioCodec = "aac",
                        audioChannels = 8,
                        transcodeAudioChannels = 2,
                        subtitleDecision = "burn",
                        subtitleCodec = "pgs",
                        hdrToneMapped = true,
                    ),
                    mediaType = "movie",
                )

            classification.primaryCause shouldBe TranscodeCause.SUBTITLE_BURN_IN
            classification.causes shouldContainExactly
                listOf(
                    TranscodeCause.SUBTITLE_BURN_IN,
                    TranscodeCause.HDR_TONE_MAPPING,
                    TranscodeCause.RESOLUTION_OR_BITRATE,
                    TranscodeCause.VIDEO_CODEC,
                    TranscodeCause.AUDIO_CHANNELS,
                    TranscodeCause.AUDIO_CODEC,
                )
            classification.primaryCode shouldBe "subtitle_burn_in"
            classification.serializedCauses shouldBe
                "subtitle_burn_in,hdr_tone_mapping,resolution_or_bitrate,video_codec,audio_channels,audio_codec"
        }

        test("classifies Jellyfin serverTranscodeReasons including HDR, bitrate cap, audio channels, and container") {
            val hdrAndBitrate =
                TranscodeCauseClassifier.classify(
                    TranscodeCauseInput(
                        streamDecision = "transcode",
                        videoDecision = "transcode",
                        serverTranscodeReasons = listOf("VideoRangeTypeNotSupported", "ContainerBitrateExceedsLimit"),
                    ),
                )
            hdrAndBitrate.primaryCause shouldBe TranscodeCause.HDR_TONE_MAPPING
            hdrAndBitrate.causes shouldContainExactly
                listOf(TranscodeCause.HDR_TONE_MAPPING, TranscodeCause.RESOLUTION_OR_BITRATE)

            val audioOnlyDirectStream =
                TranscodeCauseClassifier.classify(
                    TranscodeCauseInput(
                        streamDecision = "transcode",
                        videoDecision = "direct_stream",
                        audioDecision = "transcode",
                        audioCodec = "dts",
                        transcodeAudioCodec = "aac",
                        audioChannels = 6,
                        transcodeAudioChannels = 2,
                        container = "mkv",
                        transcodeContainer = "mp4",
                        serverTranscodeReasons = listOf("AudioChannelsNotSupported", "ContainerNotSupported"),
                    ),
                )
            audioOnlyDirectStream.primaryCause shouldBe TranscodeCause.AUDIO_CHANNELS
            audioOnlyDirectStream.causes shouldContainExactly
                listOf(
                    TranscodeCause.AUDIO_CHANNELS,
                    TranscodeCause.AUDIO_CODEC,
                    TranscodeCause.CONTAINER_REMUX,
                )
        }

        test("classifies subtitle transcode, container remux, and legacy fallback rows") {
            val subTranscode =
                TranscodeCauseClassifier.classify(
                    TranscodeCauseInput(
                        streamDecision = "direct_stream",
                        videoDecision = "direct_stream",
                        audioDecision = "direct_stream",
                        subtitleDecision = "transcode",
                        subtitleCodec = "ass",
                    ),
                )
            subTranscode.primaryCause shouldBe TranscodeCause.SUBTITLE_TRANSCODE
            subTranscode.causes shouldContainExactly listOf(TranscodeCause.SUBTITLE_TRANSCODE, TranscodeCause.CONTAINER_REMUX)

            val legacyUnknown =
                TranscodeCauseClassifier.classify(
                    TranscodeCauseInput(streamDecision = "transcode"),
                )
            legacyUnknown.primaryCause shouldBe TranscodeCause.OTHER
            legacyUnknown.causes shouldContainExactly listOf(TranscodeCause.OTHER)
        }

        test("normalizes subtitle codecs, resolutions, channels, and server reasons") {
            TranscodeCauseClassifier.normalizeSubtitleCodec("PGSSUB") shouldBe "pgs"
            TranscodeCauseClassifier.normalizeSubtitleCodec("hdmv_pgs_subtitle") shouldBe "pgs"
            TranscodeCauseClassifier.normalizeSubtitleCodec("dvdsub") shouldBe "vobsub"
            TranscodeCauseClassifier.normalizeSubtitleCodec("subrip") shouldBe "srt"
            TranscodeCauseClassifier.normalizeSubtitleCodec("SSA") shouldBe "ass"
            TranscodeCauseClassifier.normalizeSubtitleCodec("dvb_subtitle") shouldBe "dvbsub"
            TranscodeCauseClassifier.normalizeSubtitleCodec("webvtt") shouldBe "vtt"
            TranscodeCauseClassifier.normalizeSubtitleCodec("tx3g") shouldBe "mov_text"
            TranscodeCauseClassifier.normalizeSubtitleCodec("cea_608") shouldBe "cc"
            TranscodeCauseClassifier.normalizeSubtitleCodec("  * ").shouldBeNull()

            TranscodeCauseClassifier.isResolutionDownscaled("4k", "1080p") shouldBe true
            TranscodeCauseClassifier.isResolutionDownscaled("1080p", "1080p") shouldBe false
            TranscodeCauseClassifier.formatResolutionLabel("2160p") shouldBe "4K"
            TranscodeCauseClassifier.formatResolutionLabel("4320p") shouldBe "8K"
            TranscodeCauseClassifier.formatResolutionLabel("720") shouldBe "720p"
            TranscodeCauseClassifier.formatChannelLayout(8) shouldBe "7.1"
            TranscodeCauseClassifier.formatChannelLayout(6) shouldBe "5.1"
            TranscodeCauseClassifier.formatChannelLayout(2) shouldBe "2.0"
            TranscodeCauseClassifier.formatChannelLayout(1) shouldBe "1.0"
            TranscodeCauseClassifier.formatChannelLayout(4) shouldBe "4ch"

            val serialized =
                TranscodeCauseClassifier.serializeServerTranscodeReasons(
                    listOf("VideoCodecNotSupported", "videocodecnotsupported", " "),
                )
            serialized shouldBe "VideoCodecNotSupported"
            TranscodeCauseClassifier.parseServerTranscodeReasons(serialized) shouldContainExactly listOf("VideoCodecNotSupported")
            TranscodeCauseClassifier.parsePersistedCauses("subtitle_burn_in,video_codec,bogus") shouldContainExactly
                listOf(TranscodeCause.SUBTITLE_BURN_IN, TranscodeCause.VIDEO_CODEC)
            TranscodeCause.fromCode("VIDEO_CODEC") shouldBe TranscodeCause.VIDEO_CODEC
            TranscodeCause.fromCode("invalid").shouldBeNull()
        }

        test("TranscodeCausesAccumulator aggregates video_transcode and all_conversions scopes with takeaways") {
            val rows =
                listOf(
                    // 4 Direct Plays
                    TranscodeCauseStatsGroup(
                        row = TranscodeCauseStatsRow(streamDecision = "direct_play", playerProduct = "Infuse", playerPlatform = "tvOS"),
                        playCount = 4L,
                        watchDurationSec = 4_000L,
                    ),
                    // 5 PGS subtitle burn-in SW video transcodes on Roku
                    TranscodeCauseStatsGroup(
                        row =
                            TranscodeCauseStatsRow(
                                streamDecision = "transcode",
                                videoDecision = "transcode",
                                hwTranscode = false,
                                subtitleDecision = "burn",
                                subtitleCodec = "pgs",
                                videoCodec = "hevc",
                                transcodeVideoCodec = "h264",
                                primaryTranscodeCause = "subtitle_burn_in",
                                playerProduct = "Plex for Roku",
                                playerPlatform = "Roku",
                            ),
                        playCount = 5L,
                        watchDurationSec = 10_000L,
                    ),
                    // 2 HEVC -> H.264 HW video transcodes on Web (legacy row with NULL primaryTranscodeCause)
                    TranscodeCauseStatsGroup(
                        row =
                            TranscodeCauseStatsRow(
                                streamDecision = "transcode",
                                videoDecision = "transcode",
                                hwTranscode = true,
                                videoCodec = "hevc",
                                transcodeVideoCodec = "h264",
                                primaryTranscodeCause = null,
                                playerProduct = "Plex Web",
                                playerPlatform = "Chrome",
                            ),
                        playCount = 2L,
                        watchDurationSec = 3_000L,
                    ),
                    // 3 Direct Stream container remuxes (lightweight conversions)
                    TranscodeCauseStatsGroup(
                        row =
                            TranscodeCauseStatsRow(
                                streamDecision = "direct_stream",
                                videoDecision = "direct_stream",
                                container = "mkv",
                                transcodeContainer = "mp4",
                                primaryTranscodeCause = "container_remux",
                                playerProduct = "Plex for Apple TV",
                                playerPlatform = "tvOS",
                            ),
                        playCount = 3L,
                        watchDurationSec = 6_000L,
                    ),
                )

            val videoAcc = TranscodeCausesAccumulator(TranscodeCausesScope.VIDEO_TRANSCODE)
            rows.forEach(videoAcc::record)
            val videoResp = videoAcc.buildResponse("30d", null, AnalyticsMetric.PLAYS)

            videoResp.scope shouldBe "video_transcode"
            videoResp.totalPlays shouldBe 14L
            videoResp.analyzedPlays shouldBe 7L
            videoResp.videoTranscodePlays shouldBe 7L
            videoResp.hwTranscodePlays shouldBe 2L
            videoResp.swTranscodePlays shouldBe 5L
            videoResp.lightweightConversionPlays shouldBe 3L
            videoResp.causes shouldHaveSize 2
            videoResp.causes[0].cause shouldBe "subtitle_burn_in"
            videoResp.causes[0].playCount shouldBe 5L
            videoResp.causes[0].swCount shouldBe 5L
            videoResp.causes[0].topDetails.first().label shouldBe "PGS"
            videoResp.causes[1].cause shouldBe "video_codec"
            videoResp.causes[1].hwCount shouldBe 2L
            videoResp.causes[1].topDetails.first().label shouldBe "HEVC → H.264"
            videoResp.clientCauses.first().player shouldBe "Plex for Roku"
            videoResp.affectedFormats.map { it.format } shouldContainExactly listOf("PGS", "HEVC")
            videoResp.takeaways shouldHaveSize 3
            videoResp.takeaways[0].text shouldContain "Subtitle Burn-in (PGS)"
            videoResp.takeaways[0].text shouldContain "Plex for Roku"
            videoResp.takeaways[2].text shouldContain "CPU (software)"

            val allAcc = TranscodeCausesAccumulator(TranscodeCausesScope.ALL_CONVERSIONS)
            rows.forEach(allAcc::record)
            val allResp = allAcc.buildResponse("30d", null, AnalyticsMetric.DURATION)
            allResp.scope shouldBe "all_conversions"
            allResp.analyzedPlays shouldBe 10L
            allResp.causes.map { it.cause } shouldContainExactly listOf("subtitle_burn_in", "container_remux", "video_codec")
        }

        test("TranscodeCausesAccumulator returns empty lists for 100% Direct Play") {
            val acc = TranscodeCausesAccumulator(TranscodeCausesScope.VIDEO_TRANSCODE)
            acc.record(
                TranscodeCauseStatsGroup(
                    row = TranscodeCauseStatsRow(streamDecision = "direct_play"),
                    playCount = 10L,
                    watchDurationSec = 10_000L,
                ),
            )
            val resp = acc.buildResponse("30d", null, AnalyticsMetric.PLAYS)
            resp.totalPlays shouldBe 10L
            resp.analyzedPlays shouldBe 0L
            resp.causes.shouldBeEmpty()
            resp.takeaways.shouldBeEmpty()
            resp.clientCauses.shouldBeEmpty()
            resp.affectedFormats.shouldBeEmpty()
        }
    })
