package app.hononeko.miru.importer.streamystats

import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

private fun gzipBytes(raw: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    GZIPOutputStream(out).use { it.write(raw) }
    return out.toByteArray()
}

class StreamystatsBackupReaderTest :
    FunSpec({
        test("streams BOM-prefixed JSON and gzipped backups with huge rawData skipped in O(1) memory") {
            val dir = Files.createTempDirectory("miru-streamystats-reader-")
            try {
                val bigPadding = "x".repeat(250_000)
                val payload =
                    "\uFEFF" +
                        """
                        {
                          "sessions": [
                            {
                              "id": "sess-1",
                              "serverId": "ss-1",
                              "userId": "User-AAA-BBB",
                              "userName": "Am\u00e9lie \uD83D\uDE00",
                              "itemId": "ITEM-111-222",
                              "itemName": "Pilot",
                              "seriesId": "SERIES-99",
                              "seriesName": "Andor",
                              "playDuration": 1800.0,
                              "startTime": "2025-05-01T10:00:00Z",
                              "endTime": "2025-05-01T10:30:00Z",
                              "runtimeTicks": 18000000000,
                              "positionTicks": 17500000000,
                              "percentComplete": 97.2,
                              "completed": true,
                              "isInferred": false,
                              "isTranscoded": true,
                              "transcodingIsVideoDirect": false,
                              "transcodingIsAudioDirect": true,
                              "transcodingHardwareAccelerationType": "vaapi",
                              "transcodeReasons": ["VideoCodecNotSupported", "ContainerBitrateExceedsLimit"],
                              "unknownNested": {"a": [1, 2, {"b": true}]},
                              "rawData": {
                                "People": [{"Name": "$bigPadding"}, {"Name": "$bigPadding"}],
                                "Type": "Episode",
                                "IndexNumber": 1,
                                "ParentIndexNumber": 2,
                                "ProductionYear": 2025,
                                "SeasonName": "Season 2",
                                "ParentId": "LIB-ABC-123",
                                "ProviderIds": {"Tmdb": "83867", "Imdb": "tt9253284", "EmptyVal": null}
                              }
                            }
                          ],
                          "userMerges": {
                            "retiredUsers": [
                              {"sourceUserId": "old-1", "sourceName": "Old", "targetUserId": "User-AAA-BBB"},
                              {"sourceUserId": "old-2", "sourceName": "Old2", "targetUserId": "User-AAA-BBB"}
                            ],
                            "accounts": [
                              {"id": "User-AAA-BBB", "name": "Amelie"}
                            ]
                          },
                          "server": {
                            "id": "ss-1",
                            "name": "Home JF",
                            "version": "10.10.0",
                            "jellyfinSystemId": "SYS-1234-5678",
                            "excludedUserIds": ["u-ex-1"],
                            "excludedLibraryIds": ["lib-ex-1", "lib-ex-2"]
                          },
                          "counts": {"sessions": 1, "hiddenRecommendations": 3},
                          "exportInfo": {
                            "timestamp": "2025-05-02T00:00:00Z",
                            "serverName": "Home JF",
                            "serverId": "ss-1",
                            "version": "2.9.0",
                            "exportType": "full"
                          }
                        }
                        """.trimIndent()

                val jsonFile = dir.resolve("backup.json")
                Files.write(jsonFile, payload.toByteArray(Charsets.UTF_8))
                val gzFile = dir.resolve("backup.json.gz")
                Files.write(gzFile, gzipBytes(payload.toByteArray(Charsets.UTF_8)))

                for (candidate in listOf(jsonFile, gzFile)) {
                    StreamystatsBackupReader.validateJsonObjectHeader(jsonFile).shouldBeRight()
                    val seen = mutableListOf<StreamystatsRawSession>()
                    val envelope =
                        StreamystatsBackupReader
                            .streamBackup(candidate) { session, _ ->
                                seen += session
                                Either.Right(Unit)
                            }.shouldBeRight()

                    seen.shouldHaveSize(1)
                    val s = seen.first()
                    s.id shouldBe "sess-1"
                    s.userName shouldBe "Amélie 😀"
                    s.playDuration shouldBe 1800L
                    s.transcodeReasons shouldBe listOf("VideoCodecNotSupported", "ContainerBitrateExceedsLimit")
                    val raw = s.rawData.shouldNotBeNull()
                    raw.type shouldBe "Episode"
                    raw.indexNumber shouldBe 1
                    raw.parentIndexNumber shouldBe 2
                    raw.productionYear shouldBe 2025
                    raw.seasonName shouldBe "Season 2"
                    raw.parentId shouldBe "LIB-ABC-123"
                    raw.providerIds shouldBe mapOf("Tmdb" to "83867", "Imdb" to "tt9253284")

                    envelope.exportInfo.version shouldBe "2.9.0"
                    envelope.counts.sessions shouldBe 1L
                    envelope.server.jellyfinSystemId shouldBe "SYS-1234-5678"
                    envelope.server.excludedUserCount shouldBe 1
                    envelope.server.excludedLibraryCount shouldBe 2
                    envelope.userMerges.retiredUsersCount shouldBe 2
                    envelope.userMerges.accounts["User-AAA-BBB"] shouldBe "Amelie"
                    envelope.sessionsSeen shouldBe 1L
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("rejects empty files, non-object headers, missing sessions, malformed escapes, depth overflow, and zip bombs") {
            val dir = Files.createTempDirectory("miru-streamystats-reader-err-")
            try {
                val empty = dir.resolve("empty.json").also { Files.writeString(it, "") }
                StreamystatsBackupReader.validateJsonObjectHeader(empty).shouldBeLeft().message shouldContain "empty"

                val arrayRoot = dir.resolve("arr.json").also { Files.writeString(it, "  [1,2,3]") }
                StreamystatsBackupReader.validateJsonObjectHeader(arrayRoot).shouldBeLeft().message shouldContain "top-level"

                val missingSessions = dir.resolve("no-sessions.json").also { Files.writeString(it, """{"exportInfo":{}}""") }
                StreamystatsBackupReader.streamBackup(missingSessions) { _, _ -> Either.Right(Unit) }
                    .shouldBeLeft()
                    .message shouldContain "sessions"

                val badEscape =
                    dir.resolve("bad-esc.json").also {
                        Files.writeString(it, """{"sessions":[{"id":"\q"}]}""")
                    }
                StreamystatsBackupReader.streamBackup(badEscape) { _, _ -> Either.Right(Unit) }
                    .shouldBeLeft()
                    .message shouldContain "Invalid JSON escape"

                val deepNest = "[".repeat(80) + "]".repeat(80)
                val nested =
                    dir.resolve("deep.json").also {
                        Files.writeString(it, """{"sessions":[{"id":"1","extra":$deepNest}]}""")
                    }
                StreamystatsBackupReader.streamBackup(nested) { _, _ -> Either.Right(Unit) }
                    .shouldBeLeft()
                    .message shouldContain "nesting depth"

                val bombPayload = """{"sessions":[{"id":"1","itemName":"${"A".repeat(10_000)}"}]}""".toByteArray()
                val bombGz = dir.resolve("bomb.json.gz").also { Files.write(it, gzipBytes(bombPayload)) }
                StreamystatsBackupReader.streamBackup(bombGz, maxUncompressedBytes = 512L) { _, _ -> Either.Right(Unit) }
                    .shouldBeLeft()
                    .message shouldContain "exceeds the maximum upload size"
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("extracts rawData.NowPlayingItem fields, skips null sessions, and checks cooperative cancellation") {
            val dir = Files.createTempDirectory("miru-streamystats-reader-npi-")
            try {
                val payload =
                    """
                    {
                      "sessions": [
                        null,
                        {
                          "id": "sess-live-1",
                          "serverId": "ss-1",
                          "userId": "u-1",
                          "itemId": "ep-1",
                          "itemName": "Episode Five",
                          "rawData": {
                            "NowPlayingItem": {
                              "Type": "Episode",
                              "ParentIndexNumber": 2,
                              "IndexNumber": 5,
                              "ProductionYear": 2024,
                              "SeasonName": "Season 2",
                              "ParentId": "LIB-TV-99",
                              "ProviderIds": {"Tmdb": "12345", "Imdb": "tt1111111"}
                            }
                          }
                        },
                        {
                          "id": "sess-merged-1",
                          "serverId": "ss-1",
                          "userId": "u-1",
                          "itemId": "mv-1",
                          "itemName": "Root Overrides",
                          "rawData": {
                            "ProductionYear": 2025,
                            "ProviderIds": {"Tmdb": "99999"},
                            "NowPlayingItem": {
                              "Type": "Movie",
                              "ProductionYear": 2020,
                              "ParentId": "LIB-MV-1",
                              "ProviderIds": {"Tmdb": "11111", "Imdb": "tt2222222"}
                            }
                          }
                        }
                      ]
                    }
                    """.trimIndent()
                val jsonFile = dir.resolve("npi.json").also { Files.writeString(it, payload) }
                val seen = mutableListOf<StreamystatsRawSession>()
                val env =
                    StreamystatsBackupReader
                        .streamBackup(jsonFile) { session, _ ->
                            seen += session
                            Either.Right(Unit)
                        }.shouldBeRight()
                env.sessionsSeen shouldBe 2L
                seen.shouldHaveSize(2)

                val npi = seen[0].rawData.shouldNotBeNull()
                npi.type shouldBe "Episode"
                npi.parentIndexNumber shouldBe 2
                npi.indexNumber shouldBe 5
                npi.productionYear shouldBe 2024
                npi.seasonName shouldBe "Season 2"
                npi.parentId shouldBe "LIB-TV-99"
                npi.providerIds shouldBe mapOf("Tmdb" to "12345", "Imdb" to "tt1111111")

                val merged = seen[1].rawData.shouldNotBeNull()
                merged.type shouldBe "Movie"
                merged.productionYear shouldBe 2025
                merged.parentId shouldBe "LIB-MV-1"
                merged.providerIds shouldBe mapOf("Tmdb" to "99999", "Imdb" to "tt2222222")

                // rawData.NowPlayingItem: null must parse cleanly without skipping past the separator
                val nullNowPlayingFile =
                    dir.resolve("null-now-playing.json").also {
                        Files.writeString(
                            it,
                            """{"sessions":[
                              {"id":"n1","rawData":{"NowPlayingItem":null,"Type":"Movie","ProductionYear":2022}},
                              {"id":"n2","rawData":{"NowPlayingItem":null}}
                            ]}""",
                        )
                    }
                val nullNowPlayingSessions = mutableListOf<StreamystatsRawSession>()
                StreamystatsBackupReader
                    .streamBackup(nullNowPlayingFile) { session, _ ->
                        nullNowPlayingSessions += session
                        Either.Right(Unit)
                    }.shouldBeRight()
                nullNowPlayingSessions.size shouldBe 2
                nullNowPlayingSessions[0].rawData?.type shouldBe "Movie"
                nullNowPlayingSessions[0].rawData?.productionYear shouldBe 2022
                nullNowPlayingSessions[1].rawData?.type shouldBe null

                // Pre-cancelled coroutine job cancels inside skipped huge rawData payload
                val hugeSkip =
                    dir.resolve("huge.json").also {
                        Files.writeString(it, """{"sessions":[{"id":"1","rawData":{"Blob":"${"z".repeat(20_000)}"}}]}""")
                    }
                val job = kotlinx.coroutines.Job().apply { cancel() }
                var cancelled = false
                try {
                    kotlinx.coroutines.withContext(job) {
                        StreamystatsBackupReader.streamBackup(hugeSkip) { _, _ -> Either.Right(Unit) }
                    }
                } catch (_: kotlinx.coroutines.CancellationException) {
                    cancelled = true
                }
                cancelled shouldBe true
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
