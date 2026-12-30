package app.hononeko.miru.importer.streamystats

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.PlayProvenanceTier
import app.hononeko.miru.domain.PlayRichness
import app.hononeko.miru.importer.core.CanonicalImportRecord
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.port.StreamystatsImportOptions
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Files
import java.nio.file.Path

private const val REAL_ARRIVAL_SESSION_JSON =
    """{
  "id": "sess-real-1", "serverId": "ss-srv-1", "userId": "11112222-3333-4444-5555-666677778888", "userName": null,
  "itemId": "AAAA-BBBB-CCCC", "itemName": "Arrival", "deviceId": "dev-1", "deviceName": "Apple TV 4K",
  "clientName": "Swiftfin", "applicationVersion": "1.2.3", "remoteEndPoint": "10.0.0.15", "playDuration": 3600,
  "startTime": "2025-05-10T20:00:00Z", "endTime": "2025-05-10T21:00:00Z",
  "runtimeTicks": 69600000000, "positionTicks": 68000000000, "percentComplete": 97.7,
  "completed": true, "isActive": false, "isInferred": false, "playMethod": "Transcode",
  "videoCodec": "hevc", "audioCodec": "truehd", "resolutionWidth": 3840, "resolutionHeight": 2160,
  "videoBitRate": 25000000, "audioChannels": 8, "videoRangeType": "HDR10", "isTranscoded": true,
  "transcodingWidth": 1920, "transcodingHeight": 1080, "transcodingVideoCodec": "h264",
  "transcodingAudioCodec": "aac", "transcodingContainer": "ts",
  "transcodingIsVideoDirect": false, "transcodingIsAudioDirect": false,
  "transcodingBitrate": 12000000, "transcodingAudioChannels": 2,
  "transcodingHardwareAccelerationType": "qsv",
  "transcodeReasons": ["VideoCodecNotSupported", "AudioChannelsNotSupported"],
  "rawData": {
    "Type": "Movie", "ProductionYear": 2016, "ParentId": "LIB-MOVIES",
    "ProviderIds": {"Tmdb": "329865", "Imdb": "tt2543164"}
  }
}"""

private const val INFERRED_DUNE_SESSION_JSON =
    """{
  "id": "sess-inferred-1", "serverId": "ss-srv-1", "userId": "99998888-7777-6666-5555-444433332222", "userName": "bob",
  "itemId": "DDDD-EEEE-FFFF", "itemName": "Dune", "playDuration": 9000,
  "lastActivityDate": "2025-05-11T15:00:00Z", "runtimeTicks": 93000000000,
  "percentComplete": 100.0, "completed": true, "isInferred": true,
  "rawData": {"Type": "Movie", "ProductionYear": 2021}
}"""

private const val ACTIVE_ZERO_SESSION_JSON =
    """{
  "id": "sess-active-zero", "serverId": "ss-srv-1", "userId": "11112222-3333-4444-5555-666677778888",
  "itemId": "ITEM-LIVE", "itemName": "Live Item", "playDuration": 0, "isActive": true,
  "startTime": "2025-05-12T10:00:00Z"
}"""

private const val MALFORMED_TIME_SESSION_JSON =
    """{
  "id": "sess-bad-time", "serverId": "ss-srv-1", "userId": "11112222-3333-4444-5555-666677778888",
  "itemId": "ITEM-BAD", "itemName": "Broken Time",
  "startTime": "2025-05-12T12:00:00Z", "endTime": "2025-05-12T11:00:00Z"
}"""

