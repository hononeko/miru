package app.hononeko.miru.importer.jellystat

import app.hononeko.miru.domain.PlayProvenanceTier
import app.hononeko.miru.domain.PlayRichness
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.CanonicalImportRecord
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.port.JellystatBackupFormat
import app.hononeko.miru.importer.port.JellystatImportOptions
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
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
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.zip.GZIPOutputStream

private const val SERVER_MACHINE_ID = "AA11BB22-CC33-DD44-EE55-FF6677889900"
private const val SERIES_ID = "11111111-1111-1111-1111-111111111111"
private const val SEASON_ID = "22222222-2222-2222-2222-222222222222"
private const val EPISODE_ID = "33333333-3333-3333-3333-333333333333"
private const val COMPOSITE_EPISODE_ID =
    "3333333333333333333333333333333322222222222222222222222222222222"
private const val MOVIE_ID = "44444444-4444-4444-4444-444444444444"
private const val TRACK_ID = "55555555-5555-5555-5555-555555555555"
private const val USER_ALICE_ID = "AAAA1111-2222-3333-4444-555566667777"
private const val USER_BOB_ID = "BBBB1111-2222-3333-4444-555566667777"
private const val LIBRARY_SHOWS_ID = "99990000-0000-0000-0000-000000000001"
private const val LIBRARY_MOVIES_ID = "99990000-0000-0000-0000-000000000002"

private const val EPISODE_RUNTIME_TICKS = 36_000_000_000L // 60 min
private const val MOVIE_RUNTIME_TICKS = 72_000_000_000L // 120 min
private const val ACTIVITY_STOP_ISO = "2025-05-01T20:00:00Z"
private const val IMPORTED_STOP_ISO = "2025-05-02T20:00:00Z"
private const val MOVIE_STOP_ISO = "2025-05-03T21:00:00Z"

private fun compact(id: String): String = id.replace("-", "").lowercase()

private fun writeGzip(
    path: Path,
    content: String,
): Path {
    val bos = ByteArrayOutputStream()
    GZIPOutputStream(bos).use { it.write(content.toByteArray(Charsets.UTF_8)) }
    Files.write(path, bos.toByteArray())
    return path
}

