package app.hononeko.miru.persistence.repository

import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.SessionFinalizationRequest
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.mergeHistoryCandidate
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

private const val MOVIE_DURATION_MS = 8_195_000L

class SessionMergePolicyTest :
    FunSpec({
        @Suppress("LongParameterList")
        fun sampleCandidate(
            mediaType: String = "movie",
            title: String = "A Clockwork Orange",
            durationMs: Long = MOVIE_DURATION_MS,
            viewOffsetMs: Long = 6_636_000L,
            watchedDurationSec: Int = 2_474,
            pausedDurationSec: Int = 81,
            completionPercent: Double = 80.98,
            isWatched: Boolean = false,
            startedAtMs: Long = 1_000_000L,
            stoppedAtMs: Long = 3_555_000L,
        ): PlaybackHistoryRecord =
            PlaybackHistoryRecord(
                id = "hist-1",
                serverId = "srv-1",
                userId = "u-1",
                media =
                    MediaMetadataRecord(
                        ratingKey = "movie-185",
                        mediaType = mediaType,
                        title = title,
                        durationMs = durationMs,
                    ),
                viewOffsetMs = viewOffsetMs,
                watchedDurationSec = watchedDurationSec,
                pausedDurationSec = pausedDurationSec,
                completionPercent = completionPercent,
                isWatched = isWatched,
                streamTech = StreamTechRecord(streamDecision = "direct_stream"),
                player = PlayerRecord(playerName = "Android TV", playerMachineId = "atv-1"),
                startedAtMs = startedAtMs,
                stoppedAtMs = stoppedAtMs,
            )

        @Suppress("LongParameterList")
        fun sampleRequest(
            mediaType: String = "movie",
            title: String = "A Clockwork Orange",
            durationMs: Long = MOVIE_DURATION_MS,
            initialViewOffsetMs: Long? = 6_636_000L,
            viewOffsetMs: Long = 8_046_000L,
            startedAtMs: Long = 3_892_000L,
            stoppedAtMs: Long = 5_943_000L,
            watchedDurationSec: Int = 1_411,
            pausedDurationSec: Int = 640,
            completionPercent: Double = 98.18,
            isWatched: Boolean = true,
            resumeMergeWindowSeconds: Int = 120,
            continuationMergeWindowSeconds: Int = 1_800,
        ): SessionFinalizationRequest {
            val session =
                ActiveSessionRecord(
                    serverId = "srv-1",
                    sessionKey = "sess-2",
                    userId = "u-1",
                    media =
                        MediaMetadataRecord(
                            ratingKey = "movie-185",
                            mediaType = mediaType,
                            title = title,
                            durationMs = durationMs,
                        ),
                    initialViewOffsetMs = initialViewOffsetMs,
                    viewOffsetMs = viewOffsetMs,
                    state = "stopped",
                    streamTech = StreamTechRecord(streamDecision = "direct_stream"),
                    player = PlayerRecord(playerName = "Android TV", playerMachineId = "atv-1"),
                    startedAtMs = startedAtMs,
                    lastSeenAtMs = stoppedAtMs,
                    pausedDurationSec = pausedDurationSec,
                )
            return SessionFinalizationRequest(
                session = session,
                watchedDurationSec = watchedDurationSec,
                pausedDurationSec = pausedDurationSec,
                completionPercent = completionPercent,
                isWatched = isWatched,
                peakStreamTech = session.streamTech,
                stoppedAtMs = stoppedAtMs,
                minPlayDurationSeconds = 120,
                resumeMergeWindowSeconds = resumeMergeWindowSeconds,
                continuationMergeWindowSeconds = continuationMergeWindowSeconds,
                watchedThresholdPercent = 85,
            )
        }

        test("effectiveMergeWindowSeconds respects resume disable, media type, and continuation window") {
            effectiveMergeWindowSeconds(sampleRequest(resumeMergeWindowSeconds = 0, continuationMergeWindowSeconds = 1_800)) shouldBe 0
            effectiveMergeWindowSeconds(sampleRequest(mediaType = "movie")) shouldBe 1_800
            effectiveMergeWindowSeconds(sampleRequest(mediaType = "episode", continuationMergeWindowSeconds = 0)) shouldBe 120
            effectiveMergeWindowSeconds(sampleRequest(mediaType = "track")) shouldBe 120
            effectiveMergeWindowSeconds(sampleRequest(mediaType = "live_tv")) shouldBe 120
        }

        test("resolveVodResumeOffsetMs prefers recorded initialViewOffsetMs and falls back to watched-implied offset") {
            resolveVodResumeOffsetMs(sampleRequest(initialViewOffsetMs = 6_636_000L)) shouldBe 6_636_000L
            resolveVodResumeOffsetMs(sampleRequest(initialViewOffsetMs = 0L, viewOffsetMs = 8_046_000L)) shouldBe 0L
            resolveVodResumeOffsetMs(
                sampleRequest(initialViewOffsetMs = null, viewOffsetMs = 8_046_000L, watchedDurationSec = 1_411),
            ) shouldBe 6_635_000L
            resolveVodResumeOffsetMs(
                sampleRequest(initialViewOffsetMs = null, viewOffsetMs = 0L, watchedDurationSec = 120),
            ) shouldBe null
        }

        test("merges paused movie continuation across a 5m37s gap and counts gap in pausedDurationSec") {
            val candidate = sampleCandidate()
            val request = sampleRequest()

            canMergeFinalizedCandidate(candidate, request) shouldBe true
            val (merged, wasPreviouslyWatched) = mergeHistoryCandidate(candidate, request)
            wasPreviouslyWatched shouldBe false
            merged.watchedDurationSec shouldBe 3_885
            merged.pausedDurationSec shouldBe 81 + 640 + 337
            merged.isWatched shouldBe true
            merged.viewOffsetMs shouldBe 8_046_000L
        }

        test("merges unfinished VOD continuations with moderate rewind or poll lag, and rejects large jumps or restarts") {
            val candidate = sampleCandidate(viewOffsetMs = 4_000_000L, completionPercent = 48.8, isWatched = false)
            val gapStart = candidate.stoppedAtMs + 600_000L // 10 min pause

            // Small rewind (-180s, within 5% / 5m cap) + forward play -> merges
            canMergeFinalizedCandidate(
                candidate,
                sampleRequest(initialViewOffsetMs = 3_820_000L, viewOffsetMs = 5_200_000L, startedAtMs = gapStart),
            ) shouldBe true

            // Forward poll-lag jump (+90s <= +120s) -> merges
            canMergeFinalizedCandidate(
                candidate,
                sampleRequest(initialViewOffsetMs = 4_090_000L, viewOffsetMs = 5_200_000L, startedAtMs = gapStart),
            ) shouldBe true

            // Restart from beginning (0:00) -> does NOT merge
            canMergeFinalizedCandidate(
                candidate,
                sampleRequest(initialViewOffsetMs = 0L, viewOffsetMs = 5_200_000L, startedAtMs = gapStart),
            ) shouldBe false

            // Rewind beyond 5-minute cap (-400s) -> does NOT merge
            canMergeFinalizedCandidate(
                candidate,
                sampleRequest(initialViewOffsetMs = 3_600_000L, viewOffsetMs = 5_200_000L, startedAtMs = gapStart),
            ) shouldBe false

            // Beyond continuation window (30m + 1s) -> does NOT merge
            canMergeFinalizedCandidate(
                candidate,
                sampleRequest(
                    initialViewOffsetMs = 4_000_000L,
                    viewOffsetMs = 5_200_000L,
                    startedAtMs = candidate.stoppedAtMs + 1_801_000L,
                ),
            ) shouldBe false

            // Extended continuation disabled -> does NOT merge outside short window
            canMergeFinalizedCandidate(
                candidate,
                sampleRequest(
                    initialViewOffsetMs = 4_000_000L,
                    viewOffsetMs = 5_200_000L,
                    startedAtMs = gapStart,
                    continuationMergeWindowSeconds = 0,
                ),
            ) shouldBe false
        }

        test("handles completion-aware rules for already-watched VOD, restarts within short window, tracks, and Live TV") {
            val watchedMidCredits =
                sampleCandidate(viewOffsetMs = 7_130_000L, completionPercent = 87.0, isWatched = true)
            val nearComplete =
                sampleCandidate(viewOffsetMs = 8_050_000L, completionPercent = 98.2, isWatched = true)

            // Finishing tail after 85% watched threshold across a 5m pause -> merges
            canMergeFinalizedCandidate(
                watchedMidCredits,
                sampleRequest(
                    initialViewOffsetMs = 7_130_000L,
                    viewOffsetMs = 8_050_000L,
                    startedAtMs = watchedMidCredits.stoppedAtMs + 300_000L,
                ),
            ) shouldBe true

            // Already near-complete (>= 98%) across a 5m pause -> does NOT merge
            canMergeFinalizedCandidate(
                nearComplete,
                sampleRequest(
                    initialViewOffsetMs = 8_050_000L,
                    viewOffsetMs = 8_195_000L,
                    startedAtMs = nearComplete.stoppedAtMs + 300_000L,
                ),
            ) shouldBe false

            // Completed movie restarted from 0:00 even within 30s short window -> does NOT merge
            canMergeFinalizedCandidate(
                watchedMidCredits,
                sampleRequest(
                    initialViewOffsetMs = 0L,
                    viewOffsetMs = 300_000L,
                    startedAtMs = watchedMidCredits.stoppedAtMs + 30_000L,
                ),
            ) shouldBe false

            // Completed movie brief post-credits resume within 50s short window -> merges
            canMergeFinalizedCandidate(
                watchedMidCredits,
                sampleRequest(
                    initialViewOffsetMs = 7_130_000L,
                    viewOffsetMs = 7_500_000L,
                    startedAtMs = watchedMidCredits.stoppedAtMs + 50_000L,
                ),
            ) shouldBe true

            // Progress-less VOD merges within short window but not extended continuation window
            val progressless = sampleCandidate(durationMs = 0L, viewOffsetMs = 0L, completionPercent = 0.0, isWatched = false)
            canMergeFinalizedCandidate(
                progressless,
                sampleRequest(
                    durationMs = 0L,
                    initialViewOffsetMs = 0L,
                    viewOffsetMs = 0L,
                    startedAtMs = progressless.stoppedAtMs + 60_000L,
                ),
            ) shouldBe true
            canMergeFinalizedCandidate(
                progressless,
                sampleRequest(
                    durationMs = 0L,
                    initialViewOffsetMs = 0L,
                    viewOffsetMs = 0L,
                    startedAtMs = progressless.stoppedAtMs + 300_000L,
                ),
            ) shouldBe false

            // Tracks and Live TV never use extended continuation window
            val unfinishedTrack = sampleCandidate(mediaType = "track", durationMs = 240_000L, viewOffsetMs = 100_000L, isWatched = false)
            canMergeFinalizedCandidate(
                unfinishedTrack,
                sampleRequest(
                    mediaType = "track",
                    durationMs = 240_000L,
                    initialViewOffsetMs = 100_000L,
                    viewOffsetMs = 220_000L,
                    startedAtMs = unfinishedTrack.stoppedAtMs + 300_000L,
                ),
            ) shouldBe false

            val liveTv = sampleCandidate(mediaType = "live_tv", title = "News", durationMs = 3_600_000L, viewOffsetMs = 1_000_000L)
            canMergeFinalizedCandidate(
                liveTv,
                sampleRequest(
                    mediaType = "live_tv",
                    title = "News",
                    durationMs = 3_600_000L,
                    initialViewOffsetMs = 1_000_000L,
                    viewOffsetMs = 1_500_000L,
                    startedAtMs = liveTv.stoppedAtMs + 300_000L,
                ),
            ) shouldBe false
        }

        test("rejects short-film rewatch caught on a 20s poll and rejects 0s ghost resumes") {
            // 3-minute short film finished to 94% (170s); restarted from 0:00 and caught at 20s poll
            val shortFilm =
                sampleCandidate(
                    title = "Short Film",
                    durationMs = 180_000L,
                    viewOffsetMs = 170_000L,
                    watchedDurationSec = 170,
                    completionPercent = 94.4,
                    isWatched = true,
                )
            canMergeFinalizedCandidate(
                shortFilm,
                sampleRequest(
                    title = "Short Film",
                    durationMs = 180_000L,
                    initialViewOffsetMs = 20_000L,
                    viewOffsetMs = 175_000L,
                    watchedDurationSec = 155,
                    startedAtMs = shortFilm.stoppedAtMs + 30_000L,
                ),
            ) shouldBe false
            canMergeFinalizedCandidate(
                shortFilm,
                sampleRequest(
                    title = "Short Film",
                    durationMs = 180_000L,
                    initialViewOffsetMs = 20_000L,
                    viewOffsetMs = 175_000L,
                    watchedDurationSec = 155,
                    startedAtMs = shortFilm.stoppedAtMs + 300_000L,
                ),
            ) shouldBe false

            // 0-second failed/paused open with slight offset jitter must not mutate an earlier play
            val unfinishedMovie = sampleCandidate(viewOffsetMs = 6_636_000L, completionPercent = 80.98, isWatched = false)
            canMergeFinalizedCandidate(
                unfinishedMovie,
                sampleRequest(
                    initialViewOffsetMs = 6_636_000L,
                    viewOffsetMs = 6_636_500L,
                    watchedDurationSec = 0,
                    startedAtMs = unfinishedMovie.stoppedAtMs + 600_000L,
                ),
            ) shouldBe false
        }
    })
