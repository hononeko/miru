package app.hononeko.miru.adapter.runtime

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.persistence.repository.MediaServerRepository
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaType

class MediaFeaturePolicyTest :
    FunSpec({
        test("isSessionMediaTypeAllowed gates LIVE_TV on MiruFeature.LIVE_TV and music types on MiruFeature.MUSIC") {
            val disabled = MediaFeaturePolicy(emptySet())
            disabled.isLiveTvEnabled shouldBe false
            disabled.isMusicEnabled shouldBe false
            disabled.isSessionMediaTypeAllowed(MediaType.LIVE_TV) shouldBe false
            disabled.isSessionMediaTypeAllowed(MediaType.ARTIST) shouldBe false
            disabled.isSessionMediaTypeAllowed(MediaType.ALBUM) shouldBe false
            disabled.isSessionMediaTypeAllowed(MediaType.TRACK) shouldBe false
            disabled.isSessionMediaTypeAllowed(MediaType.MOVIE) shouldBe true
            disabled.isSessionMediaTypeAllowed(MediaType.EPISODE) shouldBe true
            disabled.isSessionMediaTypeAllowed(MediaType.CLIP) shouldBe true
            disabled.isSessionMediaTypeAllowed("live_tv") shouldBe false
            disabled.isSessionMediaTypeAllowed("TRACK") shouldBe false
            disabled.isSessionMediaTypeAllowed("artist") shouldBe false
            disabled.isSessionMediaTypeAllowed("album") shouldBe false
            disabled.isSessionMediaTypeAllowed("movie") shouldBe true

            val liveTvEnabled = MediaFeaturePolicy(setOf(MiruFeature.LIVE_TV))
            liveTvEnabled.isLiveTvEnabled shouldBe true
            liveTvEnabled.isMusicEnabled shouldBe false
            liveTvEnabled.isSessionMediaTypeAllowed(MediaType.LIVE_TV) shouldBe true
            liveTvEnabled.isSessionMediaTypeAllowed("live_tv") shouldBe true
            liveTvEnabled.isSessionMediaTypeAllowed(MediaType.TRACK) shouldBe false
            liveTvEnabled.isSessionMediaTypeAllowed("track") shouldBe false

            val musicEnabled = MediaFeaturePolicy(setOf(MiruFeature.MUSIC))
            musicEnabled.isLiveTvEnabled shouldBe false
            musicEnabled.isMusicEnabled shouldBe true
            musicEnabled.isSessionMediaTypeAllowed(MediaType.LIVE_TV) shouldBe false
            musicEnabled.isSessionMediaTypeAllowed("live_tv") shouldBe false
            musicEnabled.isSessionMediaTypeAllowed(MediaType.ARTIST) shouldBe true
            musicEnabled.isSessionMediaTypeAllowed(MediaType.ALBUM) shouldBe true
            musicEnabled.isSessionMediaTypeAllowed(MediaType.TRACK) shouldBe true
            musicEnabled.isSessionMediaTypeAllowed("track") shouldBe true

            MediaFeaturePolicy.NONE.isLiveTvEnabled shouldBe false
            MediaFeaturePolicy.NONE.isMusicEnabled shouldBe false
            MediaFeaturePolicy.NONE.isSessionMediaTypeAllowed(MediaType.MOVIE) shouldBe true
            MediaFeaturePolicy.NONE.isSessionMediaTypeAllowed(MediaType.EPISODE) shouldBe true
            MediaFeaturePolicy.NONE.isSessionMediaTypeAllowed(MediaType.TRACK) shouldBe false
            MediaFeaturePolicy.NONE.isSessionMediaTypeAllowed(MediaType.LIVE_TV) shouldBe false

            MediaFeaturePolicy.ALL_ENABLED.isLiveTvEnabled shouldBe true
            MediaFeaturePolicy.ALL_ENABLED.isMusicEnabled shouldBe true
        }

        test("MediaServerRegistry.capabilitiesForServer(null) enforces featurePolicy on default full capabilities") {
            val serverRepo = mockk<MediaServerRepository>(relaxed = true)

            val defaultRegistry = MediaServerRegistry(mediaServerRepository = serverRepo, enabledFeatures = emptySet())
            val defaultCaps = defaultRegistry.capabilitiesForServer(null)
            defaultCaps.supportedMediaTypes shouldNotContain MediaType.TRACK
            defaultCaps.supportedMediaTypes shouldNotContain MediaType.ARTIST
            defaultCaps.supportedMediaTypes shouldNotContain MediaType.ALBUM
            defaultCaps.supportedMediaTypes shouldNotContain MediaType.LIVE_TV
            defaultCaps.supportedMediaTypes shouldContain MediaType.MOVIE
            defaultCaps.supportedMediaTypes shouldContain MediaType.EPISODE

            val musicOnlyRegistry = MediaServerRegistry(mediaServerRepository = serverRepo, enabledFeatures = setOf(MiruFeature.MUSIC))
            val musicCaps = musicOnlyRegistry.capabilitiesForServer(null)
            musicCaps.supportedMediaTypes shouldContain MediaType.TRACK
            musicCaps.supportedMediaTypes shouldNotContain MediaType.LIVE_TV

            val allEnabledRegistry =
                MediaServerRegistry(
                    mediaServerRepository = serverRepo,
                    enabledFeatures = setOf(MiruFeature.MUSIC, MiruFeature.LIVE_TV),
                )
            allEnabledRegistry.capabilitiesForServer(null) shouldBe MediaServerCapabilities.FULL
        }

        test("isLibrarySectionEnabled and isLibrarySectionTypeAllowed gate ARTIST sections on MiruFeature.MUSIC") {
            val disabled = MediaFeaturePolicy(emptySet())
            disabled.isLibrarySectionEnabled(LibrarySectionType.ARTIST) shouldBe false
            disabled.isLibrarySectionEnabled(LibrarySectionType.MOVIE) shouldBe true
            disabled.isLibrarySectionEnabled(LibrarySectionType.SHOW) shouldBe true
            disabled.isLibrarySectionEnabled(LibrarySectionType.PHOTO) shouldBe true
            disabled.isLibrarySectionTypeAllowed("artist") shouldBe false
            disabled.isLibrarySectionTypeAllowed("ARTIST") shouldBe false
            disabled.isLibrarySectionTypeAllowed("music") shouldBe false
            disabled.isLibrarySectionTypeAllowed("movie") shouldBe true
            disabled.isLibrarySectionTypeAllowed("show") shouldBe true

            val musicEnabled = MediaFeaturePolicy(setOf(MiruFeature.MUSIC))
            musicEnabled.isLibrarySectionEnabled(LibrarySectionType.ARTIST) shouldBe true
            musicEnabled.isLibrarySectionTypeAllowed("artist") shouldBe true
        }

        test("effectiveCapabilities strips disabled LIVE_TV and MUSIC media types and preserves enabled ones") {
            val disabled = MediaFeaturePolicy(emptySet())
            val fullEffective = disabled.effectiveCapabilities(MediaServerCapabilities.FULL)
            fullEffective.supportedMediaTypes shouldNotContain MediaType.LIVE_TV
            fullEffective.supportedMediaTypes shouldNotContain MediaType.ARTIST
            fullEffective.supportedMediaTypes shouldNotContain MediaType.ALBUM
            fullEffective.supportedMediaTypes shouldNotContain MediaType.TRACK
            fullEffective.supportedMediaTypes shouldContain MediaType.MOVIE
            fullEffective.supportedMediaTypes shouldContain MediaType.EPISODE

            val musicOnly = MediaServerCapabilities.FULL.copy(supportedMediaTypes = MediaServerCapabilities.MUSIC_MEDIA_TYPES)
            disabled.effectiveCapabilities(musicOnly).supportedMediaTypes shouldBe emptySet()

            val musicEnabled = MediaFeaturePolicy(setOf(MiruFeature.MUSIC))
            musicEnabled.effectiveCapabilities(musicOnly) shouldBe musicOnly
            musicEnabled.effectiveCapabilities(MediaServerCapabilities.FULL).supportedMediaTypes shouldNotContain MediaType.LIVE_TV
            musicEnabled.effectiveCapabilities(MediaServerCapabilities.FULL).supportedMediaTypes shouldContain MediaType.TRACK

            val bothEnabled = MediaFeaturePolicy(setOf(MiruFeature.LIVE_TV, MiruFeature.MUSIC))
            bothEnabled.effectiveCapabilities(MediaServerCapabilities.FULL) shouldBe MediaServerCapabilities.FULL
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