private fun sampleJsonlBackup(): String =
    buildString {
        appendLine("""{"type":"table","table":"jf_users"}""")
        appendLine(
            """{"type":"row","table":"jf_users",""" +
                """"data":{"Id":"$USER_ALICE_ID","Name":"Alice","IsAdministrator":true}}""",
        )
        appendLine("""{"type":"table","table":"jf_libraries"}""")
        appendLine("""{"type":"row","table":"jf_libraries","data":{"Id":"$LIBRARY_SHOWS_ID","Name":"Shows"}}""")
        appendLine("""{"type":"table","table":"jf_library_items"}""")
        appendLine(
            """{"type":"row","table":"jf_library_items","data":{"Id":"$SERIES_ID",""" +
                """"Name":"Severance","Type":"Series","ProductionYear":2022,"ParentId":"$LIBRARY_SHOWS_ID"}}""",
        )
        appendLine(
            """{"type":"row","table":"jf_library_items","data":{"Id":"$MOVIE_ID","Name":"Dune",""" +
                """"Type":"Movie","ProductionYear":2021,"RunTimeTicks":"$MOVIE_RUNTIME_TICKS","ParentId":"$LIBRARY_MOVIES_ID"}}""",
        )
        appendLine("""{"type":"table","table":"jf_library_seasons"}""")
        appendLine(
            """{"type":"row","table":"jf_library_seasons","data":{"Id":"$SEASON_ID",""" +
                """"SeriesId":"$SERIES_ID","Name":"Season 1","IndexNumber":1}}""",
        )
        appendLine("""{"type":"table","table":"jf_library_episodes"}""")
        appendLine(
            """{"type":"row","table":"jf_library_episodes","data":{"Id":"$COMPOSITE_EPISODE_ID",""" +
                """"EpisodeId":"$EPISODE_ID","SeriesId":"$SERIES_ID","SeasonId":"$SEASON_ID",""" +
                """"Name":"Good News About Hell","IndexNumber":1,"ParentIndexNumber":1,""" +
                """"RunTimeTicks":"$EPISODE_RUNTIME_TICKS"}}""",
        )
        appendLine("""{"type":"table","table":"jf_playback_activity"}""")
        // Native episode row: NowPlayingItemId is SeriesId, EpisodeId is real episode ratingKey
        appendLine(
            """{"type":"row","table":"jf_playback_activity","data":{"Id":"101",""" +
                """"UserId":"$USER_ALICE_ID","UserName":"Alice","ServerId":"$SERVER_MACHINE_ID",""" +
                """"NowPlayingItemId":"$SERIES_ID","EpisodeId":"$EPISODE_ID",""" +
                """"NowPlayingItemName":"Good News About Hell","NowPlayingItemType":"Episode",""" +
                """"SeriesName":"Severance","PlaybackDuration":1800,"ActivityDateInserted":"$ACTIVITY_STOP_ISO",""" +
                """"PlayMethod":"Transcode","OriginalContainer":"mkv","RemoteEndPoint":"192.168.1.25",""" +
                """"Client":"Jellyfin Web","DeviceName":"Chrome","DeviceId":"dev-chrome",""" +
                """"ApplicationVersion":"10.10.0","imported":false,""" +
                """"PlayState":{"PositionTicks":18000000000,"AudioStreamIndex":1,"SubtitleStreamIndex":2},""" +
                """"MediaStreams":[{"Type":"Video","Index":0,"Codec":"hevc","Width":3840,"Height":2160,""" +
                """"BitRate":25000000,"VideoRangeType":"DOVIWithHDR10"},""" +
                """{"Type":"Audio","Index":1,"Codec":"truehd","Channels":8,"BitRate":4000000},""" +
                """{"Type":"Subtitle","Index":2,"Codec":"pgssub","DeliveryMethod":"Encode"}],""" +
                """"TranscodingInfo":{"VideoCodec":"h264","AudioCodec":"aac","Container":"mp4",""" +
                """"IsVideoDirect":false,"IsAudioDirect":false,"Width":1920,"Height":1080,""" +
                """"Bitrate":8000000,"AudioChannels":2,"HardwareAccelerationType":"qsv",""" +
                """"TranscodeReasons":["VideoCodecNotSupported","SubtitleCodecNotSupported"]}}}""",
        )
        // Imported Playback Reporting row: NowPlayingItemId is real EpisodeId, EpisodeId is 64-char composite
        appendLine(
            """{"type":"row","table":"jf_playback_activity","data":{"Id":"102",""" +
                """"UserId":"$USER_BOB_ID","UserName":"Bob","ServerId":"$SERVER_MACHINE_ID",""" +
                """"NowPlayingItemId":"$EPISODE_ID","EpisodeId":"$COMPOSITE_EPISODE_ID",""" +
                """"NowPlayingItemName":"Good News About Hell","NowPlayingItemType":"Episode",""" +
                """"PlaybackDuration":3500,"ActivityDateInserted":"$IMPORTED_STOP_ISO",""" +
                """"PlayMethod":"DirectPlay","OriginalContainer":"mkv","Client":"Swiftfin",""" +
                """"DeviceName":"Apple TV","imported":true,""" +
                """"PlayState":"{\"PositionTicks\":35000000000}",""" +
                """"MediaStreams":"[{\"Type\":\"Video\",\"Codec\":\"h264\",\"Width\":1920,\"Height\":1080,""" +
                """\"BitRate\":10000000},{\"Type\":\"Audio\",\"Codec\":\"ac3\",\"Channels\":6}]",""" +
                """"TranscodingInfo":"{\"HardwareAccelerationType\":\"none\"}"}}""",
        )
        // Movie row: EpisodeId is null
        appendLine(
            """{"type":"row","table":"jf_playback_activity","data":{"Id":"103",""" +
                """"UserId":"$USER_ALICE_ID","UserName":"Alice","ServerId":"$SERVER_MACHINE_ID",""" +
                """"NowPlayingItemId":"$MOVIE_ID","EpisodeId":null,"NowPlayingItemName":"Dune",""" +
                """"NowPlayingItemType":"Movie","PlaybackDuration":7200,"ActivityDateInserted":"$MOVIE_STOP_ISO",""" +
                """"PlayMethod":"DirectPlay","OriginalContainer":"mkv","Client":"Jellyfin Android TV",""" +
                """"DeviceName":"SHIELD TV","imported":false}}""",
        )
        // Short audio row (should be filtered by minPlayDurationSeconds = 120 when imported through port)
        appendLine(
            """{"type":"row","table":"jf_playback_activity","data":{"Id":"104",""" +
                """"UserId":"$USER_ALICE_ID","UserName":"Alice","ServerId":"$SERVER_MACHINE_ID",""" +
                """"NowPlayingItemId":"$TRACK_ID","NowPlayingItemName":"Short Track",""" +
                """"NowPlayingItemType":"Audio","PlaybackDuration":5,"ActivityDateInserted":"$MOVIE_STOP_ISO",""" +
                """"PlayMethod":"DirectPlay"}}""",
        )
        // Ignored plugin table & malformed rows
        appendLine("""{"type":"table","table":"jf_playback_reporting_plugin_data"}""")
        appendLine("""{"type":"row","table":"jf_playback_reporting_plugin_data","data":{"ItemId":"$EPISODE_ID"}}""")
        appendLine(
            """{"type":"row","table":"jf_playback_activity","data":{"Id":"105",""" +
                """"NowPlayingItemId":"$MOVIE_ID","NowPlayingItemName":"Bad Date","ActivityDateInserted":"not-a-date"}}""",
        )
        appendLine(
            """{"type":"row","table":"jf_playback_activity","data":{""" +
                """"NowPlayingItemId":"$MOVIE_ID","NowPlayingItemName":"Missing Id",""" +
                """"ActivityDateInserted":"$MOVIE_STOP_ISO"}}""",
        )
        appendLine(
            """{"type":"row","table":"jf_playback_activity","data":{"Id":"106",""" +
                """"NowPlayingItemName":"Missing ItemId","ActivityDateInserted":"$MOVIE_STOP_ISO"}}""",
        )
        appendLine(
            """{"type":"row","table":"jf_playback_activity","data":{"Id":"107",""" +
                """"NowPlayingItemId":"88888888-8888-8888-8888-888888888888",""" +
                """"ActivityDateInserted":"$MOVIE_STOP_ISO"}}""",
        )
    }

