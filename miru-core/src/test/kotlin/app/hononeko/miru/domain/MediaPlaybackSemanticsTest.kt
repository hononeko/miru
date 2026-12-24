package app.hononeko.miru.domain

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

class MediaPlaybackSemanticsTest :
    FunSpec({
        test("classifies media type semantics consistently for VOD, music, and live_tv") {
            MediaPlaybackSemantics.normalize("  LIVE_TV ") shouldBe "live_tv"
            MediaPlaybackSemantics.normalize(null) shouldBe ""

            MediaPlaybackSemantics.isLiveTv("live_tv") shouldBe true
            MediaPlaybackSemantics.isLiveTv("LIVE_TV") shouldBe true
            MediaPlaybackSemantics.isLiveTv("movie") shouldBe false
            MediaPlaybackSemantics.isTrack("TRACK") shouldBe true
            MediaPlaybackSemantics.isTrack("live_tv") shouldBe false

            MediaPlaybackSemantics.supportsCompletionPercent("live_tv") shouldBe false
            MediaPlaybackSemantics.supportsCompletionPercent("movie") shouldBe true
            MediaPlaybackSemantics.supportsCompletionPercent("episode") shouldBe true
            MediaPlaybackSemantics.supportsCompletionPercent("track") shouldBe true

            MediaPlaybackSemantics.usesDurationThresholdForWatched("live_tv") shouldBe true
            MediaPlaybackSemantics.usesDurationThresholdForWatched("movie") shouldBe false

            MediaPlaybackSemantics.isVodForPatternsAndRewatches("movie") shouldBe true
            MediaPlaybackSemantics.isVodForPatternsAndRewatches("episode") shouldBe true
            MediaPlaybackSemantics.isVodForPatternsAndRewatches("track") shouldBe false
            MediaPlaybackSemantics.isVodForPatternsAndRewatches("live_tv") shouldBe false

            MediaPlaybackSemantics.tracksCanonicalMediaEntity("movie") shouldBe true
            MediaPlaybackSemantics.tracksCanonicalMediaEntity("track") shouldBe true
            MediaPlaybackSemantics.tracksCanonicalMediaEntity("live_tv") shouldBe false
        }

        test("rollupGroupKey normalizes movies, episodes, tracks, and live_tv channels and omits clips") {
            MediaPlaybackSemantics.rollupGroupKey("movie", "Dune", null, 2021) shouldBe normalizeMovieKey("Dune", 2021)
            MediaPlaybackSemantics.rollupGroupKey("episode", "Pilot", "Severance", 2022) shouldBe
                normalizeShowKey("Severance", "Pilot")
            MediaPlaybackSemantics.rollupGroupKey("track", "Time", "Hans Zimmer", 2010) shouldBe
                normalizeTrackKey("Hans Zimmer", "Time")

            MediaPlaybackSemantics.rollupGroupKey("live_tv", "SportsCenter", "ESPN HD", null) shouldBe "espn hd"
            MediaPlaybackSemantics.rollupGroupKey("LIVE_TV", "  BBC News  ", null, null) shouldBe "bbc news"
            MediaPlaybackSemantics.rollupGroupKey("live_tv", "   ", "  ", null).shouldBeNull()
            MediaPlaybackSemantics.rollupGroupKey("clip", "Trailer", null, 2025).shouldBeNull()

            normalizeLiveTvChannelTitle("  ESPN HD  ", "SportsCenter") shouldBe "ESPN HD"
            normalizeLiveTvChannelTitle("   ", "  BBC World  ") shouldBe "BBC World"
            normalizeLiveTvChannelTitle(null, "  ") shouldBe ""
            normalizeLiveTvChannelKey("ESPN HD", "SportsCenter") shouldBe "espn hd"
        }
    })