internal fun sampleBackupJson(
    jellyfinSystemId: String = "AABBCCDD-1122-3344-5566-778899001122",
    includeActiveZero: Boolean = true,
    includeMalformed: Boolean = false,
): String {
    val sessions =
        buildList {
            add(REAL_ARRIVAL_SESSION_JSON)
            add(INFERRED_DUNE_SESSION_JSON)
            if (includeActiveZero) add(ACTIVE_ZERO_SESSION_JSON)
            if (includeMalformed) add(MALFORMED_TIME_SESSION_JSON)
        }.joinToString(",\n")
    return """
        {
          "exportInfo": {"timestamp": "2025-06-01T12:00:00Z", "serverName": "Streamy JF", "serverId": "ss-srv-1", "version": "2.11.0"},
          "counts": {"sessions": 4, "hiddenRecommendations": 0},
          "server": {"id": "ss-srv-1", "name": "Streamy JF", "version": "10.10.3", "jellyfinSystemId": "$jellyfinSystemId"},
          "userMerges": {
            "retiredUsers": [{"sourceUserId": "old-u-9", "sourceName": "AliceOld", "targetUserId": "11112222-3333-4444-5555-666677778888"}],
            "accounts": [
              {"id": "11112222-3333-4444-5555-666677778888", "name": "Alice Merged"},
              {"id": "99998888-7777-6666-5555-444433332222", "name": "Bob Account"}
            ]
          },
          "sessions": [$sessions]
        }
    """.trimIndent()
}