private fun sampleLegacyJsonBackup(): String =
    """
    [
      {"jf_users": [{"Id": "$USER_ALICE_ID", "Name": "Alice", "IsAdministrator": true}]},
      {"jf_library_items": [
        {"Id": "$SERIES_ID", "Name": "Severance", "Type": "Series", "ProductionYear": 2022, "ParentId": "$LIBRARY_SHOWS_ID"},
        {"Id": "$MOVIE_ID", "Name": "Dune", "Type": "Movie", "ProductionYear": 2021,
         "RunTimeTicks": $MOVIE_RUNTIME_TICKS, "ParentId": "$LIBRARY_MOVIES_ID"}
      ]},
      {"jf_library_seasons": [
        {"Id": "$SEASON_ID", "SeriesId": "$SERIES_ID", "Name": "Season 1", "IndexNumber": 1}
      ]},
      {"jf_library_episodes": [
        {"Id": "$COMPOSITE_EPISODE_ID", "EpisodeId": "$EPISODE_ID", "SeriesId": "$SERIES_ID",
         "SeasonId": "$SEASON_ID", "Name": "Good News About Hell", "IndexNumber": 1,
         "ParentIndexNumber": 1, "RunTimeTicks": $EPISODE_RUNTIME_TICKS}
      ]},
      {"jf_playback_activity": [
        {"Id": "101", "UserId": "$USER_ALICE_ID", "UserName": "Alice", "ServerId": "$SERVER_MACHINE_ID",
         "NowPlayingItemId": "$SERIES_ID", "EpisodeId": "$EPISODE_ID",
         "NowPlayingItemName": "Good News About Hell", "NowPlayingItemType": "Episode",
         "SeriesName": "Severance", "PlaybackDuration": 1800,
         "ActivityDateInserted": "$ACTIVITY_STOP_ISO", "PlayMethod": "DirectPlay"},
        {"Id": "102", "UserId": "$USER_BOB_ID", "UserName": "Bob", "ServerId": "$SERVER_MACHINE_ID",
         "NowPlayingItemId": "$EPISODE_ID", "EpisodeId": "$COMPOSITE_EPISODE_ID",
         "NowPlayingItemName": "Good News About Hell", "NowPlayingItemType": "Episode",
         "PlaybackDuration": 3500, "ActivityDateInserted": "$IMPORTED_STOP_ISO",
         "PlayMethod": "DirectPlay", "imported": true}
      ], "meta": "ignored"}
    ]
    """.trimIndent()

