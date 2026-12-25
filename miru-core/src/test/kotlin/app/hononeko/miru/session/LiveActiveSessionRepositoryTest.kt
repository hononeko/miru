package app.hononeko.miru.session

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk

class LiveActiveSessionRepositoryTest :
    FunSpec({
        fun session(
            serverId: String,
            sessionKey: String,
            ratingKey: String,
            mediaType: String,
            startedAtMs: Long,
        ): ActiveSessionRecord =
            ActiveSessionRecord(
                serverId = serverId,
                sessionKey = sessionKey,
                sessionId = sessionKey,
                userId = "u-1",
                media =
                    MediaMetadataRecord(
                        ratingKey = ratingKey,
                        mediaType = mediaType,
                        title = "Item $ratingKey",
                        durationMs = 100_000L,
                    ),
                viewOffsetMs = 10_000L,
                state = "playing",
                streamTech = StreamTechRecord("direct_play"),
                player = PlayerRecord(playerName = "Web"),
                startedAtMs = startedAtMs,
                lastSeenAtMs = startedAtMs + 1_000L,
            )

        test("filters disallowed track and live_tv sessions in leader unloaded fallback, follower mode, and findByServer") {
            val movie = session("srv-plex", "s-mov", "rk-mov", "movie", startedAtMs = 3_000L)
            val track = session("srv-plex", "s-trk", "rk-trk", "track", startedAtMs = 2_000L)
            val liveTv = session("srv-disp", "s-live", "rk-live", "live_tv", startedAtMs = 1_000L)
            val delegate = mockk<ActiveSessionRepository>(relaxed = true)
            coEvery { delegate.findAll() } returns listOf(movie, track, liveTv).right()
            coEvery { delegate.findByServer("srv-plex") } returns listOf(movie, track).right()

            val engine = mockk<SessionStateEngine>()
            every { engine.sessionSetVersion() } returns 1L
            every { engine.currentSessions() } returns listOf(track)

            var useLive = true
            val disabledRepo =
                LiveActiveSessionRepository(
                    delegate = delegate,
                    enginesProvider = { listOf(engine) },
                    useLiveEngines = { useLive },
                    featurePolicy = MediaFeaturePolicy(emptySet()),
                )

            // Leader mode: unloaded DB rows and engine rows with disabled media types are filtered out
            disabledRepo.findAll().shouldBeRight().map { it.media.ratingKey } shouldContainExactly listOf("rk-mov")
            disabledRepo.findByServer("srv-plex").shouldBeRight().map { it.media.ratingKey } shouldContainExactly listOf("rk-mov")

            // Follower mode (!useLiveEngines): delegate.findAll() is also filtered
            useLive = false
            disabledRepo.findAll().shouldBeRight().map { it.media.ratingKey } shouldContainExactly listOf("rk-mov")

            // When MUSIC is enabled, track appears while live_tv remains hidden
            val musicOnlyRepo =
                LiveActiveSessionRepository(
                    delegate = delegate,
                    engines = listOf(engine),
                    useLiveEngines = { false },
                    featurePolicy = MediaFeaturePolicy(setOf(MiruFeature.MUSIC)),
                )
            musicOnlyRepo.findAll().shouldBeRight().map { it.media.ratingKey } shouldContainExactly listOf("rk-mov", "rk-trk")
        }
    })
