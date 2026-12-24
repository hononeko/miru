package app.hononeko.miru.adapter

import app.hononeko.miru.config.MiruFeature
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

class MediaFeaturePolicyTest :
    FunSpec({
        test("isSessionMediaTypeAllowed gates LIVE_TV on MiruFeature.LIVE_TV and allows VOD and track sessions") {
            val disabled = MediaFeaturePolicy(emptySet())
            disabled.isLiveTvEnabled shouldBe false
            disabled.isMusicEnabled shouldBe false
            disabled.isSessionMediaTypeAllowed(MediaType.LIVE_TV) shouldBe false
            disabled.isSessionMediaTypeAllowed(MediaType.MOVIE) shouldBe true
            disabled.isSessionMediaTypeAllowed(MediaType.EPISODE) shouldBe true
            disabled.isSessionMediaTypeAllowed(MediaType.TRACK) shouldBe true
            disabled.isSessionMediaTypeAllowed(MediaType.CLIP) shouldBe true

            val liveTvEnabled = MediaFeaturePolicy(setOf(MiruFeature.LIVE_TV))
            liveTvEnabled.isLiveTvEnabled shouldBe true
            liveTvEnabled.isMusicEnabled shouldBe false
            liveTvEnabled.isSessionMediaTypeAllowed(MediaType.LIVE_TV) shouldBe true

            MediaFeaturePolicy.ALL_ENABLED.isLiveTvEnabled shouldBe true
            MediaFeaturePolicy.ALL_ENABLED.isMusicEnabled shouldBe true
        }

        test("effectiveCapabilities strips LIVE_TV when disabled and preserves it when enabled") {
            val disabled = MediaFeaturePolicy(emptySet())
            val fullEffective = disabled.effectiveCapabilities(MediaServerCapabilities.FULL)
            fullEffective.supportedMediaTypes shouldNotContain MediaType.LIVE_TV
            fullEffective.supportedMediaTypes shouldContain MediaType.MOVIE
            fullEffective.supportedMediaTypes shouldContain MediaType.TRACK

            val musicOnly = MediaServerCapabilities.FULL.copy(supportedMediaTypes = MediaServerCapabilities.MUSIC_MEDIA_TYPES)
            disabled.effectiveCapabilities(musicOnly) shouldBe musicOnly

            val enabled = MediaFeaturePolicy(setOf(MiruFeature.LIVE_TV))
            enabled.effectiveCapabilities(MediaServerCapabilities.FULL) shouldBe MediaServerCapabilities.FULL
        }

        test("requiredFeatureFor maps MediaType and LibrarySectionType to their gating MiruFeature") {
            MediaFeaturePolicy.requiredFeatureFor(MediaType.LIVE_TV) shouldBe MiruFeature.LIVE_TV
            MediaFeaturePolicy.requiredFeatureFor(MediaType.ARTIST) shouldBe MiruFeature.MUSIC
            MediaFeaturePolicy.requiredFeatureFor(MediaType.ALBUM) shouldBe MiruFeature.MUSIC
            MediaFeaturePolicy.requiredFeatureFor(MediaType.TRACK) shouldBe MiruFeature.MUSIC
            MediaFeaturePolicy.requiredFeatureFor(MediaType.MOVIE).shouldBeNull()
            MediaFeaturePolicy.requiredFeatureFor(MediaType.EPISODE).shouldBeNull()

            MediaFeaturePolicy.requiredFeatureFor(LibrarySectionType.ARTIST) shouldBe MiruFeature.MUSIC
            MediaFeaturePolicy.requiredFeatureFor(LibrarySectionType.MOVIE).shouldBeNull()
            MediaFeaturePolicy.requiredFeatureFor(LibrarySectionType.SHOW).shouldBeNull()
        }
    })