class JellystatImporterTest :
    FunSpec({
        test("detectFormat sniffs JSONL, legacy JSON, BOM, gzip, and rejects invalid inputs") {
            val tempDir = Files.createTempDirectory("miru-jellystat-reader-test-")
            try {
                val jsonl = Files.writeString(tempDir.resolve("backup.jsonl"), "\uFEFF  \n" + sampleJsonlBackup())
                val legacy = Files.writeString(tempDir.resolve("legacy.json"), "  \r\n" + sampleLegacyJsonBackup())
                val jsonlGz = writeGzip(tempDir.resolve("backup.jsonl.gz"), sampleJsonlBackup())
                val empty = Files.writeString(tempDir.resolve("empty.jsonl"), "   \n")
                val invalid = Files.writeString(tempDir.resolve("bad.txt"), "not json at all")
                val badGzip = Files.write(tempDir.resolve("bad.gz"), byteArrayOf(0x1f, 0x8b.toByte(), 0x00, 0x01))
                // Valid 10-byte gzip header followed by corrupt deflate body (triggers ZipException on sniff read)
                val corruptGzipBody =
                    Files.write(
                        tempDir.resolve("corrupt-body.gz"),
                        byteArrayOf(
                            0x1f, 0x8b.toByte(), 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xff.toByte(),
                            0xde.toByte(), 0xad.toByte(), 0xbe.toByte(), 0xef.toByte(), 0x00, 0x01, 0x02, 0x03,
                        ),
                    )
                // Valid 10-byte gzip header truncated immediately (triggers EOFException on sniff read)
                val truncatedGzip =
                    Files.write(
                        tempDir.resolve("truncated.gz"),
                        byteArrayOf(0x1f, 0x8b.toByte(), 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xff.toByte()),
                    )

                JellystatBackupReader.detectFormat(jsonl).shouldBeRight() shouldBe JellystatBackupFormat.JSONL
                JellystatBackupReader.detectFormat(legacy).shouldBeRight() shouldBe JellystatBackupFormat.LEGACY_JSON
                JellystatBackupReader.detectFormat(jsonlGz, allowGzip = true).shouldBeRight() shouldBe JellystatBackupFormat.JSONL
                JellystatBackupReader.detectFormat(jsonlGz, allowGzip = false).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                JellystatBackupReader.detectFormat(empty).shouldBeLeft()
                JellystatBackupReader.detectFormat(invalid).shouldBeLeft()
                JellystatBackupReader.detectFormat(badGzip).shouldBeLeft()
                JellystatBackupReader.detectFormat(corruptGzipBody).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                JellystatBackupReader.detectFormat(truncatedGzip).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                JellystatBackupReader.detectFormat(tempDir.resolve("missing.jsonl")).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.NotFound>()
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        test("peekFirstServerId extracts normalized ServerId from JSONL and legacy JSON") {
            val tempDir = Files.createTempDirectory("miru-jellystat-peek-test-")
            try {
                val jsonl = Files.writeString(tempDir.resolve("b.jsonl"), sampleJsonlBackup())
                val legacy = Files.writeString(tempDir.resolve("b.json"), sampleLegacyJsonBackup())
                val noServer = Files.writeString(tempDir.resolve("n.jsonl"), """{"type":"row","table":"jf_users","data":{"Id":"u1"}}""")

                JellystatBackupReader.peekFirstServerId(jsonl) shouldBe compact(SERVER_MACHINE_ID)
                JellystatBackupReader.peekFirstServerId(legacy) shouldBe compact(SERVER_MACHINE_ID)
                JellystatBackupReader.peekFirstServerId(noServer) shouldBe null
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        test("handles oversized JSONL lines and legacy JSON objects without failing the stream") {
            val tempDir = Files.createTempDirectory("miru-jellystat-oversize-test-")
            try {
                val huge = "x".repeat(MAX_JELLYSTAT_RECORD_CHARS + 1024)
                val jsonl =
                    Files.writeString(
                        tempDir.resolve("huge.jsonl"),
                        """
                        {"type":"row","table":"jf_playback_activity","data":{"Id":"big","NowPlayingItemName":"$huge"}}
                        {"type":"row","table":"jf_users","data":{"Id":"$USER_ALICE_ID","Name":"Alice"}}
                        not-valid-json
                        """.trimIndent(),
                    )
                val warnings = mutableListOf<String>()
                val tables = mutableListOf<String>()
                val stats =
                    JellystatBackupReader.streamRows(jsonl, warnings) { table, _ ->
                        tables += table
                        arrow.core.Either.Right(true)
                    }.shouldBeRight()
                stats.malformedRecords shouldBe 2
                tables shouldBe listOf("jf_users")
                warnings.any { it.contains("exceeds maximum record size") } shouldBe true

                val legacy =
                    Files.writeString(
                        tempDir.resolve("huge.json"),
                        """[{"jf_playback_activity":[""" +
                            """{"Id":"big","NowPlayingItemName":"$huge"},""" +
                            """{"Id":"ok","NowPlayingItemId":"$MOVIE_ID","NowPlayingItemName":"Dune",""" +
                            """"ActivityDateInserted":"$MOVIE_STOP_ISO"}]}]""",
                    )
                val legWarnings = mutableListOf<String>()
                val legIds = mutableListOf<String?>()
                val legStats =
                    JellystatBackupReader.streamRows(legacy, legWarnings) { _, row ->
                        legIds += row.stringOrNull("Id")
                        arrow.core.Either.Right(true)
                    }.shouldBeRight()
                legStats.malformedRecords shouldBe 1
                legIds shouldBe listOf("ok")
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        test("translateToCanonical resolves episode ID inversion, imported trap, ticks, timestamps, and rich telemetry") {
            val tempDir = Files.createTempDirectory("miru-jellystat-canon-test-")
            try {
                val jsonl = Files.writeString(tempDir.resolve("backup.jsonl"), sampleJsonlBackup())
                val warnings = mutableListOf<String>()
                val records = JellystatImporterService.translateToCanonical(jsonl, exportedAtMs = 1_700_000_000_000L, warnings = warnings)
                    .shouldBeRight()

                val manifest = records.filterIsInstance<CanonicalImportRecord.Manifest>().single()
                manifest.source shouldBe "jellystat"
                manifest.sourceServerType shouldBe "jellyfin"

                val users = records.filterIsInstance<CanonicalImportRecord.User>()
                users.map { it.externalUserId } shouldBe listOf(compact(USER_ALICE_ID), compact(USER_BOB_ID))

                val plays = records.filterIsInstance<CanonicalImportRecord.Play>()
                plays shouldHaveSize 4

                // Play 101: native episode row (NowPlayingItemId was series, EpisodeId was real episode)
                val p101 = plays.single { it.sourcePlayId == "101" }
                p101.media.ratingKey shouldBe compact(EPISODE_ID)
                p101.media.mediaType shouldBe "episode"
                p101.media.title shouldBe "Good News About Hell"
                p101.media.parentTitle shouldBe "Season 1"
                p101.media.grandparentTitle shouldBe "Severance"
                p101.media.parentIndex shouldBe 1
                p101.media.mediaIndex shouldBe 1
                p101.media.durationMs shouldBe 3_600_000L
                p101.media.librarySectionKey shouldBe compact(LIBRARY_SHOWS_ID)
                p101.media.year shouldBe 2022
                p101.stoppedAtMs shouldBe Instant.parse(ACTIVITY_STOP_ISO).toEpochMilli()
                p101.startedAtMs shouldBe p101.stoppedAtMs - 1_800_000L
                p101.watchedDurationSec shouldBe 1800
                p101.viewOffsetMs shouldBe 1_800_000L
                p101.hasMeasuredDuration shouldBe true
                p101.player.ipAddress shouldBe "192.168.1.25"
                p101.player.playerProduct shouldBe "Jellyfin Web"
                p101.player.playerPlatform shouldBe "Chrome"
                p101.player.playerName shouldBe "Chrome"
                p101.player.playerMachineId shouldBe "dev-chrome"
                p101.player.playerPlatformVersion shouldBe "10.10.0"
                p101.streamTech.streamDecision shouldBe "transcode"
                p101.streamTech.videoDecision shouldBe "transcode"
                p101.streamTech.audioDecision shouldBe "transcode"
                p101.streamTech.hwTranscode shouldBe true
                p101.streamTech.videoCodec shouldBe "hevc"
                p101.streamTech.transcodeVideoCodec shouldBe "h264"
                p101.streamTech.audioCodec shouldBe "truehd"
                p101.streamTech.transcodeAudioCodec shouldBe "aac"
                p101.streamTech.audioChannels shouldBe 8
                p101.streamTech.transcodeAudioChannels shouldBe 2
                p101.streamTech.videoResolution shouldBe "4k"
                p101.streamTech.transcodeVideoResolution shouldBe "1080p"
                p101.streamTech.container shouldBe "mkv"
                p101.streamTech.transcodeContainer shouldBe "mp4"
                p101.streamTech.bandwidthKbps shouldBe 8_000
                p101.streamTech.subtitleDecision shouldBe "burn"
                p101.streamTech.subtitleCodec shouldBe "pgs"
                p101.streamTech.hdrToneMapped shouldBe true
                p101.streamTech.serverTranscodeReasons shouldBe listOf("VideoCodecNotSupported", "SubtitleCodecNotSupported")

                // Play 102: imported = true double-trap (composite EpisodeId, real EpisodeId in NowPlayingItemId, stringified JSON)
                val p102 = plays.single { it.sourcePlayId == "102" }
                p102.media.ratingKey shouldBe compact(EPISODE_ID)
                p102.media.mediaType shouldBe "episode"
                p102.media.grandparentTitle shouldBe "Severance"
                p102.viewOffsetMs shouldBe 3_500_000L
                p102.streamTech.streamDecision shouldBe "direct_play"
                p102.streamTech.hwTranscode shouldBe false
                p102.streamTech.videoCodec shouldBe "h264"
                p102.streamTech.audioCodec shouldBe "ac3"
                p102.streamTech.bandwidthKbps shouldBe 10_000
                p102.player.playerPlatform shouldBe "tvOS"

                // Play 103: movie
                val p103 = plays.single { it.sourcePlayId == "103" }
                p103.media.ratingKey shouldBe compact(MOVIE_ID)
                p103.media.mediaType shouldBe "movie"
                p103.media.durationMs shouldBe 7_200_000L
                p103.media.year shouldBe 2021
                p103.media.librarySectionKey shouldBe compact(LIBRARY_MOVIES_ID)
                p103.player.playerPlatform shouldBe "Android TV"

                // Play 104: audio track
                val p104 = plays.single { it.sourcePlayId == "104" }
                p104.media.mediaType shouldBe "track"

                // Malformed rows produced warnings
                warnings.shouldHaveSize(4)

                // Verify legacy JSON produces matching episode resolution for 101 & 102
                val legacy = Files.writeString(tempDir.resolve("legacy.json"), sampleLegacyJsonBackup())
                val legacyPlays =
                    JellystatImporterService.translateToCanonical(legacy, exportedAtMs = 1_700_000_000_000L)
                        .shouldBeRight()
                        .filterIsInstance<CanonicalImportRecord.Play>()
                legacyPlays.map { it.sourcePlayId to it.media.ratingKey } shouldBe listOf(
                    "101" to compact(EPISODE_ID),
                    "102" to compact(EPISODE_ID),
                )
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        test("imports into SQLite, upgrades sparse native Jellyfin plays, filters short plays, and is idempotent") {
            val tempDir = Files.createTempDirectory("miru-jellystat-e2e-test-")
            try {
                val dbHandle =
                    DatabaseFactory
                        .createAndMigrate(DatabaseConfig.Sqlite(tempDir.resolve("miru.db").toString()))
                        .shouldBeRight()
                dbHandle.use { handle ->
                    val serverRepo = ExposedMediaServerRepository(handle)
                    val userRepo = ExposedUserRepository(handle)
                    val writeRepo = ExposedPlaybackWriteRepository(handle)
                    val readRepo = ExposedHistoryReadRepository(handle)
                    val port =
                        MiruCanonicalHistoryImportPort(
                            mediaServerRepository = serverRepo,
                            userRepository = userRepo,
                            playbackHistoryRepository = writeRepo,
                            authAccountRepository = ExposedAuthAccountRepository(handle),
                            historyReadRepository = readRepo,
                            featurePolicy = MediaFeaturePolicy(setOf(MiruFeature.MUSIC)),
                        )
                    val service = JellystatImporterService(importPort = port, defaultMinPlayDurationSeconds = 120)

                    // Seed matching Jellyfin server + Alice + sparse native movie play
                    val now = 1_700_000_000_000L
                    val server =
                        serverRepo
                            .upsert(
                                MediaServerRecord(
                                    id = "jf-1",
                                    name = "Home Jellyfin",
                                    serverType = "jellyfin",
                                    machineId = compact(SERVER_MACHINE_ID),
                                    baseUrl = "http://jellyfin:8096",
                                    encryptedToken = null,
                                    createdAtMs = now,
                                    updatedAtMs = now,
                                ),
                            ).shouldBeRight()
                    val alice =
                        userRepo
                            .upsert(
                                UserRecord(
                                    id = "user-alice",
                                    serverId = server.id,
                                    externalUserId = compact(USER_ALICE_ID),
                                    username = "Alice",
                                    displayName = "Alice",
                                    isAdmin = true,
                                    createdAtMs = now,
                                    updatedAtMs = now,
                                ),
                            ).shouldBeRight()
                    val movieStoppedMs = Instant.parse(MOVIE_STOP_ISO).toEpochMilli()
                    writeRepo
                        .insertIfAbsentByImportKey(
                            PlaybackHistoryRecord(
                                id = "sparse-movie-1",
                                serverId = server.id,
                                userId = alice.id,
                                externalImportKey =
                                    "jellyfin-native:${server.id}:${compact(USER_ALICE_ID)}:" +
                                        "${compact(MOVIE_ID)}:$movieStoppedMs",
                                media =
                                    MediaMetadataRecord(
                                        ratingKey = compact(MOVIE_ID),
                                        mediaType = "movie",
                                        title = "Dune",
                                        durationMs = 7_200_000L,
                                    ),
                                viewOffsetMs = 0L,
                                watchedDurationSec = 0,
                                isWatched = true,
                                completionPercent = 100.0,
                                streamTech = StreamTechRecord(streamDecision = "direct_play"),
                                player = PlayerRecord(),
                                startedAtMs = movieStoppedMs,
                                stoppedAtMs = movieStoppedMs,
                            ),
                        ).shouldBeRight()

                    val backupFile = writeGzip(tempDir.resolve("backup.jsonl.gz"), sampleJsonlBackup())

                    // Dry-run preview first
                    val dryReport =
                        service.import(backupFile, JellystatImportOptions(dryRun = true)).shouldBeRight()
                    dryReport.dryRun shouldBe true
                    dryReport.serverId shouldBe server.id
                    dryReport.suggestedServerId shouldBe server.id
                    dryReport.detectedFormat shouldBe JellystatBackupFormat.JSONL
                    dryReport.historyRowsRead shouldBe 8
                    dryReport.historyImported shouldBe 2 // 101 + 102
                    dryReport.historyUpgraded shouldBe 1 // 103 upgrades sparse-movie-1
                    dryReport.historySkippedShort shouldBe 1 // 104 (30s < 120s)
                    dryReport.malformedRows shouldBe 4
                    dryReport.users.shouldHaveSize(2)

                    // Real import
                    val report =
                        service.import(backupFile, JellystatImportOptions(dryRun = false)).shouldBeRight()
                    report.historyImported shouldBe 2
                    report.historyUpgraded shouldBe 1
                    report.historySkippedShort shouldBe 1
                    report.usersUpserted shouldBe 2

                    val upgraded = readRepo.findById("sparse-movie-1").shouldBeRight().shouldNotBeNull()
                    upgraded.externalImportKey shouldBe "jellystat:${server.id}:103"
                    PlayRichness.classifyProvenanceTier(upgraded.externalImportKey) shouldBe PlayProvenanceTier.RICH_IMPORT
                    upgraded.player.playerProduct shouldBe "Jellyfin Android TV"

                    // Idempotent re-run
                    val repeat =
                        service.import(backupFile, JellystatImportOptions(dryRun = false)).shouldBeRight()
                    repeat.historyImported shouldBe 0
                    repeat.historyUpgraded shouldBe 0
                    repeat.historySkippedDuplicate shouldBe 3 // 101 + 102 + 103
                }
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        test("creates placeholder server when none exist on commit and errors when multiple Jellyfin servers lack serverId") {
            val tempDir = Files.createTempDirectory("miru-jellystat-servers-test-")
            try {
                val dbHandle =
                    DatabaseFactory
                        .createAndMigrate(DatabaseConfig.Sqlite(tempDir.resolve("miru.db").toString()))
                        .shouldBeRight()
                dbHandle.use { handle ->
                    val serverRepo = ExposedMediaServerRepository(handle)
                    val port =
                        MiruCanonicalHistoryImportPort(
                            mediaServerRepository = serverRepo,
                            userRepository = ExposedUserRepository(handle),
                            playbackHistoryRepository = ExposedPlaybackWriteRepository(handle),
                            historyReadRepository = ExposedHistoryReadRepository(handle),
                        )
                    val service = JellystatImporterService(importPort = port)
                    val backupFile = Files.writeString(tempDir.resolve("b.json"), sampleLegacyJsonBackup())

                    // 0 servers, dryRun -> dry-run-server (does not create placeholder)
                    val dry = service.import(backupFile, JellystatImportOptions(dryRun = true)).shouldBeRight()
                    dry.serverId shouldBe "dry-run-server"
                    serverRepo.findAll().shouldBeRight() shouldHaveSize 0

                    // 0 servers, commit -> creates Jellystat Import placeholder
                    val committed = service.import(backupFile, JellystatImportOptions(dryRun = false)).shouldBeRight()
                    committed.serverId shouldBe serverRepo.findAll().shouldBeRight().single().id

                    // 2 non-matching Jellyfin servers without serverId -> ValidationError
                    serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "jf-2",
                                name = "Second JF",
                                serverType = "jellyfin",
                                machineId = "other-machine-id",
                                baseUrl = "http://jf2:8096",
                                encryptedToken = null,
                                createdAtMs = 1L,
                                updatedAtMs = 1L,
                            ),
                        ).shouldBeRight()
                    val err = service.import(backupFile, JellystatImportOptions(dryRun = true)).shouldBeLeft()
                    err.shouldBeInstanceOf<MiruError.ValidationError>()
                    err.message shouldContain "Multiple Jellyfin servers"
                }
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        test("rejects gzip bombs exceeding maxUncompressedBytes with PayloadTooLarge") {
            val tempDir = Files.createTempDirectory("miru-jellystat-bomb-test-")
            try {
                val payload =
                    buildString {
                        appendLine("""{"type":"row","table":"jf_users","data":{"Id":"u-1","Name":"Alice"}}""")
                        append(
                            """{"type":"row","table":"jf_playback_activity","data":{"Id":"1",""" +
                                """"UserId":"u-1","NowPlayingItemId":"m-1","NowPlayingItemName":"${"a".repeat(2_048)}",""" +
                                """"ActivityDateInserted":"$MOVIE_STOP_ISO"}}""",
                        )
                    }
                val gzFile = writeGzip(tempDir.resolve("bomb.jsonl.gz"), payload)

                val directErr =
                    JellystatBackupReader
                        .streamRows(
                            path = gzFile,
                            warnings = mutableListOf(),
                            maxUncompressedBytes = 512L,
                        ) { _, _ -> arrow.core.Either.Right(true) }
                        .shouldBeLeft()
                directErr.shouldBeInstanceOf<MiruError.PayloadTooLarge>()

                val dbHandle =
                    DatabaseFactory
                        .createAndMigrate(DatabaseConfig.Sqlite(tempDir.resolve("miru.db").toString()))
                        .shouldBeRight()
                dbHandle.use { handle ->
                    val port =
                        MiruCanonicalHistoryImportPort(
                            mediaServerRepository = ExposedMediaServerRepository(handle),
                            userRepository = ExposedUserRepository(handle),
                            playbackHistoryRepository = ExposedPlaybackWriteRepository(handle),
                        )
                    val service = JellystatImporterService(importPort = port, maxUncompressedBytes = 512L)
                    service
                        .import(gzFile, JellystatImportOptions(dryRun = true))
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.PayloadTooLarge>()
                }
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        test("rejects explicit non-Jellyfin serverId and reports unsupported media and SeriesName fallback") {
            val tempDir = Files.createTempDirectory("miru-jellystat-review-test-")
            try {
                val dbHandle =
                    DatabaseFactory
                        .createAndMigrate(DatabaseConfig.Sqlite(tempDir.resolve("miru.db").toString()))
                        .shouldBeRight()
                dbHandle.use { handle ->
                    val serverRepo = ExposedMediaServerRepository(handle)
                    serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "plex-1",
                                name = "Home Plex",
                                serverType = "plex",
                                machineId = "plex-machine-1",
                                baseUrl = "http://plex:32400",
                                encryptedToken = null,
                                createdAtMs = 1L,
                                updatedAtMs = 1L,
                            ),
                        ).shouldBeRight()
                    serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "jf-1",
                                name = "Home JF",
                                serverType = "jellyfin",
                                machineId = "jf-machine-1",
                                baseUrl = "http://jf:8096",
                                encryptedToken = null,
                                createdAtMs = 1L,
                                updatedAtMs = 1L,
                            ),
                        ).shouldBeRight()
                    val port =
                        MiruCanonicalHistoryImportPort(
                            mediaServerRepository = serverRepo,
                            userRepository = ExposedUserRepository(handle),
                            playbackHistoryRepository = ExposedPlaybackWriteRepository(handle),
                            historyReadRepository = ExposedHistoryReadRepository(handle),
                            featurePolicy = MediaFeaturePolicy.NONE,
                        )
                    val service = JellystatImporterService(importPort = port, defaultMinPlayDurationSeconds = 90)
                    val backup =
                        Files.writeString(
                            tempDir.resolve("review.jsonl"),
                            buildString {
                                appendLine("""{"type":"row","table":"jf_users","data":{"Id":"u1","Name":"Alice"}}""")
                                // SeriesName-only row with no EpisodeId and no NowPlayingItemType
                                appendLine(
                                    """{"type":"row","table":"jf_playback_activity","data":{"Id":"s-1",""" +
                                        """"UserId":"u1","NowPlayingItemId":"ep-raw",""" +
                                        """"NowPlayingItemName":"Pilot","SeriesName":"Orphan Show",""" +
                                        """"PlaybackDuration":1800,"ActivityDateInserted":"$MOVIE_STOP_ISO"}}""",
                                )
                                // Unsupported audio track (MUSIC disabled)
                                appendLine(
                                    """{"type":"row","table":"jf_playback_activity","data":{"Id":"a-1",""" +
                                        """"UserId":"u1","NowPlayingItemId":"tr-1",""" +
                                        """"NowPlayingItemName":"Song","NowPlayingItemType":"Audio",""" +
                                        """"PlaybackDuration":240,"ActivityDateInserted":"$MOVIE_STOP_ISO"}}""",
                                )
                                // Short movie (60s < service default 90s when option minPlayDurationSeconds is null)
                                appendLine(
                                    """{"type":"row","table":"jf_playback_activity","data":{"Id":"m-short",""" +
                                        """"UserId":"u1","NowPlayingItemId":"mv-1",""" +
                                        """"NowPlayingItemName":"Trailer","NowPlayingItemType":"Movie",""" +
                                        """"PlaybackDuration":60,"ActivityDateInserted":"$MOVIE_STOP_ISO"}}""",
                                )
                            },
                        )

                    val badServer =
                        service.import(backup, JellystatImportOptions(dryRun = true, serverId = "plex-1")).shouldBeLeft()
                    badServer.shouldBeInstanceOf<MiruError.ValidationError>()
                    badServer.fieldErrors["serverId"] shouldBe "must reference a Jellyfin server"

                    val canonicalPlays =
                        JellystatImporterService
                            .translateToCanonical(backup, exportedAtMs = 1_700_000_000_000L)
                            .shouldBeRight()
                            .filterIsInstance<CanonicalImportRecord.Play>()
                    canonicalPlays.single { it.sourcePlayId == "s-1" }.media.mediaType shouldBe "episode"

                    val report = service.import(backup, JellystatImportOptions(dryRun = true, serverId = "jf-1")).shouldBeRight()
                    report.historyImported shouldBe 1
                    report.historySkippedShort shouldBe 1
                    report.historySkippedUnsupportedMedia shouldBe 1
                    report.users.single().playsSkippedUnsupportedMedia shouldBe 1
                }
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        test("legacy JSON reader handles escapes, non-array metadata, malformed rows, and syntax errors") {
            val tempDir = Files.createTempDirectory("miru-jellystat-legacy-edge-test-")
            try {
                val trickyLegacy =
                    Files.writeString(
                        tempDir.resolve("tricky.json"),
                        """
                        [
                          {
                            "version": "1.0",
                            "nested": {"a": [1, true, null, "x\"y\\z"]},
                            "flag": false,
                            "list": [1, 2, {"k": "v"}],
                            "jf_users": [
                              null,
                              {"Id": "u1", "Name": "A\u0042\n\t\r\b\f\/\"\\"}
                            ]
                          },
                          {"jf_playback_activity": [{bad json}, {"Id": "1", "NowPlayingItemName": "Ok"}]}
                        ]
                        """.trimIndent(),
                    )
                val warnings = mutableListOf<String>()
                val rows = mutableListOf<Pair<String, String?>>()
                val stats =
                    JellystatBackupReader
                        .streamRows(trickyLegacy, warnings) { table, row ->
                            rows += table to row.stringOrNull("Name")
                            arrow.core.Either.Right(true)
                        }.shouldBeRight()
                stats.malformedRecords shouldBe 1
                rows.single { it.first == "jf_users" }.second shouldContain "AB"

                val badInputs =
                    listOf(
                        "[123]",
                        "[{123: []}]",
                        """[{"jf_users" []}]""",
                        """[{"jf_users": [{"Id": "u1"""",
                        """[{"unterminated""",
                        """[{"\u12""",
                        """[{"\uZZZZ": []}]""",
                        // Truncated right after a valid activity row (missing table ']', wrapper '}', root ']')
                        """[{"jf_playback_activity":[{"Id":"1","NowPlayingItemId":"$MOVIE_ID",""" +
                            """"NowPlayingItemName":"Dune","ActivityDateInserted":"$MOVIE_STOP_ISO"}""",
                        // Truncated inside wrapper object (table ']' closed, wrapper '}' and root ']' missing)
                        """[{"jf_playback_activity":[{"Id":"1","NowPlayingItemId":"$MOVIE_ID",""" +
                            """"NowPlayingItemName":"Dune","ActivityDateInserted":"$MOVIE_STOP_ISO"}]""",
                        // Truncated before root ']' (wrapper '}' closed, root ']' missing)
                        """[{"jf_playback_activity":[{"Id":"1","NowPlayingItemId":"$MOVIE_ID",""" +
                            """"NowPlayingItemName":"Dune","ActivityDateInserted":"$MOVIE_STOP_ISO"}]}""",
                        // Truncated right after key colon in wrapper object
                        """[{"jf_playback_activity":""",
                        // Truncated inside skipped composite object
                        """[{"meta":{"nested":1}""",
                    )
                badInputs.forEachIndexed { idx, content ->
                    val f = Files.writeString(tempDir.resolve("bad-$idx.json"), content)
                    JellystatBackupReader
                        .streamRows(f, mutableListOf()) { _, _ -> arrow.core.Either.Right(true) }
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()
                }

                // Prefix peek tolerates truncated legacy JSON once ServerId is seen
                val truncatedPeek =
                    Files.writeString(
                        tempDir.resolve("peek-trunc.json"),
                        """[{"jf_playback_activity":[{"Id":"1","ServerId":"$SERVER_MACHINE_ID"}""",
                    )
                JellystatBackupReader.peekFirstServerId(truncatedPeek) shouldBe compact(SERVER_MACHINE_ID)

                // Cooperative cancellation during drain inside oversized record
                val cancelledFile =
                    Files.writeString(
                        tempDir.resolve("cancel.jsonl"),
                        """{"type":"row","table":"jf_users","data":{"Name":"${"x".repeat(20_000)}"}}""",
                    )
                var threwCancellation = false
                val job =
                    launch(Dispatchers.Default) {
                        cancel("stop")
                        try {
                            JellystatBackupReader.streamRows(cancelledFile, mutableListOf()) { _, _ ->
                                arrow.core.Either.Right(true)
                            }
                        } catch (_: CancellationException) {
                            threwCancellation = true
                        }
                    }
                job.join()
                threwCancellation shouldBe true
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }
    })
