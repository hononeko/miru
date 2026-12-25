package app.hononeko.miru.importer.core

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.exposed.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import java.nio.file.Files

class MiruCanonicalHistoryImportPortFeatureGatingTest :
    FunSpec({
        fun samplePlays(baseTs: Long): List<CanonicalImportRecord.Play> =
            listOf(
                CanonicalImportRecord.Play(
                    sourcePlayId = "play-movie",
                    userExternalId = "ext-1",
                    userName = "alice",
                    media = CanonicalImportMedia(ratingKey = "m-1", mediaType = "movie", title = "Dune", durationMs = 7_200_000L),
                    watchedDurationSec = 7_000,
                    startedAtMs = baseTs,
                    stoppedAtMs = baseTs + 7_000_000L,
                ),
                CanonicalImportRecord.Play(
                    sourcePlayId = "play-track",
                    userExternalId = "ext-1",
                    userName = "alice",
                    media =
                        CanonicalImportMedia(
                            ratingKey = "t-1",
                            mediaType = "track",
                            title = "Time",
                            parentTitle = "Inception OST",
                            grandparentTitle = "Hans Zimmer",
                            durationMs = 275_000L,
                        ),
                    watchedDurationSec = 270,
                    startedAtMs = baseTs + 10_000_000L,
                    stoppedAtMs = baseTs + 10_270_000L,
                ),
                CanonicalImportRecord.Play(
                    sourcePlayId = "play-live",
                    userExternalId = "ext-1",
                    userName = "alice",
                    media =
                        CanonicalImportMedia(
                            ratingKey = "l-1",
                            mediaType = "live_tv",
                            title = "Evening News",
                            grandparentTitle = "BBC",
                            durationMs = 1_800_000L,
                        ),
                    watchedDurationSec = 900,
                    startedAtMs = baseTs + 20_000_000L,
                    stoppedAtMs = baseTs + 20_900_000L,
                ),
            )

        test("skips disabled track and live_tv plays by default and imports them when features are enabled") {
            val dir = Files.createTempDirectory("miru-import-port-gating-")
            val dbPath = dir.resolve("miru.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            val now = 1_765_000_000_000L
            try {
                val serverRepo = ExposedMediaServerRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                val writeRepo = ExposedPlaybackWriteRepository(handle)
                val readRepo = ExposedHistoryReadRepository(handle)
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            name = "Plex",
                            serverType = "plex",
                            machineId = "mach-1",
                            baseUrl = "http://plex:32400",
                            createdAtMs = now,
                            updatedAtMs = now,
                        ),
                    ).shouldBeRight()

                val manifest = CanonicalImportRecord.Manifest(source = "tautulli", exportedAtMs = now)
                val plays = samplePlays(now - 50_000_000L)

                // 1. Default fail-closed policy (MediaFeaturePolicy.NONE) skips both track and live_tv
                val defaultPort = MiruCanonicalHistoryImportPort(serverRepo, userRepo, writeRepo, historyReadRepository = readRepo)
                val defaultResult =
                    defaultPort
                        .importStream(manifest, CanonicalImportOptions(serverId = "srv-1")) { writer ->
                            for (play in plays) writer.emitPlay(play)
                            Either.Right(Unit)
                        }.shouldBeRight()
                defaultResult.playsRead shouldBe 3
                defaultResult.playsImported shouldBe 1
                defaultResult.playsSkippedUnsupportedMedia shouldBe 2
                readRepo.query(HistoryFilter(serverId = "srv-1")).shouldBeRight().items.map { it.media.mediaType } shouldBe
                    listOf("movie")

                // 2. Enabling MUSIC imports track while still skipping live_tv
                val musicPort =
                    MiruCanonicalHistoryImportPort(
                        mediaServerRepository = serverRepo,
                        userRepository = userRepo,
                        playbackHistoryRepository = writeRepo,
                        historyReadRepository = readRepo,
                        featurePolicy = MediaFeaturePolicy(setOf(MiruFeature.MUSIC)),
                    )
                val musicResult =
                    musicPort
                        .importStream(manifest, CanonicalImportOptions(serverId = "srv-1")) { writer ->
                            for (play in plays) writer.emitPlay(play)
                            Either.Right(Unit)
                        }.shouldBeRight()
                musicResult.playsImported shouldBe 1
                musicResult.playsSkippedExactDuplicate shouldBe 1
                musicResult.playsSkippedUnsupportedMedia shouldBe 1
                val musicMediaTypes = readRepo.query(HistoryFilter(serverId = "srv-1")).shouldBeRight().items.map { it.media.mediaType }
                musicMediaTypes shouldContainExactlyInAnyOrder listOf("movie", "track")

                // 3. Enabling both MUSIC and LIVE_TV imports the remaining live_tv play
                val allPort =
                    MiruCanonicalHistoryImportPort(
                        mediaServerRepository = serverRepo,
                        userRepository = userRepo,
                        playbackHistoryRepository = writeRepo,
                        historyReadRepository = readRepo,
                        featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
                    )
                val allResult =
                    allPort
                        .importStream(manifest, CanonicalImportOptions(serverId = "srv-1")) { writer ->
                            for (play in plays) writer.emitPlay(play)
                            Either.Right(Unit)
                        }.shouldBeRight()
                allResult.playsImported shouldBe 1
                allResult.playsSkippedExactDuplicate shouldBe 2
                allResult.playsSkippedUnsupportedMedia shouldBe 0
                val allMediaTypes = readRepo.query(HistoryFilter(serverId = "srv-1")).shouldBeRight().items.map { it.media.mediaType }
                allMediaTypes shouldContainExactlyInAnyOrder listOf("movie", "track", "live_tv")
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
