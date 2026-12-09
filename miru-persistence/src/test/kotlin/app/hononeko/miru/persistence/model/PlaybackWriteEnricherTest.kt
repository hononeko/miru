package app.hononeko.miru.persistence.model

import app.hononeko.miru.analytics.cache.StatsInvalidatingPlaybackWriteRepository
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.cache.invalidatingStats
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.TranscodeCause
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.persistence.rollup.CURRENT_ENRICHMENT_VERSION
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.util.concurrent.atomic.AtomicInteger

class PlaybackWriteEnricherTest :
    FunSpec({
        test("enrichment version constant stays synchronized between PlaybackWriteEnricher and StatsRollupReconciler") {
            PlaybackWriteEnricher.CURRENT_ENRICHMENT_VERSION shouldBe CURRENT_ENRICHMENT_VERSION
        }

        test("PlaybackWriteEnricher normalizes media metadata, GUIDs, platform, subtitle codec, and transcode causes") {
            val raw =
                PlaybackHistoryRecord(
                    id = "enrich-1",
                    serverId = "srv-1",
                    userId = "u-1",
                    media =
                        MediaMetadataRecord(
                            ratingKey = "100",
                            mediaType = " EPISODE ",
                            title = "  Pilot  ",
                            parentTitle = " Season 1 ",
                            grandparentTitle = "  Severance  ",
                            thumbPath = "  /thumb/100  ",
                            librarySectionKey = "  2  ",
                            providerGuid = "  com.plexapp.agents.themoviedb://157336?lang=en  ",
                            grandparentProviderGuid = "  plex://show/abc123  ",
                            durationMs = 3_000_000L,
                        ),
                    player =
                        PlayerRecord(
                            playerName = "Safari",
                            playerPlatform = "Web",
                            playerProduct = "Plex Web",
                            playerMachineId = "web-1",
                        ),
                    streamTech =
                        StreamTechRecord(
                            streamDecision = "transcode",
                            videoDecision = "transcode",
                            audioDecision = "copy",
                            hwTranscode = true,
                            videoCodec = "hevc",
                            audioCodec = "eac3",
                            videoResolution = "4k",
                            container = "mkv",
                            transcodeVideoCodec = "h264",
                            transcodeContainer = "mp4",
                            subtitleCodec = "  pgs  ",
                            subtitleDecision = "burn",
                            serverTranscodeReasons = "  VideoCodecNotSupported  ",
                        ),
                    viewOffsetMs = 2_800_000L,
                    watchedDurationSec = 2_800,
                    completionPercent = 93.33,
                    isWatched = true,
                    startedAtMs = 1_750_000_000_000L,
                    stoppedAtMs = 1_750_002_800_000L,
                )

            val enriched = PlaybackWriteEnricher.enrich(raw, playerPlatformVersion = "macOS 15.0")

            enriched.media.mediaType shouldBe "episode"
            enriched.media.title shouldBe "Pilot"
            enriched.media.parentTitle shouldBe "Season 1"
            enriched.media.grandparentTitle shouldBe "Severance"
            enriched.media.thumbPath shouldBe "/thumb/100"
            enriched.media.librarySectionKey shouldBe "2"
            enriched.media.providerGuid shouldBe "tmdb://157336"
            enriched.media.grandparentProviderGuid.shouldBeNull()
            enriched.player.playerPlatform shouldBe "Safari"
            enriched.streamTech.subtitleCodec shouldBe "pgs"
            enriched.streamTech.serverTranscodeReasons shouldBe "VideoCodecNotSupported"
            enriched.primaryTranscodeCause shouldBe TranscodeCause.SUBTITLE_BURN_IN.code
            enriched.transcodeCauses.shouldNotBeNull()
        }

        test("PlaybackWriteEnricher resolves Jellyfin platform hints and clears transcode causes for direct play") {
            val raw =
                PlaybackHistoryRecord(
                    id = "enrich-2",
                    serverId = "srv-jf",
                    userId = "u-1",
                    media = MediaMetadataRecord(ratingKey = "200", mediaType = "MOVIE", title = "Arrival", durationMs = 6_960_000L),
                    player =
                        PlayerRecord(
                            playerName = "Living Room Shield",
                            playerPlatform = null,
                            playerProduct = "Jellyfin Android TV",
                            playerMachineId = "shield-1",
                        ),
                    streamTech =
                        StreamTechRecord(
                            streamDecision = "direct_play",
                            videoDecision = "direct_play",
                            audioDecision = "direct_play",
                            subtitleCodec = "   ",
                            serverTranscodeReasons = " ",
                        ),
                    viewOffsetMs = 6_500_000L,
                    watchedDurationSec = 6_500,
                    completionPercent = 93.39,
                    isWatched = true,
                    startedAtMs = 1_750_100_000_000L,
                    stoppedAtMs = 1_750_106_500_000L,
                )

            val enriched = PlaybackWriteEnricher.enrich(raw)
            enriched.media.mediaType shouldBe "movie"
            enriched.player.playerPlatform shouldBe "Android TV"
            enriched.streamTech.subtitleCodec.shouldBeNull()
            enriched.streamTech.serverTranscodeReasons.shouldBeNull()
            enriched.primaryTranscodeCause.shouldBeNull()
            enriched.transcodeCauses.shouldBeNull()
        }

        test("StatsInvalidatingPlaybackWriteRepository invalidates StatsResultCache on mutating writes and skips no-op writes") {
            DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(":memory:")).shouldBeRight().use { handle ->
                val servers = ExposedMediaServerRepository(handle)
                val users = ExposedUserRepository(handle)
                servers
                    .upsert(
                        MediaServerRecord(
                            id = "srv-inv",
                            name = "Inv Plex",
                            serverType = "PLEX",
                            machineId = "mach-inv",
                            baseUrl = "http://inv.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                users
                    .upsert(
                        UserRecord(
                            id = "u-inv",
                            serverId = "srv-inv",
                            externalUserId = "1",
                            username = "bob",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val invalidations = AtomicInteger(0)
                val cache = StatsResultCache(maxBytes = 1024 * 1024, ttlMs = 60_000L)
                val writeRepo =
                    StatsInvalidatingPlaybackWriteRepository(
                        delegate = ExposedPlaybackWriteRepository(handle).invalidatingStats(cache),
                        invalidate = { invalidations.incrementAndGet() },
                    )

                val rec1 =
                    PlaybackHistoryRecord(
                        id = "inv-1",
                        serverId = "srv-inv",
                        userId = "u-inv",
                        externalImportKey = "key-inv-1",
                        media = MediaMetadataRecord(ratingKey = "rk-1", mediaType = "movie", title = "Heat", durationMs = 2_000_000L),
                        player = PlayerRecord(playerName = "Web"),
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        viewOffsetMs = 1_000_000L,
                        watchedDurationSec = 1_000,
                        completionPercent = 90.0,
                        isWatched = true,
                        startedAtMs = 1_750_000_000_000L,
                        stoppedAtMs = 1_750_001_000_000L,
                    )
                writeRepo.insertIfAbsentByImportKey(rec1).shouldBeRight() shouldBe true
                invalidations.get() shouldBe 1

                // Duplicate import key is a no-op -> must not invalidate
                writeRepo.insertIfAbsentByImportKey(rec1.copy(id = "inv-dup")).shouldBeRight() shouldBe false
                invalidations.get() shouldBe 1

                // Batch duplicate is also a no-op
                writeRepo.insertBatchIfAbsentByImportKey(listOf(rec1.copy(id = "inv-dup-2"))).shouldBeRight() shouldBe 0
                invalidations.get() shouldBe 1

                // Updating merged session invalidates
                writeRepo.updateMergedSession(rec1.copy(watchedDurationSec = 1_500)).shouldBeRight() shouldBe true
                invalidations.get() shouldBe 2

                // Reconcile when already current is a no-op
                writeRepo.reconcileStatsRollupsIfNeeded().shouldBeRight() shouldBe false
                invalidations.get() shouldBe 2
                writeRepo.reconcileStatsRollupsChunked().shouldBeRight().rebuilt shouldBe false
                invalidations.get() shouldBe 2
            }
        }
    })
