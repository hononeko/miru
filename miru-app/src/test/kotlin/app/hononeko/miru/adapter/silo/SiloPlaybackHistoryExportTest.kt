package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.HistoryExportMode
import app.hononeko.miru.adapter.MediaServerHistoryEntry
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.CanonicalImportMedia
import app.hononeko.miru.importer.core.CanonicalImportOptions
import app.hononeko.miru.importer.core.CanonicalImportPlayer
import app.hononeko.miru.importer.core.CanonicalImportRecord
import app.hononeko.miru.importer.core.CanonicalImportStreamTech
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import kotlin.io.path.absolutePathString

private const val SILO_HIST_URL = "http://silo.history.local:8080"
private const val SILO_HIST_KEY = "sa_silo_history_secret_key_987"

private fun siloJsonHeaders() = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

class SiloPlaybackHistoryExportTest :
    FunSpec({
        test("paginates playback-history with opaque cursors, maps telemetry, and filters excluded/deleted/unsupported rows") {
            val recorded = mutableListOf<HttpRequestData>()
            val engine =
                MockEngine { req ->
                    recorded += req
                    when (req.url.encodedPath) {
                        "/api/v2/admin/playback-history" ->
                            when (req.url.parameters["cursor"]) {
                                null ->
                                    respond(
                                        content = SILO_HISTORY_PAGE_1_JSON,
                                        headers = siloJsonHeaders(),
                                    )

                                "opaque-cursor-token" ->
                                    respond(
                                        content = SILO_HISTORY_PAGE_2_JSON,
                                        headers = siloJsonHeaders(),
                                    )

                                else -> respond("", status = HttpStatusCode.NotFound)
                            }

                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                SiloMediaServerAdapter(
                    config = SiloConfig(baseUrl = SILO_HIST_URL, apiKey = SILO_HIST_KEY),
                    httpClient =
                        createSiloHttpClient(
                            engine = engine,
                            allowedOrigins = siloAllowedRestOrigins(SILO_HIST_URL),
                        ),
                )
            adapter.capabilities.historyExportMode shouldBe HistoryExportMode.PER_PLAY_LOG

            val page1 =
                adapter
                    .fetchPlaybackHistory(cursor = null, pageSize = 500, excludedSectionKeys = setOf("9"))
                    .shouldBeRight()
            recorded[0].url.parameters["limit"] shouldBe "200"
            recorded[0].url.parameters["cursor"].shouldBeNull()
            page1.nextCursor shouldBe "silo:v1:opaque-cursor-token"
            page1.totalEstimated.shouldBeNull()
            page1.skippedExcludedLibrary shouldBe 1
            page1.skippedUnsupportedMedia shouldBe 1
            page1.items shouldHaveSize 2

            val movie = page1.items[0]
            movie.sourcePlayId shouldBe "sess-9007199254740993"
            movie.userExternalId shouldBe "p-owner"
            movie.userName shouldBe "Laura"
            movie.media.ratingKey shouldBe "movie-1"
            movie.media.mediaType shouldBe MediaType.MOVIE
            movie.media.title shouldBe "Synthetic Movie"
            movie.media.librarySectionId shouldBe "1"
            movie.media.durationMs shouldBe 5_400_500L
            movie.viewOffsetMs shouldBe 3_600_000L
            movie.startedAtMs shouldBe Instant.parse("2026-01-02T02:04:05.678Z").toEpochMilli()
            movie.stoppedAtMs shouldBe Instant.parse("2026-01-02T03:04:05.678Z").toEpochMilli()
            movie.watchedDurationSec shouldBe 120
            movie.pausedDurationSec shouldBe 15
            movie.reportedWatched shouldBe true
            movie.missingTimestamp shouldBe false

            val moviePlayer = movie.player.shouldNotBeNull()
            moviePlayer.name shouldBe "Silo Web"
            moviePlayer.product shouldBe "Silo Web"
            moviePlayer.platform shouldBe "iOS"
            moviePlayer.platformVersion shouldBe "1.0.0"
            moviePlayer.machineIdentifier shouldBe "iphone-1"
            moviePlayer.ipAddress shouldBe "2001:db8::7"
            moviePlayer.location shouldBe StreamLocation.WAN

            val movieTech = movie.technical.shouldNotBeNull()
            movieTech.decision shouldBe StreamDecision.DIRECT_PLAY
            movieTech.videoDecision shouldBe StreamDecision.DIRECT_PLAY
            movieTech.audioDecision shouldBe StreamDecision.DIRECT_PLAY
            movieTech.videoCodec shouldBe "hevc"
            movieTech.videoResolution shouldBe "4k"
            movieTech.audioCodec shouldBe "eac3"
            movieTech.audioChannels shouldBe 6
            movieTech.container shouldBe "mkv"
            movieTech.bitrateKbps shouldBe 18_500
            movieTech.isHwTranscode shouldBe false
            movieTech.hdrToneMapped shouldBe false

            val episode = page1.items[1]
            episode.sourcePlayId shouldBe "sess-transcode-ep"
            episode.userExternalId shouldBe "u-2"
            episode.userName shouldBe "bob"
            episode.media.ratingKey shouldBe "file-88"
            episode.media.mediaType shouldBe MediaType.EPISODE
            episode.media.title shouldBe "Pilot"
            episode.media.grandparentTitle shouldBe "Severance"
            episode.media.parentTitle shouldBe "Season 1"
            episode.media.parentIndex shouldBe 1
            episode.media.index shouldBe 1
            episode.media.librarySectionId shouldBe "2"
            // measured == false -> falls back to wall-clock (ended - started) = 1800s
            episode.watchedDurationSec shouldBe 1_800
            episode.pausedDurationSec shouldBe 0
            episode.reportedWatched shouldBe false

            val epPlayer = episode.player.shouldNotBeNull()
            epPlayer.location shouldBe StreamLocation.LAN

            val epTech = episode.technical.shouldNotBeNull()
            epTech.decision shouldBe StreamDecision.TRANSCODE
            epTech.videoDecision shouldBe StreamDecision.TRANSCODE
            epTech.audioDecision shouldBe StreamDecision.DIRECT_STREAM
            epTech.isHwTranscode shouldBe true
            epTech.hdrToneMapped shouldBe true
            epTech.videoCodec shouldBe "hevc"
            epTech.transcodeVideoCodec shouldBe "h264"
            epTech.videoResolution shouldBe "4k"
            epTech.transcodeVideoResolution shouldBe "1080"
            epTech.audioCodec shouldBe "truehd"
            epTech.transcodeAudioCodec shouldBe "aac"
            epTech.audioChannels shouldBe 8
            epTech.transcodeAudioChannels shouldBe 2
            epTech.container shouldBe "mkv"
            epTech.transcodeContainer shouldBe "hls"
            epTech.bitrateKbps shouldBe 8_000
            epTech.subtitleDecision shouldBe "burn"
            epTech.subtitleCodec shouldBe "pgs"
            epTech.serverTranscodeReasons shouldContainExactly
                listOf("VideoCodecNotSupported", "SubtitleCodecNotSupported")

            val page2 =
                adapter
                    .fetchPlaybackHistory(cursor = page1.nextCursor, pageSize = 50, excludedSectionKeys = setOf("9"))
                    .shouldBeRight()
            recorded[1].url.parameters["cursor"] shouldBe "opaque-cursor-token"
            recorded[1].url.parameters["limit"] shouldBe "50"
            page2.nextCursor.shouldBeNull()
            page2.items shouldHaveSize 2

            // route_facts_recorded == false ignores target/route fields but keeps source_* & play_method
            val noRouteFacts = page2.items[0]
            noRouteFacts.sourcePlayId shouldBe "sess-no-route"
            noRouteFacts.technical.shouldNotBeNull().decision shouldBe StreamDecision.DIRECT_STREAM
            noRouteFacts.technical!!.videoCodec shouldBe "h264"
            noRouteFacts.technical!!.transcodeVideoCodec.shouldBeNull()
            noRouteFacts.technical!!.isHwTranscode shouldBe false
            noRouteFacts.technical!!.hdrToneMapped shouldBe false
            noRouteFacts.technical!!.bitrateKbps shouldBe 4_500
            noRouteFacts.technical!!.serverTranscodeReasons shouldBe emptyList()

            // Missing both timestamps -> missingTimestamp = true, null player & technical
            val missingTs = page2.items[1]
            missingTs.sourcePlayId shouldBe "sess-no-ts"
            missingTs.missingTimestamp shouldBe true
            missingTs.startedAtMs.shouldBeNull()
            missingTs.stoppedAtMs.shouldBeNull()
            missingTs.watchedDurationSec.shouldBeNull()
            missingTs.player.shouldBeNull()
            missingTs.technical.shouldBeNull()
        }

        test("pushes ended_after RFC 3339 param, filters older entries, and breaks self-looping cursors") {
            val sinceMs = Instant.parse("2026-01-02T03:00:00Z").toEpochMilli()
            var capturedEndedAfter: String? = null
            val engine =
                MockEngine { req ->
                    capturedEndedAfter = req.url.parameters["ended_after"]
                    respond(
                        content =
                            """{
                              "items": [
                                {
                                  "session_id": "sess-new",
                                  "user_id": "u-1",
                                  "username": "alice",
                                  "media_item_id": "movie-new",
                                  "media_title": "Recent Movie",
                                  "media_type": "movie",
                                  "play_method": "direct_play",
                                  "started_at": "2026-01-02T02:30:00Z",
                                  "ended_at": "2026-01-02T03:30:00Z",
                                  "completed": true
                                },
                                {
                                  "session_id": "sess-old",
                                  "user_id": "u-1",
                                  "username": "alice",
                                  "media_item_id": "movie-old",
                                  "media_title": "Older Movie",
                                  "media_type": "movie",
                                  "play_method": "direct_play",
                                  "started_at": "2026-01-02T01:00:00Z",
                                  "ended_at": "2026-01-02T02:00:00Z",
                                  "completed": true
                                }
                              ],
                              "page": { "has_more": true, "next_cursor": "stuck-cursor" }
                            }""".trimIndent(),
                        headers = siloJsonHeaders(),
                    )
                }

            val adapter =
                SiloMediaServerAdapter(
                    config = SiloConfig(baseUrl = SILO_HIST_URL, apiKey = SILO_HIST_KEY),
                    httpClient = createSiloHttpClient(engine = engine),
                )

            val page =
                adapter
                    .fetchPlaybackHistory(cursor = "silo:v1:stuck-cursor", pageSize = 50, sinceMs = sinceMs)
                    .shouldBeRight()
            capturedEndedAfter shouldBe "2026-01-02T03:00:00Z"
            page.items shouldHaveSize 1
            page.items.single().media.title shouldBe "Recent Movie"
            // Same cursor echoed back -> stopped cleanly instead of infinite loop
            page.nextCursor.shouldBeNull()
        }

        test("retries HTTP 429 with Retry-After, probes capabilities, maps 403 scope error, validates inputs, and redacts secrets") {
            var attempts = 0
            val slept = mutableListOf<Long>()
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/playback-history" -> {
                            attempts++
                            if (attempts == 1) {
                                respond(
                                    content = """{"error":"rate_limited"}""",
                                    status = HttpStatusCode.TooManyRequests,
                                    headers = headersOf(HttpHeaders.RetryAfter, "2"),
                                )
                            } else {
                                respond(
                                    content = """{"items":[],"page":{"has_more":false}}""",
                                    headers = siloJsonHeaders(),
                                )
                            }
                        }

                        "/api/v2/admin/playback-history/capabilities" ->
                            respond(
                                content = """{"available":true,"watch_measurement":true,"route_facts":true}""",
                                headers = siloJsonHeaders(),
                            )

                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            var fakeNowMs = 1_000_000L
            val adapter =
                SiloMediaServerAdapter(
                    config = SiloConfig(baseUrl = SILO_HIST_URL, apiKey = SILO_HIST_KEY),
                    httpClient = createSiloHttpClient(engine = engine),
                    clockMs = { fakeNowMs },
                    sleepMs = { delayMs ->
                        slept += delayMs
                        fakeNowMs += delayMs
                    },
                )

            adapter.fetchPlaybackHistory(pageSize = 0).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.fetchPlaybackHistory(cursor = "raw-unprefixed").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.fetchPlaybackHistory(cursor = "silo:v1:   ").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.fetchPlaybackHistory(cursor = "silo:v1:bad\ncursor").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()

            adapter.fetchPlaybackHistory().shouldBeRight().items shouldHaveSize 0
            attempts shouldBe 2
            slept shouldContainExactly listOf(2_000L)

            val caps = adapter.fetchPlaybackHistoryCapabilities().shouldBeRight()
            caps.available shouldBe true
            caps.watchMeasurement shouldBe true
            caps.routeFacts shouldBe true

            val forbiddenAdapter =
                SiloMediaServerAdapter(
                    config = SiloConfig(baseUrl = SILO_HIST_URL, apiKey = SILO_HIST_KEY),
                    httpClient =
                        createSiloHttpClient(
                            engine = MockEngine { respond("", status = HttpStatusCode.Forbidden) },
                        ),
                )
            val err403 = forbiddenAdapter.fetchPlaybackHistory().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            err403.provider shouldBe "silo"
            err403.message shouldContain "admin:monitor:read"
            err403.message shouldContain "403"

            val capErr403 =
                forbiddenAdapter.fetchPlaybackHistoryCapabilities().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            capErr403.message shouldContain "admin:monitor:read"

            val ioAdapter =
                SiloMediaServerAdapter(
                    config = SiloConfig(baseUrl = SILO_HIST_URL, apiKey = SILO_HIST_KEY),
                    httpClient =
                        createSiloHttpClient(
                            engine = MockEngine { throw IOException("Failure with Bearer $SILO_HIST_KEY") },
                        ),
                )
            val ioErr = ioAdapter.fetchPlaybackHistory().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            ioErr.message shouldNotContain SILO_HIST_KEY
        }

        test("maps single-sided started_at or ended_at timestamps using measured played_seconds") {
            val onlyEnded =
                SiloMapper.mapPlaybackHistoryEntry(
                    SiloAdminPlaybackHistoryEntryDto(
                        sessionId = "sess-end-only",
                        profileId = "p-1",
                        mediaItemId = "m-1",
                        mediaTitle = "End Only",
                        mediaType = "movie",
                        endedAt = "2026-01-02T03:00:00Z",
                        measured = true,
                        playedSeconds = 600.0,
                        completed = true,
                    ),
                ).shouldNotBeNull()
            val expectedEnd = Instant.parse("2026-01-02T03:00:00Z").toEpochMilli()
            onlyEnded.stoppedAtMs shouldBe expectedEnd
            onlyEnded.startedAtMs shouldBe (expectedEnd - 600_000L)
            onlyEnded.watchedDurationSec shouldBe 600
            onlyEnded.hasMeasuredDuration shouldBe true

            val onlyStarted =
                SiloMapper.mapPlaybackHistoryEntry(
                    SiloAdminPlaybackHistoryEntryDto(
                        sessionId = "sess-start-only",
                        userId = "u-1",
                        mediaFileId = "f-1",
                        mediaTitle = "Start Only",
                        mediaType = "track",
                        startedAt = "2026-01-02T04:00:00Z",
                        measured = true,
                        playedSeconds = 240.0,
                    ),
                ).shouldNotBeNull()
            val expectedStart = Instant.parse("2026-01-02T04:00:00Z").toEpochMilli()
            onlyStarted.startedAtMs shouldBe expectedStart
            onlyStarted.stoppedAtMs shouldBe (expectedStart + 240_000L)
            onlyStarted.watchedDurationSec shouldBe 240
            onlyStarted.hasMeasuredDuration shouldBe true
        }

        test("Silo native export deduplicates live plays and imports pre-Miru plays with telemetry and GUID hydration") {
            val dir = Files.createTempDirectory("miru-silo-export-dedup-test")
            val dbPath = dir.resolve("miru.db").absolutePathString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                val accountRepo = ExposedAuthAccountRepository(handle)
                val writeRepo = ExposedPlaybackWriteRepository(handle)
                val readRepo = ExposedHistoryReadRepository(handle)
                val libraryRepo = ExposedLibraryRepository(handle)

                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-silo",
                            slug = "silo",
                            name = "Home Silo",
                            serverType = "silo",
                            machineId = "silo-mid-1",
                            baseUrl = SILO_HIST_URL,
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                userRepo
                    .upsert(
                        UserRecord(
                            id = "u-silo-laura",
                            serverId = "srv-silo",
                            externalUserId = "p-owner",
                            username = "Laura",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                libraryRepo
                    .upsertSection(LibrarySectionRecord("srv-silo", "1", "Movies", "movie", 1, 0, 1, 0L, 0L, 1_000L, 1_000L))
                    .shouldBeRight()
                libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-silo",
                                ratingKey = "movie-dune",
                                sectionKey = "1",
                                mediaType = "movie",
                                title = "Dune",
                                year = 2021,
                                durationMs = 9_300_000L,
                                addedAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                                providerGuid = "tmdb://438631",
                                externalGuids = listOf("tmdb://438631", "imdb://tt1160419"),
                            ),
                        ),
                    ).shouldBeRight()

                // Seed an existing live-tracked Miru Silo play (externalImportKey = null)
                val liveStartMs = Instant.parse("2026-06-15T20:00:00Z").toEpochMilli()
                val liveStopMs = Instant.parse("2026-06-15T22:35:00Z").toEpochMilli()
                writeRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "ph-silo-live-1",
                            serverId = "srv-silo",
                            userId = "u-silo-laura",
                            externalImportKey = null,
                            liveSessionKey = "sess-live-overlap",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "movie-dune",
                                    mediaType = "movie",
                                    title = "Dune",
                                    year = 2021,
                                    librarySectionKey = "1",
                                    durationMs = 9_300_000L,
                                    providerGuid = "tmdb://438631",
                                ),
                            viewOffsetMs = 9_300_000L,
                            watchedDurationSec = 9_300,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "direct_play"),
                            player = PlayerRecord(playerName = "Silo Apple TV"),
                            startedAtMs = liveStartMs,
                            stoppedAtMs = liveStopMs,
                        ),
                    ).shouldBeRight()

                val engine =
                    MockEngine {
                        respond(
                            content =
                                """{
                                  "items": [
                                    {
                                      "session_id": "sess-live-overlap",
                                      "user_id": "u-1",
                                      "username": "laura",
                                      "profile_id": "p-owner",
                                      "profile_name": "Laura",
                                      "media_item_id": "movie-dune",
                                      "media_title": "Dune",
                                      "media_type": "movie",
                                      "play_method": "direct_play",
                                      "started_at": "2026-06-15T20:00:05Z",
                                      "ended_at": "2026-06-15T22:35:02Z",
                                      "end_position_seconds": 9300,
                                      "duration_seconds": 9300,
                                      "completed": true,
                                      "measured": true,
                                      "played_seconds": 9290,
                                      "paused_seconds": 7,
                                      "library_id": "1"
                                    },
                                    {
                                      "session_id": "sess-pre-miru",
                                      "user_id": "u-1",
                                      "username": "laura",
                                      "profile_id": "p-owner",
                                      "profile_name": "Laura",
                                      "media_item_id": "movie-dune",
                                      "media_title": "Dune",
                                      "media_type": "movie",
                                      "play_method": "transcode",
                                      "video_decision": "transcode",
                                      "audio_decision": "direct",
                                      "started_at": "2026-01-10T19:00:00Z",
                                      "ended_at": "2026-01-10T21:40:00Z",
                                      "end_position_seconds": 9300,
                                      "duration_seconds": 9300,
                                      "completed": true,
                                      "measured": true,
                                      "played_seconds": 9100,
                                      "paused_seconds": 500,
                                      "client_ip": "198.51.100.42",
                                      "device_id": "ipad-1",
                                      "device_platform": "iPadOS",
                                      "client_name": "Silo iOS",
                                      "client_version": "1.2.0",
                                      "subtitle": { "delivery": "burn_in", "codec": "ass" },
                                      "route_facts_recorded": true,
                                      "target_video_codec": "h264",
                                      "target_resolution": "1080p",
                                      "output_container": "hls",
                                      "target_bitrate_kbps": 10000,
                                      "transcode_hw_accel": "vaapi",
                                      "tone_map_mode": "hable",
                                      "adaptation_reasons": ["dynamic_range_unsupported", "subtitle_burn_in"],
                                      "stream_location": "remote",
                                      "source_video_codec": "hevc",
                                      "source_resolution": "4k",
                                      "source_audio_codec": "eac3",
                                      "source_audio_channels": 6,
                                      "source_container": "mkv",
                                      "source_bitrate_kbps": 24000,
                                      "library_id": "1"
                                    }
                                  ],
                                  "page": { "has_more": false }
                                }""".trimIndent(),
                            headers = siloJsonHeaders(),
                        )
                    }
                val adapter =
                    SiloMediaServerAdapter(
                        config = SiloConfig(baseUrl = SILO_HIST_URL, apiKey = SILO_HIST_KEY),
                        httpClient = createSiloHttpClient(engine = engine),
                    )

                val page = adapter.fetchPlaybackHistory().shouldBeRight()
                page.items shouldHaveSize 2

                val cachedByRatingKey =
                    libraryRepo
                        .findRecentlyAdded(serverId = "srv-silo", sectionKey = "1", limit = 50)
                        .shouldBeRight()
                        .associateBy { it.ratingKey }

                val port =
                    MiruCanonicalHistoryImportPort(
                        mediaServerRepository = serverRepo,
                        userRepository = userRepo,
                        playbackHistoryRepository = writeRepo,
                        authAccountRepository = accountRepo,
                        historyReadRepository = readRepo,
                    )
                val manifest =
                    CanonicalImportRecord.Manifest(
                        source = "silo-native",
                        exportedAtMs = Instant.parse("2026-06-16T00:00:00Z").toEpochMilli(),
                    )
                val canonicalPlays =
                    page.items.map { entry ->
                        entry.toCanonicalPlay(cachedByRatingKey[entry.media.ratingKey])
                    }
                val importOptions =
                    CanonicalImportOptions(
                        serverId = "srv-silo",
                        dryRun = false,
                        deduplicateCrossServer = true,
                        invalidateAfterImport = false,
                    )

                val preMiruCanonical = canonicalPlays.single { it.sourcePlayId == "sess-pre-miru" }
                preMiruCanonical.media.providerGuid shouldBe "tmdb://438631"
                preMiruCanonical.media.externalGuids shouldContainExactly listOf("tmdb://438631", "imdb://tt1160419")

                val firstRun =
                    port
                        .importRecords(sequenceOf(manifest) + canonicalPlays.asSequence(), importOptions)
                        .shouldBeRight()
                firstRun.playsRead shouldBe 2
                firstRun.playsImported shouldBe 1
                firstRun.playsSkippedSemanticDuplicate shouldBe 1
                firstRun.playsSkippedExactDuplicate shouldBe 0

                val stored =
                    readRepo
                        .query(HistoryFilter(serverId = "srv-silo"))
                        .shouldBeRight()
                        .items
                stored shouldHaveSize 2
                val dedupPlays = readRepo.listSemanticDedupPlays(userIds = setOf("u-silo-laura")).shouldBeRight()
                dedupPlays shouldHaveSize 2
                dedupPlays.map { it.mediaEntityId }.toSet() shouldHaveSize 1

                val imported = stored.single { it.externalImportKey == "silo-native:srv-silo:sess-pre-miru" }
                imported.media.year shouldBe 2021
                imported.watchedDurationSec shouldBe 9_100
                imported.pausedDurationSec shouldBe 500
                imported.isWatched shouldBe true
                imported.streamTech.streamDecision shouldBe "transcode"
                imported.streamTech.videoCodec shouldBe "hevc"
                imported.streamTech.transcodeVideoCodec shouldBe "h264"
                imported.streamTech.videoResolution shouldBe "4k"
                imported.streamTech.transcodeVideoResolution shouldBe "1080"
                imported.streamTech.hwTranscode shouldBe true
                imported.streamTech.hdrToneMapped shouldBe true
                imported.streamTech.subtitleDecision shouldBe "burn"
                imported.streamTech.subtitleCodec shouldBe "ass"
                imported.streamTech.bandwidthKbps shouldBe 10_000
                imported.player.ipAddress shouldBe "198.51.100.42"
                imported.player.location shouldBe "wan"

                // Second run hits Tier 1 exact idempotency on the imported play and Tier 2 on the live play
                val secondRun =
                    port
                        .importRecords(sequenceOf(manifest) + canonicalPlays.asSequence(), importOptions)
                        .shouldBeRight()
                secondRun.playsImported shouldBe 0
                secondRun.playsSkippedExactDuplicate shouldBe 1
                secondRun.playsSkippedSemanticDuplicate shouldBe 1
            } finally {
                handle.close()
            }
        }
    })