class StreamystatsImporterServiceTest :
    FunSpec({
        fun withTempService(
            block: suspend (
                dir: Path,
                serverRepo: ExposedMediaServerRepository,
                userRepo: ExposedUserRepository,
                accountRepo: ExposedAuthAccountRepository,
                historyRepo: ExposedPlaybackHistoryRepository,
                service: StreamystatsImporterService,
            ) -> Unit,
        ) {
            val dir = Files.createTempDirectory("miru-streamystats-svc-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(db)
                val userRepo = ExposedUserRepository(db)
                val accountRepo = ExposedAuthAccountRepository(db)
                val historyRepo = ExposedPlaybackHistoryRepository(db)
                val readRepo = ExposedHistoryReadRepository(db)
                val port =
                    MiruCanonicalHistoryImportPort(
                        mediaServerRepository = serverRepo,
                        userRepository = userRepo,
                        playbackHistoryRepository = historyRepo,
                        authAccountRepository = accountRepo,
                        historyReadRepository = readRepo,
                    )
                val service = StreamystatsImporterService(importPort = port, clock = { 1_750_000_000_000L })
                kotlinx.coroutines.runBlocking {
                    block(dir, serverRepo, userRepo, accountRepo, historyRepo, service)
                }
            } finally {
                db.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("inspect matches jellyfinSystemId, counts inferred/active/retired merges, and reports sparseNativePlayCount") {
            withTempService { dir, serverRepo, userRepo, _, historyRepo, service ->
                val srv =
                    serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "jf-1",
                                name = "Living Room JF",
                                serverType = "jellyfin",
                                machineId = "aabbccdd112233445566778899001122",
                                baseUrl = "http://jf:8096",
                                encryptedToken = null,
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                val user =
                    userRepo
                        .upsert(
                            UserRecord(
                                id = "u-1",
                                serverId = srv.id,
                                externalUserId = "11112222333344445555666677778888",
                                username = "alice",
                                email = "alice@example.test",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                historyRepo
                    .insertBatchIfAbsentByImportKey(
                        listOf(
                            PlaybackHistoryRecord(
                                id = "sparse-1",
                                serverId = srv.id,
                                userId = user.id,
                                externalImportKey = "jellyfin-native:${srv.id}:u1:arrival:1",
                                media =
                                    MediaMetadataRecord(
                                        ratingKey = "aaaabbbbcccc",
                                        mediaType = "movie",
                                        title = "Arrival",
                                        durationMs = 0L,
                                    ),
                                viewOffsetMs = 0L,
                                watchedDurationSec = 0,
                                pausedDurationSec = 0,
                                completionPercent = 100.0,
                                isWatched = true,
                                streamTech = StreamTechRecord(streamDecision = "direct_play"),
                                player = PlayerRecord(),
                                startedAtMs = 1_746_907_200_000L,
                                stoppedAtMs = 1_746_910_800_000L,
                            ),
                        ),
                    ).shouldBeRight()

                val file = dir.resolve("backup.json").also { Files.writeString(it, sampleBackupJson()) }
                val inspect = service.inspect(file).shouldBeRight()
                inspect.suggestedMiruServerId shouldBe "jf-1"
                inspect.totalSessionsScanned shouldBe 3L
                inspect.inferredPlayCount shouldBe 1L
                inspect.activeZeroDurationSkipped shouldBe 1L
                inspect.userCount shouldBe 2
                inspect.retiredMergedUsersCount shouldBe 1
                inspect.miruServers.single().sparseNativePlayCount shouldBe 1L
            }
        }

        test("skips inferred plays by default, preserves accounts/emails, upgrades sparse native play, and is idempotent") {
            withTempService { dir, serverRepo, userRepo, accountRepo, historyRepo, service ->
                val srv =
                    serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "jf-1",
                                name = "JF",
                                serverType = "jellyfin",
                                machineId = "aabbccdd112233445566778899001122",
                                baseUrl = "http://jf:8096",
                                encryptedToken = null,
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                val user =
                    userRepo
                        .upsert(
                            UserRecord(
                                id = "u-alice",
                                serverId = srv.id,
                                externalUserId = "11112222333344445555666677778888",
                                username = "alice",
                                email = "alice-synced@example.test",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                accountRepo
                    .insert(
                        AuthAccountRecord(
                            id = "acc-alice",
                            username = "alice",
                            usernameNormalized = "alice",
                            passwordHash = "synthetic-hash",
                            role = "USER",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                accountRepo.replaceLinkedMediaUserIds("acc-alice", setOf(user.id), createdAtMs = 1_000L).shouldBeRight()
                historyRepo
                    .insertBatchIfAbsentByImportKey(
                        listOf(
                            PlaybackHistoryRecord(
                                id = "sparse-arrival",
                                serverId = srv.id,
                                userId = user.id,
                                externalImportKey = "jellyfin-native:${srv.id}:u1:arrival",
                                media =
                                    MediaMetadataRecord(
                                        ratingKey = "aaaabbbbcccc",
                                        mediaType = "movie",
                                        title = "Arrival",
                                        durationMs = 0L,
                                    ),
                                viewOffsetMs = 0L,
                                watchedDurationSec = 0,
                                pausedDurationSec = 0,
                                completionPercent = 100.0,
                                isWatched = true,
                                streamTech = StreamTechRecord(streamDecision = "direct_play"),
                                player = PlayerRecord(),
                                startedAtMs = 1_746_907_200_000L,
                                stoppedAtMs = 1_746_910_800_000L,
                            ),
                        ),
                    ).shouldBeRight()

                val file = dir.resolve("backup.json").also { Files.writeString(it, sampleBackupJson(includeMalformed = true)) }

                // Dry-run does not mutate DB
                val dry = service.import(file, StreamystatsImportOptions(dryRun = true)).shouldBeRight()
                dry.serverId shouldBe "jf-1"
                dry.inferredPlaysCount shouldBe 1
                dry.inferredPlaysSkipped shouldBe 1
                dry.inferredPlaysEmitted shouldBe 0
                dry.activeZeroDurationSkipped shouldBe 1
                dry.malformedRows shouldBe 1
                dry.historyUpgraded shouldBe 1
                dry.retiredMergedUsersCount shouldBe 1
                historyRepo.query(HistoryFilter(limit = 10)).shouldBeRight().items.single().externalImportKey shouldBe
                    "jellyfin-native:jf-1:u1:arrival"

                // Real import upgrades sparse native play, maps full telemetry, skips inferred
                val real = service.import(file, StreamystatsImportOptions(dryRun = false, serverId = "jf-1")).shouldBeRight()
                real.historyUpgraded shouldBe 1
                real.historyImported shouldBe 0
                real.inferredPlaysSkipped shouldBe 1
                real.retiredMergedUsersCount shouldBe 1
                real.userSummaries.shouldHaveSize(1)

                val saved = historyRepo.query(HistoryFilter(limit = 10)).shouldBeRight().items.single()
                saved.externalImportKey shouldBe "streamystats:jf-1:sess-real-1"
                saved.streamTech.streamDecision shouldBe "transcode"
                saved.streamTech.hwTranscode shouldBe true
                saved.streamTech.videoCodec shouldBe "hevc"
                saved.streamTech.transcodeVideoCodec shouldBe "h264"
                saved.streamTech.videoResolution shouldBe "4k"
                saved.streamTech.transcodeVideoResolution shouldBe "1080p"
                saved.streamTech.bandwidthKbps shouldBe 12_000
                saved.streamTech.hdrToneMapped shouldBe true
                saved.media.year shouldBe 2016
                saved.media.librarySectionKey shouldBe "libmovies"
                saved.player.playerPlatform shouldBe "tvOS"
                saved.player.ipAddress shouldBe "10.0.0.15"

                // Synced email & auth account link preserved (non-destructive userMerges)
                userRepo.findById("u-alice").shouldBeRight()?.email shouldBe "alice-synced@example.test"
                accountRepo.findAccountIdByMediaUserId("u-alice").shouldBeRight() shouldBe "acc-alice"

                // Re-import is idempotent
                val rerun = service.import(file, StreamystatsImportOptions(dryRun = false, serverId = "jf-1")).shouldBeRight()
                rerun.historyImported shouldBe 0
                rerun.historyUpgraded shouldBe 0
                rerun.historySkippedDuplicate shouldBe 1
            }
        }

        test("includeInferred=true keeps inferred plays SPARSE_NATIVE and NEVER upgrades jellyfin-native rows") {
            withTempService { dir, serverRepo, userRepo, _, historyRepo, service ->
                val srv =
                    serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "jf-1",
                                name = "JF",
                                serverType = "jellyfin",
                                machineId = "sys-other",
                                baseUrl = "http://jf:8096",
                                encryptedToken = null,
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                val bob =
                    userRepo
                        .upsert(
                            UserRecord(
                                id = "u-bob",
                                serverId = srv.id,
                                externalUserId = "99998888777766665555444433332222",
                                username = "bob",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                // Existing sparse native play matching inferred Dune timestamp
                val duneTs = java.time.Instant.parse("2025-05-11T15:00:00Z").toEpochMilli()
                historyRepo
                    .insertBatchIfAbsentByImportKey(
                        listOf(
                            PlaybackHistoryRecord(
                                id = "sparse-dune",
                                serverId = srv.id,
                                userId = bob.id,
                                externalImportKey = "jellyfin-native:${srv.id}:bob:dune",
                                media =
                                    MediaMetadataRecord(
                                        ratingKey = "ddddeeeeffff",
                                        mediaType = "movie",
                                        title = "Dune",
                                        durationMs = 0L,
                                    ),
                                viewOffsetMs = 0L,
                                watchedDurationSec = 0,
                                pausedDurationSec = 0,
                                completionPercent = 100.0,
                                isWatched = true,
                                streamTech = StreamTechRecord(streamDecision = "direct_play"),
                                player = PlayerRecord(),
                                startedAtMs = duneTs,
                                stoppedAtMs = duneTs,
                            ),
                        ),
                    ).shouldBeRight()

                val file = dir.resolve("backup.json").also { Files.writeString(it, sampleBackupJson()) }
                val report =
                    service
                        .import(
                            file,
                            StreamystatsImportOptions(
                                dryRun = false,
                                serverId = srv.id,
                                includeInferred = true,
                                upgradeSparsePlays = true,
                                deduplicateExistingPlays = false,
                            ),
                        ).shouldBeRight()

                report.inferredPlaysCount shouldBe 1
                report.inferredPlaysEmitted shouldBe 1
                report.inferredPlaysSkipped shouldBe 0
                report.historyUpgraded shouldBe 0

                val items = historyRepo.query(HistoryFilter(limit = 10)).shouldBeRight().items
                val inferred =
                    items.single {
                        it.media.title == "Dune" && it.externalImportKey?.startsWith("streamystats-inferred:") == true
                    }
                PlayRichness.classifyProvenanceTier(inferred.externalImportKey) shouldBe PlayProvenanceTier.SPARSE_NATIVE
                inferred.watchedDurationSec shouldBe 0
                items.any { it.externalImportKey == "jellyfin-native:${srv.id}:bob:dune" } shouldBe true
            }
        }

        test("rejects non-Jellyfin target server, creates placeholder when unconfigured, and exposes translateToCanonical") {
            withTempService { dir, serverRepo, _, _, _, service ->
                val plex =
                    serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "plex-1",
                                name = "Plex",
                                serverType = "plex",
                                machineId = "plex-m",
                                baseUrl = "http://plex:32400",
                                encryptedToken = null,
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                val file = dir.resolve("backup.json").also { Files.writeString(it, sampleBackupJson()) }

                service
                    .import(file, StreamystatsImportOptions(serverId = plex.id))
                    .shouldBeLeft()
                    .message shouldContain "Jellyfin"

                // No Jellyfin server -> placeholder created on non-dry-run import
                val created = service.import(file, StreamystatsImportOptions(dryRun = false)).shouldBeRight()
                created.historyImported shouldBe 1
                serverRepo.findById(created.serverId).shouldBeRight()?.serverType shouldBe "jellyfin"

                val canonical =
                    StreamystatsImporterService
                        .translateToCanonical(file, exportedAtMs = 1_000L, includeInferred = true)
                        .shouldBeRight()
                canonical.filterIsInstance<CanonicalImportRecord.Manifest>().single().source shouldBe "streamystats"
                val plays = canonical.filterIsInstance<CanonicalImportRecord.Play>()
                plays.shouldHaveSize(2)
                val realPlay = plays.single { it.sourcePlayId == "sess-real-1" }
                realPlay.media.providerGuid shouldBe "tmdb://329865"
                realPlay.media.externalGuids shouldBe listOf("tmdb://329865", "imdb://tt2543164")
                plays.single { it.sourcePlayId == "sess-inferred-1" }.isSynthesizedSparse shouldBe true
            }
        }

        test("enforces defaultMinPlayDurationSeconds on real plays and reports historySkippedShort while keeping inferred plays") {
            val dir = Files.createTempDirectory("miru-streamystats-short-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val port =
                    MiruCanonicalHistoryImportPort(
                        mediaServerRepository = ExposedMediaServerRepository(db),
                        userRepository = ExposedUserRepository(db),
                        playbackHistoryRepository = ExposedPlaybackHistoryRepository(db),
                        historyReadRepository = ExposedHistoryReadRepository(db),
                    )
                val service =
                    StreamystatsImporterService(
                        importPort = port,
                        defaultMinPlayDurationSeconds = 120,
                    )
                val payload =
                    """
                    {
                      "exportInfo": {"version": "2.11.0"},
                      "server": {"id": "ss-1", "name": "JF", "jellyfinSystemId": "SYS-SHORT"},
                      "sessions": [
                        {
                          "id": "short-1", "serverId": "ss-1", "userId": "u1", "userName": "alice",
                          "itemId": "m1", "itemName": "Short Glance", "playDuration": 30,
                          "startTime": "2025-05-01T10:00:00Z", "endTime": "2025-05-01T10:00:30Z",
                          "completed": false, "isInferred": false,
                          "rawData": {"NowPlayingItem": {"Type": "Movie"}}
                        },
                        {
                          "id": "inf-1", "serverId": "ss-1", "userId": "u1", "userName": "alice",
                          "itemId": "m2", "itemName": "Inferred Watch",
                          "lastActivityDate": "2025-05-02T10:00:00Z",
                          "completed": true, "isInferred": true,
                          "rawData": {"NowPlayingItem": {"Type": "Movie"}}
                        }
                      ]
                    }
                    """.trimIndent()
                val file = dir.resolve("short.json").also { Files.writeString(it, payload) }
                val report =
                    kotlinx.coroutines.runBlocking {
                        service.import(file, StreamystatsImportOptions(dryRun = false, includeInferred = true))
                    }.shouldBeRight()
                report.historySkippedShort shouldBe 1
                report.historyImported shouldBe 1
                report.inferredPlaysEmitted shouldBe 1
            } finally {
                db.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
