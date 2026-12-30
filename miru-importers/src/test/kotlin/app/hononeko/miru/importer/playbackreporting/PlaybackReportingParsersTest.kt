package app.hononeko.miru.importer.playbackreporting

import app.hononeko.miru.domain.PlayProvenanceTier
import app.hononeko.miru.domain.PlayRichness
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldHaveLength
import java.time.LocalDateTime
import java.time.ZoneId

class PlaybackReportingParsersTest :
    FunSpec({
        test("parseTimeZone defaults blank to UTC, accepts valid IANA zones, and rejects invalid ids") {
            PlaybackReportingParsers.parseTimeZone(null).shouldBeRight() shouldBe ZoneId.of("UTC")
            PlaybackReportingParsers.parseTimeZone("   ").shouldBeRight() shouldBe ZoneId.of("UTC")
            PlaybackReportingParsers.parseTimeZone("America/New_York").shouldBeRight() shouldBe ZoneId.of("America/New_York")
            PlaybackReportingParsers.parseTimeZone("Mars/Olympus_Mons").shouldBeLeft()
        }

        test("normalizeJellyfinId trims, removes hyphens, lowercases, and bounds length") {
            PlaybackReportingParsers.normalizeJellyfinId("  A1B2C3D4-E5F6-7890-ABCD-EF1234567890  ") shouldBe
                "a1b2c3d4e5f67890abcdef1234567890"
            PlaybackReportingParsers.normalizeJellyfinId("   ") shouldBe null
            PlaybackReportingParsers.normalizeJellyfinId(null) shouldBe null
            PlaybackReportingParsers.fallbackUsername("a1b2c3d4e5f6") shouldBe "jellyfin-user-a1b2c3d4"
        }

        test("parseDateCreatedToEpochMs converts local server timestamps in the configured timezone") {
            val nyZone = ZoneId.of("America/New_York")
            val expectedWinter = LocalDateTime.of(2025, 1, 15, 20, 30, 0).atZone(nyZone).toInstant().toEpochMilli()
            PlaybackReportingParsers.parseDateCreatedToEpochMs("2025-01-15 20:30:00", nyZone) shouldBe expectedWinter

            val expectedFractional =
                LocalDateTime.of(2025, 1, 15, 20, 30, 0, 123_456_700).atZone(nyZone).toInstant().toEpochMilli()
            PlaybackReportingParsers.parseDateCreatedToEpochMs("2025-01-15 20:30:00.1234567", nyZone) shouldBe expectedFractional

            val expectedIsoLocal = LocalDateTime.of(2025, 7, 15, 20, 30, 0).atZone(nyZone).toInstant().toEpochMilli()
            PlaybackReportingParsers.parseDateCreatedToEpochMs("2025-07-15T20:30:00", nyZone) shouldBe expectedIsoLocal

            val expectedOffset = LocalDateTime.of(2025, 1, 15, 20, 30, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
            PlaybackReportingParsers.parseDateCreatedToEpochMs("2025-01-15T22:30:00+02:00", nyZone) shouldBe expectedOffset
            PlaybackReportingParsers.parseDateCreatedToEpochMs("2025-01-15T20:30:00Z", nyZone) shouldBe expectedOffset

            PlaybackReportingParsers.parseDateCreatedToEpochMs("not-a-date", nyZone) shouldBe null
            PlaybackReportingParsers.parseDateCreatedToEpochMs("", nyZone) shouldBe null
            PlaybackReportingParsers.parseDateCreatedToEpochMs("1969-12-31 23:59:59", ZoneId.of("UTC")) shouldBe null
        }

        test("parsePlaybackMethod handles DirectPlay, DirectStream, and Transcode codec suffixes") {
            PlaybackReportingParsers.parsePlaybackMethod("DirectPlay").let { tech ->
                tech.streamDecision shouldBe "direct_play"
                tech.videoDecision shouldBe "direct_play"
                tech.audioDecision shouldBe "direct_play"
                tech.transcodeVideoCodec shouldBe null
                tech.transcodeAudioCodec shouldBe null
            }
            PlaybackReportingParsers.parsePlaybackMethod("DirectStream").let { tech ->
                tech.streamDecision shouldBe "direct_stream"
                tech.videoDecision shouldBe "direct_stream"
                tech.audioDecision shouldBe "direct_stream"
            }
            PlaybackReportingParsers.parsePlaybackMethod("Transcode (v:h264 a:aac)").let { tech ->
                tech.streamDecision shouldBe "transcode"
                tech.videoDecision shouldBe "transcode"
                tech.audioDecision shouldBe "transcode"
                tech.transcodeVideoCodec shouldBe "h264"
                tech.transcodeAudioCodec shouldBe "aac"
            }
            PlaybackReportingParsers.parsePlaybackMethod("Transcode (v:direct a:OPUS)").let { tech ->
                tech.streamDecision shouldBe "transcode"
                tech.videoDecision shouldBe "direct_play"
                tech.audioDecision shouldBe "transcode"
                tech.transcodeVideoCodec shouldBe null
                tech.transcodeAudioCodec shouldBe "opus"
            }
            PlaybackReportingParsers.parsePlaybackMethod("Transcode (v:hevc, a:direct)").let { tech ->
                tech.streamDecision shouldBe "transcode"
                tech.videoDecision shouldBe "transcode"
                tech.audioDecision shouldBe "direct_play"
                tech.transcodeVideoCodec shouldBe "hevc"
                tech.transcodeAudioCodec shouldBe null
            }
            PlaybackReportingParsers.parsePlaybackMethod(null).streamDecision shouldBe "direct_play"
        }

        test("parseMediaMetadata maps item types and parses episode naming patterns") {
            PlaybackReportingParsers.parseMediaMetadata("Movie", "Spider-Man - Homecoming").let { m ->
                m.mediaType shouldBe "movie"
                m.title shouldBe "Spider-Man - Homecoming"
                m.grandparentTitle shouldBe null
                m.parentIndex shouldBe null
                m.mediaIndex shouldBe null
            }
            PlaybackReportingParsers.parseMediaMetadata("Episode", "Severance - s01e02 - Half Loop").let { m ->
                m.mediaType shouldBe "episode"
                m.grandparentTitle shouldBe "Severance"
                m.parentIndex shouldBe 1
                m.mediaIndex shouldBe 2
                m.title shouldBe "Half Loop"
            }
            PlaybackReportingParsers.parseMediaMetadata("Episode", "Andor - S2E10 - Make It Stop").let { m ->
                m.mediaType shouldBe "episode"
                m.grandparentTitle shouldBe "Andor"
                m.parentIndex shouldBe 2
                m.mediaIndex shouldBe 10
                m.title shouldBe "Make It Stop"
            }
            PlaybackReportingParsers.parseMediaMetadata("Episode", "The Wire - 1x04 - Old Cases").let { m ->
                m.mediaType shouldBe "episode"
                m.grandparentTitle shouldBe "The Wire"
                m.parentIndex shouldBe 1
                m.mediaIndex shouldBe 4
                m.title shouldBe "Old Cases"
            }
            PlaybackReportingParsers.parseMediaMetadata("Episode", "Dark - s1e3").let { m ->
                m.mediaType shouldBe "episode"
                m.grandparentTitle shouldBe "Dark"
                m.parentIndex shouldBe 1
                m.mediaIndex shouldBe 3
                m.title shouldBe "Dark - s1e3"
            }
            PlaybackReportingParsers.parseMediaMetadata("Audio", "Time").mediaType shouldBe "track"
            PlaybackReportingParsers.parseMediaMetadata("Video", "Home Clip").mediaType shouldBe "clip"
            PlaybackReportingParsers.parseMediaMetadata("TvChannel", "BBC One").mediaType shouldBe "live_tv"
            PlaybackReportingParsers.parseMediaMetadata("", "Untitled").mediaType shouldBe "unknown"
        }

        test("computeBaseSourcePlayId is deterministic SHA-256 and classifies as RICH_IMPORT") {
            val hashA = PlaybackReportingParsers.computeBaseSourcePlayId("2025-01-15 20:00:00", "u1", "i1", 120L)
            val hashB = PlaybackReportingParsers.computeBaseSourcePlayId(" 2025-01-15 20:00:00 ", "u1", "i1", 120L)
            hashA shouldBe hashB
            hashA shouldHaveLength 64
            PlaybackReportingParsers.withOccurrenceSuffix(hashA, 0) shouldBe hashA
            PlaybackReportingParsers.withOccurrenceSuffix(hashA, 1) shouldBe "$hashA:1"
            PlayRichness.classifyProvenanceTier("jellyfin-playback-reporting:srv-1:$hashA") shouldBe PlayProvenanceTier.RICH_IMPORT
            PlayRichness.classifyIngestionSource("jellyfin-playback-reporting:srv-1:$hashA") shouldBe "jellyfin-playback-reporting"
        }
    })
