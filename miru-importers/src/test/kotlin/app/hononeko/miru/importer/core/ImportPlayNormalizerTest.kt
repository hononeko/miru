package app.hononeko.miru.importer.core

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

class ImportPlayNormalizerTest :
    FunSpec({
        test("knownCodec trims, rejects blank and wildcard, and optionally lowercases") {
            ImportPlayNormalizer.knownCodec(null).shouldBeNull()
            ImportPlayNormalizer.knownCodec("   ").shouldBeNull()
            ImportPlayNormalizer.knownCodec("*").shouldBeNull()
            ImportPlayNormalizer.knownCodec(" * ").shouldBeNull()
            ImportPlayNormalizer.knownCodec("  HEVC  ") shouldBe "HEVC"
            ImportPlayNormalizer.knownCodec("  HEVC  ", lowercase = true) shouldBe "hevc"
        }

        test("normalizeDecisionOrNull and resolveStreamDecision cover all decision aliases and fallback order") {
            ImportPlayNormalizer.normalizeDecisionOrNull(null).shouldBeNull()
            ImportPlayNormalizer.normalizeDecisionOrNull("   ").shouldBeNull()
            ImportPlayNormalizer.normalizeDecisionOrNull("Direct Play") shouldBe "direct_play"
            ImportPlayNormalizer.normalizeDecisionOrNull("directplay") shouldBe "direct_play"
            ImportPlayNormalizer.normalizeDecisionOrNull("direct_play") shouldBe "direct_play"
            ImportPlayNormalizer.normalizeDecisionOrNull("copy") shouldBe "direct_stream"
            ImportPlayNormalizer.normalizeDecisionOrNull("Direct Stream") shouldBe "direct_stream"
            ImportPlayNormalizer.normalizeDecisionOrNull("directstream") shouldBe "direct_stream"
            ImportPlayNormalizer.normalizeDecisionOrNull("direct_stream") shouldBe "direct_stream"
            ImportPlayNormalizer.normalizeDecisionOrNull("TRANSCODE") shouldBe "transcode"
            ImportPlayNormalizer.normalizeDecisionOrNull("custom_mode") shouldBe "custom_mode"

            ImportPlayNormalizer.resolveStreamDecision(primaryDecision = "copy") shouldBe "direct_stream"
            ImportPlayNormalizer.resolveStreamDecision(videoDecision = "transcode") shouldBe "transcode"
            ImportPlayNormalizer.resolveStreamDecision(audioDecision = "transcode") shouldBe "transcode"
            ImportPlayNormalizer.resolveStreamDecision(videoDecision = "direct_stream") shouldBe "direct_stream"
            ImportPlayNormalizer.resolveStreamDecision(audioDecision = "direct_stream") shouldBe "direct_stream"
            ImportPlayNormalizer.resolveStreamDecision(containerDecision = "direct_stream") shouldBe "direct_stream"
            ImportPlayNormalizer.resolveStreamDecision(isTranscodeHint = true) shouldBe "transcode"
            ImportPlayNormalizer.resolveStreamDecision(isTranscodeHint = false) shouldBe "direct_play"
            ImportPlayNormalizer.resolveStreamDecision() shouldBe "direct_play"
        }

        test("isVideoTranscode and isHdrToneMapped cover track exclusions, HDR/DV/HLG sources, and SDR outputs") {
            ImportPlayNormalizer.isVideoTranscode(true, "transcode", "transcode", null) shouldBe false
            ImportPlayNormalizer.isVideoTranscode(false, "direct_play", "transcode", null) shouldBe true
            ImportPlayNormalizer.isVideoTranscode(false, "transcode", null, "direct_play") shouldBe true
            ImportPlayNormalizer.isVideoTranscode(false, "transcode", null, "transcode") shouldBe false
            ImportPlayNormalizer.isVideoTranscode(false, "direct_stream", null, null) shouldBe false
            ImportPlayNormalizer.isVideoTranscode(false, "transcode", "direct_stream", null) shouldBe false

            ImportPlayNormalizer.isHdrToneMapped(false, "HDR10", "SDR") shouldBe false
            ImportPlayNormalizer.isHdrToneMapped(true, null, "SDR") shouldBe false
            ImportPlayNormalizer.isHdrToneMapped(true, "HDR10", null) shouldBe true
            ImportPlayNormalizer.isHdrToneMapped(true, "Dolby Vision", "sdr") shouldBe true
            ImportPlayNormalizer.isHdrToneMapped(true, "DV", "SDR") shouldBe true
            ImportPlayNormalizer.isHdrToneMapped(true, "HLG", "SDR") shouldBe true
            ImportPlayNormalizer.isHdrToneMapped(true, "HDR10", "HDR10") shouldBe false
            ImportPlayNormalizer.isHdrToneMapped(true, "SDR", "SDR") shouldBe false
        }

        test("effectiveViewOffsetMs and completionPercent cover track fallbacks and bounds") {
            ImportPlayNormalizer.effectiveViewOffsetMs(true, 180_000L, 0L, 90, hasWatchedFlag = false) shouldBe 90_000L
            ImportPlayNormalizer.effectiveViewOffsetMs(true, 180_000L, 0L, 90, hasWatchedFlag = true) shouldBe 180_000L
            ImportPlayNormalizer.effectiveViewOffsetMs(true, 180_000L, 0L, 0, hasWatchedFlag = false) shouldBe 0L
            ImportPlayNormalizer.effectiveViewOffsetMs(true, 180_000L, 45_000L, 90, hasWatchedFlag = true) shouldBe 45_000L
            ImportPlayNormalizer.effectiveViewOffsetMs(true, 0L, 0L, 90, hasWatchedFlag = true) shouldBe 0L
            ImportPlayNormalizer.effectiveViewOffsetMs(false, 180_000L, 0L, 90, hasWatchedFlag = true) shouldBe 0L

            ImportPlayNormalizer.completionPercent(reportedPercent = 150.0, effectiveViewOffsetMs = 0L, durationMs = 1000L) shouldBe 100.0
            ImportPlayNormalizer.completionPercent(reportedPercent = -5.0, effectiveViewOffsetMs = 0L, durationMs = 1000L) shouldBe 0.0
            ImportPlayNormalizer.completionPercent(reportedPercent = null, effectiveViewOffsetMs = 500L, durationMs = 1000L) shouldBe 50.0
        }

        test("classifyResolution and normalizeResolutionLabel cover all resolution tiers") {
            ImportPlayNormalizer.classifyResolution(null, null).shouldBeNull()
            ImportPlayNormalizer.classifyResolution(0, 0).shouldBeNull()
            ImportPlayNormalizer.classifyResolution(7680, 100) shouldBe "8k"
            ImportPlayNormalizer.classifyResolution(100, 4320) shouldBe "8k"
            ImportPlayNormalizer.classifyResolution(3840, 100) shouldBe "4k"
            ImportPlayNormalizer.classifyResolution(100, 2160) shouldBe "4k"
            ImportPlayNormalizer.classifyResolution(2560, 100) shouldBe "1440p"
            ImportPlayNormalizer.classifyResolution(100, 1440) shouldBe "1440p"
            ImportPlayNormalizer.classifyResolution(1920, 100) shouldBe "1080p"
            ImportPlayNormalizer.classifyResolution(100, 1080) shouldBe "1080p"
            ImportPlayNormalizer.classifyResolution(1280, 100) shouldBe "720p"
            ImportPlayNormalizer.classifyResolution(100, 720) shouldBe "720p"
            ImportPlayNormalizer.classifyResolution(720, 100) shouldBe "480p"
            ImportPlayNormalizer.classifyResolution(100, 480) shouldBe "480p"
            ImportPlayNormalizer.classifyResolution(320, 240) shouldBe "sd"

            ImportPlayNormalizer.normalizeResolutionLabel(null).shouldBeNull()
            ImportPlayNormalizer.normalizeResolutionLabel("   ").shouldBeNull()
            ImportPlayNormalizer.normalizeResolutionLabel("8K") shouldBe "8k"
            ImportPlayNormalizer.normalizeResolutionLabel("4320p") shouldBe "8k"
            ImportPlayNormalizer.normalizeResolutionLabel("4k") shouldBe "4k"
            ImportPlayNormalizer.normalizeResolutionLabel("2160p") shouldBe "4k"
            ImportPlayNormalizer.normalizeResolutionLabel("1440p") shouldBe "1440p"
            ImportPlayNormalizer.normalizeResolutionLabel("1080i") shouldBe "1080p"
            ImportPlayNormalizer.normalizeResolutionLabel("720p") shouldBe "720p"
            ImportPlayNormalizer.normalizeResolutionLabel("480p") shouldBe "480p"
            ImportPlayNormalizer.normalizeResolutionLabel("576i") shouldBe "480p"
            ImportPlayNormalizer.normalizeResolutionLabel("SD") shouldBe "sd"
            ImportPlayNormalizer.normalizeResolutionLabel("360p") shouldBe "360p"
        }
    })