private fun MediaServerHistoryEntry.toCanonicalPlay(cached: MediaItemCacheRecord?): CanonicalImportRecord.Play =
    CanonicalImportRecord.Play(
        sourcePlayId = sourcePlayId,
        userExternalId = userExternalId,
        userName = userName,
        media =
            CanonicalImportMedia(
                ratingKey = media.ratingKey,
                mediaType = media.mediaType.name.lowercase(),
                title = media.title,
                parentTitle = media.parentTitle,
                grandparentTitle = media.grandparentTitle,
                parentIndex = media.parentIndex,
                mediaIndex = media.index,
                year = media.year ?: cached?.year,
                thumbPath = media.thumbPath ?: cached?.thumbPath,
                librarySectionKey = media.librarySectionId ?: cached?.sectionKey,
                durationMs = media.durationMs ?: cached?.durationMs ?: 0L,
                providerGuid = media.providerGuid ?: cached?.providerGuid,
                externalGuids = media.externalGuids.ifEmpty { cached?.externalGuids.orEmpty() },
                grandparentProviderGuid = media.grandparentProviderGuid ?: cached?.grandparentProviderGuid,
            ),
        startedAtMs = startedAtMs ?: 0L,
        stoppedAtMs = stoppedAtMs ?: 0L,
        viewOffsetMs = viewOffsetMs,
        watchedDurationSec = watchedDurationSec ?: 0,
        pausedDurationSec = pausedDurationSec,
        reportedCompletionPercent = reportedCompletionPercent,
        reportedWatched = reportedWatched,
        missingTimestamp = missingTimestamp,
        streamTech =
            technical?.let { tech ->
                CanonicalImportStreamTech(
                    streamDecision = tech.decision.name.lowercase(),
                    videoDecision = tech.videoDecision?.name?.lowercase(),
                    audioDecision = tech.audioDecision?.name?.lowercase(),
                    hwTranscode = tech.isHwTranscode,
                    videoCodec = tech.videoCodec,
                    audioCodec = tech.audioCodec,
                    videoResolution = tech.videoResolution,
                    bandwidthKbps = tech.bitrateKbps,
                    transcodeVideoCodec = tech.transcodeVideoCodec,
                    transcodeAudioCodec = tech.transcodeAudioCodec,
                    container = tech.container,
                    transcodeContainer = tech.transcodeContainer,
                    subtitleDecision = tech.subtitleDecision,
                    subtitleCodec = tech.subtitleCodec,
                    transcodeVideoResolution = tech.transcodeVideoResolution,
                    audioChannels = tech.audioChannels,
                    transcodeAudioChannels = tech.transcodeAudioChannels,
                    hdrToneMapped = tech.hdrToneMapped,
                    serverTranscodeReasons = tech.serverTranscodeReasons,
                )
            } ?: CanonicalImportStreamTech(),
        player =
            player?.let { p ->
                CanonicalImportPlayer(
                    playerName = p.name,
                    playerPlatform = p.platform,
                    playerPlatformVersion = p.platformVersion,
                    playerProduct = p.product,
                    playerMachineId = p.machineIdentifier,
                    ipAddress = p.ipAddress,
                    location = p.location?.name?.lowercase(),
                )
            } ?: CanonicalImportPlayer(),
    )

private val SILO_HISTORY_PAGE_1_JSON =
    """
    {
      "items": [
        {
          "session_id": "sess-9007199254740993",
          "user_id": "9007199254740993",
          "username": "laura",
          "profile_id": "p-owner",
          "profile_name": "Laura",
          "media_item_id": "movie-1",
          "media_file_id": "42",
          "media_title": "Synthetic Movie",
          "media_type": "movie",
          "play_method": "direct_play",
          "started_at": "2026-01-02T02:04:05.678Z",
          "ended_at": "2026-01-02T03:04:05.678Z",
          "end_position_seconds": 3600,
          "duration_seconds": 5400.5,
          "completed": true,
          "played_seconds": 120,
          "series_title": "",
          "season_number": null,
          "episode_number": null,
          "measured": true,
          "start_position_seconds": 3480,
          "paused_seconds": 15,
          "client_ip": "2001:db8::7",
          "device_id": "iphone-1",
          "device_platform": "iOS",
          "client_name": "Silo Web",
          "client_version": "1.0.0",
          "video_decision": "direct",
          "audio_decision": "direct",
          "end_reason": "stopped",
          "subtitle": null,
          "route_facts_recorded": true,
          "target_video_codec": null,
          "target_resolution": null,
          "target_audio_codec": null,
          "target_audio_channels": null,
          "output_container": null,
          "target_bitrate_kbps": null,
          "transcode_hw_accel": null,
          "tone_map_mode": null,
          "adaptation_reasons": [],
          "stream_location": "remote",
          "source_video_codec": "hevc",
          "source_resolution": "4k",
          "source_audio_codec": "eac3",
          "source_audio_channels": 6,
          "source_container": "mkv",
          "source_bitrate_kbps": 18500,
          "source_hdr": true,
          "library_id": "1",
          "library_name": "Movies"
        },
        {
          "session_id": "sess-transcode-ep",
          "user_id": "u-2",
          "username": "bob",
          "profile_id": "",
          "profile_name": "",
          "media_item_id": "",
          "media_file_id": "file-88",
          "media_title": "Pilot",
          "media_type": "episode",
          "series_title": "Severance",
          "season_number": 1,
          "episode_number": 1,
          "play_method": "transcode",
          "video_decision": "transcode",
          "audio_decision": "remux",
          "started_at": "2026-01-02T01:00:00Z",
          "ended_at": "2026-01-02T01:30:00Z",
          "end_position_seconds": 1800,
          "duration_seconds": 3000,
          "completed": false,
          "measured": false,
          "played_seconds": 9999,
          "client_ip": "192.168.1.50",
          "device_id": "tv-2",
          "device_platform": "Android TV",
          "client_name": "Silo TV",
          "subtitle": { "delivery": "burn_in", "codec": "pgs" },
          "route_facts_recorded": true,
          "target_video_codec": "h264",
          "target_resolution": "1080p",
          "target_audio_codec": "aac",
          "target_audio_channels": 2,
          "output_container": "hls",
          "target_bitrate_kbps": 8000,
          "transcode_hw_accel": "nvenc",
          "tone_map_mode": "bt2390",
          "adaptation_reasons": ["video_codec_unsupported", "subtitle_burn_in"],
          "stream_location": "local",
          "source_video_codec": "hevc",
          "source_resolution": "2160p",
          "source_audio_codec": "truehd",
          "source_audio_channels": 8,
          "source_container": "mkv",
          "source_bitrate_kbps": 45000,
          "library_id": "2",
          "library_name": "TV Shows"
        },
        {
          "session_id": "sess-excluded",
          "user_id": "u-1",
          "username": "laura",
          "media_item_id": "home-1",
          "media_title": "Excluded Home Video",
          "media_type": "movie",
          "started_at": "2026-01-02T00:10:00Z",
          "ended_at": "2026-01-02T00:20:00Z",
          "library_id": "9"
        },
        {
          "session_id": "sess-unsupported",
          "user_id": "u-1",
          "username": "laura",
          "media_item_id": "clip-1",
          "media_title": "Trailer Clip",
          "media_type": "clip",
          "started_at": "2026-01-02T00:05:00Z",
          "ended_at": "2026-01-02T00:06:00Z",
          "library_id": "1"
        },
        {
          "session_id": "sess-deleted-no-title",
          "user_id": "u-1",
          "username": "laura",
          "media_item_id": "deleted-1",
          "media_title": "   ",
          "media_type": "movie",
          "started_at": "2026-01-02T00:01:00Z",
          "ended_at": "2026-01-02T00:02:00Z",
          "library_id": "1"
        }
      ],
      "page": {
        "next_cursor": "opaque-cursor-token",
        "has_more": true
      }
    }
    """.trimIndent()

private val SILO_HISTORY_PAGE_2_JSON =
    """
    {
      "items": [
        {
          "session_id": "sess-no-route",
          "user_id": "u-1",
          "username": "laura",
          "media_item_id": "movie-2",
          "media_title": "Legacy Stream",
          "media_type": "movie",
          "play_method": "remux",
          "started_at": "2026-01-01T10:00:00Z",
          "ended_at": "2026-01-01T11:00:00Z",
          "completed": true,
          "measured": false,
          "route_facts_recorded": false,
          "target_video_codec": "h264",
          "transcode_hw_accel": "nvenc",
          "tone_map_mode": "bt2390",
          "adaptation_reasons": ["video_codec_unsupported"],
          "target_bitrate_kbps": 9000,
          "source_video_codec": "h264",
          "source_bitrate_kbps": 4500,
          "library_id": "1"
        },
        {
          "session_id": "sess-no-ts",
          "user_id": "u-1",
          "username": "laura",
          "media_item_id": "movie-3",
          "media_title": "Undated Row",
          "media_type": "movie",
          "library_id": "1"
        }
      ],
      "page": {
        "next_cursor": null,
        "has_more": false
      }
    }
    """.trimIndent()
