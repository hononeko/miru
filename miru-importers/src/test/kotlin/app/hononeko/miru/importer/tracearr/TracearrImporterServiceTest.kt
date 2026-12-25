package app.hononeko.miru.importer.tracearr

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.port.TracearrServerMappingRequest
import app.hononeko.miru.importer.port.TracearrServerTargetMode
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.nio.file.Files

private class FakeTracearrDataSource(
    private val snapshot: TracearrInspectSnapshot,
    private val users: List<TracearrSourceUserIdentity> = emptyList(),
    private val historyByServer: Map<String, List<TracearrSourceHistoryRow>> = emptyMap(),
) : TracearrDataSource {
    override suspend fun inspect(): Either<MiruError, TracearrInspectSnapshot> = Either.Right(snapshot)

    override suspend fun fetchUsers(
        onRateLimitWait: (Long) -> Unit,
    ): Either<MiruError, List<TracearrSourceUserIdentity>> = Either.Right(users)

    override suspend fun streamHistory(
        tracearrServerId: String,
        sinceMs: Long?,
        onRateLimitWait: (Long) -> Unit,
        onRow: suspend (TracearrSourceHistoryRow) -> Either<MiruError, Unit>,
    ): Either<MiruError, Unit> {
        for (row in historyByServer[tracearrServerId].orEmpty()) {
            val res = onRow(row)
            if (res is Either.Left) return res
        }
        return Either.Right(Unit)
    }
}

class TracearrImporterServiceTest :
    FunSpec({
        fun withTestDb(
            block: suspend (
                serverRepo: ExposedMediaServerRepository,
                userRepo: ExposedUserRepository,
                historyRepo: ExposedPlaybackHistoryRepository,
                accountRepo: ExposedAuthAccountRepository,
            ) -> Unit,
        ) {
            val dir = Files.createTempDirectory("miru-tracearr-importer-test-")
            val dbPath = dir.resolve("miru.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                kotlinx.coroutines.runBlocking {
                    block(
                        ExposedMediaServerRepository(handle),
                        ExposedUserRepository(handle),
                        ExposedPlaybackHistoryRepository(handle),
                        ExposedAuthAccountRepository(handle),
                    )
                }
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("inspect classifies Plex/Jellyfin vs Emby/Tofa and suggests matching Miru targets") {
            withTestDb { serverRepo, userRepo, historyRepo, accountRepo ->
                val now = 1_765_000_000_000L
                val plex1 =
                    serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "miru-plex-1",
                                name = "Home Plex",
                                serverType = "plex",
                                machineId = "pm-1",
                                baseUrl = "http://plex1:32400",
                                createdAtMs = now,
                                updatedAtMs = now,
                            ),
                        ).shouldBeRight()
                val jf1 =
                    serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "miru-jf-1",
                                name = "Studio Jellyfin",
                                serverType = "jellyfin",
                                machineId = "jf-1",
                                baseUrl = "http://jf1:8096",
                                createdAtMs = now,
                                updatedAtMs = now,
                            ),
                        ).shouldBeRight()

                val source =
                    FakeTracearrDataSource(
                        snapshot =
                            TracearrInspectSnapshot(
                                tracearrVersion = "2.5.0",
                                servers =
                                    listOf(
                                        TracearrSourceServer("t-plex", "Home Plex", "plex", historical = false, version = "1.41"),
                                        TracearrSourceServer("t-jf", "Other Name", "jellyfin", historical = true),
                                        TracearrSourceServer("t-emby", "Legacy Emby", "emby", historical = false),
                                    ),
                            ),
                    )

                val service =
                    TracearrImporterService(
                        dataSourceFactory = TracearrDataSourceFactory { _, _ -> Either.Right(source) },
                        importPort =
                            MiruCanonicalHistoryImportPort(
                                mediaServerRepository = serverRepo,
                                userRepository = userRepo,
                                playbackHistoryRepository = historyRepo,
                                authAccountRepository = accountRepo,
                            ),
                    )

                val response = service.inspect("http://tracearr:3000", "trr_pub_ok").shouldBeRight()
                response.tracearrVersion shouldBe "2.5.0"
                response.servers.shouldHaveSize(3)
                response.servers[0].supported shouldBe true
                response.servers[0].suggestedMiruServerId shouldBe plex1.id
                response.servers[1].supported shouldBe true
                response.servers[1].suggestedMiruServerId shouldBe jf1.id
                response.servers[2].supported shouldBe false
                response.servers[2].suggestedMiruServerId shouldBe null
                response.servers[2].unsupportedReason shouldContain "Plex and Jellyfin"
            }
        }

        test("imports Plex and Jellyfin history, reconciles identities, skips unsupported/active plays, and stays idempotent") {
            withTestDb { serverRepo, userRepo, historyRepo, accountRepo ->
                val now = 1_765_000_000_000L
                val plexServer =
                    serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "miru-plex",
                                name = "Home Plex",
                                serverType = "plex",
                                machineId = "plex-machine",
                                baseUrl = "http://plex:32400",
                                createdAtMs = now,
                                updatedAtMs = now,
                            ),
                        ).shouldBeRight()
                val jfServer =
                    serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "miru-jf",
                                name = "Home Jellyfin",
                                serverType = "jellyfin",
                                machineId = "jf-machine",
                                baseUrl = "http://jf:8096",
                                createdAtMs = now,
                                updatedAtMs = now,
                            ),
                        ).shouldBeRight()

                // Pre-existing Plex owner synced with plex.tv global ID (not local "1") and linked to a Miru account
                val existingPlexOwner =
                    userRepo
                        .upsert(
                            UserRecord(
                                id = "miru-owner-id",
                                serverId = plexServer.id,
                                externalUserId = "888888",
                                username = "owner",
                                isAdmin = true,
                                createdAtMs = now - 10_000L,
                                updatedAtMs = now - 10_000L,
                            ),
                        ).shouldBeRight()
                val ownerAccount =
                    accountRepo
                        .insert(
                            AuthAccountRecord(
                                id = "acct-owner",
                                username = "owner",
                                usernameNormalized = "owner",
                                passwordHash = "test-hash",
                                role = "ADMIN",
                                authProvider = "LOCAL",
                                createdAtMs = now,
                                updatedAtMs = now,
                            ),
                        ).shouldBeRight()
                accountRepo.replaceLinkedMediaUserIds(ownerAccount.id, setOf(existingPlexOwner.id), now).shouldBeRight()

                // Pre-existing Jellyfin user stored without hyphens
                val existingJfUser =
                    userRepo
                        .upsert(
                            UserRecord(
                                id = "miru-jf-user",
                                serverId = jfServer.id,
                                externalUserId = "aabbccddeeff00112233445566778899",
                                username = "bob",
                                createdAtMs = now - 10_000L,
                                updatedAtMs = now - 10_000L,
                            ),
                        ).shouldBeRight()

                val snapshot =
                    TracearrInspectSnapshot(
                        tracearrVersion = "2.5.0",
                        servers =
                            listOf(
                                TracearrSourceServer("t-plex", "Home Plex", "plex", historical = false),
                                TracearrSourceServer("t-jf", "Home Jellyfin", "jellyfin", historical = false),
                            ),
                    )
                val users =
                    listOf(
                        TracearrSourceUserIdentity(
                            id = "tu-owner",
                            username = "owner",
                            identityName = "Chief Owner",
                            email = "owner@example.com",
                            plexAccountId = "888888",
                            accounts =
                                listOf(
                                    TracearrSourceServerAccount(
                                        serverId = "t-plex",
                                        serverType = "plex",
                                        serverUserId = "su-plex-owner",
                                        externalUserId = "1", // local PMS owner ID!
                                        username = "owner",
                                    ),
                                ),
                        ),
                        TracearrSourceUserIdentity(
                            id = "tu-bob",
                            username = "bob",
                            identityName = "Bobby",
                            accounts =
                                listOf(
                                    TracearrSourceServerAccount(
                                        serverId = "t-jf",
                                        serverType = "jellyfin",
                                        serverUserId = "su-jf-bob",
                                        externalUserId = "AABBCCDD-EEFF-0011-2233-445566778899", // hyphenated uppercase!
                                        username = "bob",
                                    ),
                                ),
                        ),
                    )
                val plexRows =
                    listOf(
                        // Movie with HW HDR tone-mapped subtitle burn-in transcode
                        TracearrSourceHistoryRow(
                            id = "c-movie-1",
                            referenceId = "c-movie-1",
                            state = "stopped",
                            mediaType = "movie",
                            mediaTitle = "Dune",
                            year = 2021,
                            thumbPath = "/library/metadata/10/thumb/1",
                            ratingKey = "10",
                            libraryId = "1",
                            startedAt = "2025-06-01T20:00:00Z",
                            stoppedAt = "2025-06-01T22:35:00Z",
                            durationMs = 9_300_000L,
                            totalDurationMs = 9_300_000L,
                            progressMs = 9_200_000L,
                            watched = true,
                            player = "Living Room Shield",
                            product = "Plex for Android (TV)",
                            platform = "Android",
                            isTranscode = true,
                            videoDecision = "transcode",
                            audioDecision = "transcode",
                            bitrate = 24_000,
                            sourceVideoCodec = "HEVC",
                            sourceVideoWidth = 3840,
                            sourceVideoHeight = 2160,
                            sourceAudioCodec = "truehd",
                            sourceAudioChannels = 8,
                            sourceVideoDetails = TracearrSourceVideoDetails(dynamicRange = "HDR10"),
                            streamVideoCodec = "h264",
                            streamAudioCodec = "aac",
                            streamVideoDetails = TracearrStreamVideoDetails(width = 1920, height = 1080, dynamicRange = "SDR"),
                            streamAudioDetails = TracearrStreamAudioDetails(channels = 2),
                            transcodeInfo =
                                TracearrTranscodeInfo(
                                    containerDecision = "transcode",
                                    sourceContainer = "mkv",
                                    streamContainer = "mpegts",
                                    hwDecoding = "vaapi",
                                    hwEncoding = "vaapi",
                                ),
                            subtitleInfo = TracearrSubtitleInfo(decision = "burn", codec = "pgs"),
                            user = TracearrHistoryUserRef(id = "tu-owner", serverUserId = "su-plex-owner", username = "owner"),
                        ),
                        // Unsupported media types: live TV, photo, trailer -> skipped cleanly (not malformed)
                        TracearrSourceHistoryRow(
                            id = "c-live-1",
                            referenceId = "c-live-1",
                            state = "stopped",
                            mediaType = "live",
                            mediaTitle = "Evening News",
                            startedAt = "2025-06-02T18:00:00Z",
                            stoppedAt = "2025-06-02T18:30:00Z",
                            user = TracearrHistoryUserRef(serverUserId = "su-plex-owner"),
                        ),
                        TracearrSourceHistoryRow(
                            id = "c-photo-1",
                            referenceId = "c-photo-1",
                            state = "stopped",
                            mediaType = "photo",
                            mediaTitle = "Vacation.jpg",
                            startedAt = "2025-06-02T19:00:00Z",
                            stoppedAt = "2025-06-02T19:01:00Z",
                            user = TracearrHistoryUserRef(serverUserId = "su-plex-owner"),
                        ),
                        // Active unclosed session -> skippedActive
                        TracearrSourceHistoryRow(
                            id = "c-active-1",
                            referenceId = "c-active-1",
                            state = "playing",
                            mediaType = "movie",
                            mediaTitle = "Still Watching",
                            startedAt = "2025-06-03T10:00:00Z",
                            stoppedAt = null,
                            user = TracearrHistoryUserRef(serverUserId = "su-plex-owner"),
                        ),
                        // Malformed row (missing title)
                        TracearrSourceHistoryRow(
                            id = "c-bad-1",
                            referenceId = "c-bad-1",
                            state = "stopped",
                            mediaType = "movie",
                            mediaTitle = "   ",
                            startedAt = "2025-06-03T11:00:00Z",
                            stoppedAt = "2025-06-03T12:00:00Z",
                        ),
                    )
                val jfRows =
                    listOf(
                        // Episode with Jellyfin TranscodeReasons
                        TracearrSourceHistoryRow(
                            id = "c-ep-1",
                            referenceId = "c-ep-1",
                            state = "stopped",
                            mediaType = "episode",
                            mediaTitle = "Pilot",
                            showTitle = "Severance",
                            seasonNumber = 1,
                            episodeNumber = 1,
                            year = 2022,
                            ratingKey = "jf-ep-1",
                            libraryId = "tv-lib",
                            startedAt = "2025-06-04T20:00:00Z",
                            stoppedAt = "2025-06-04T20:55:00Z",
                            durationMs = 3_300_000L,
                            totalDurationMs = 3_300_000L,
                            progressMs = 3_300_000L,
                            watched = true,
                            player = "Safari",
                            product = "Jellyfin Web",
                            platform = "macOS",
                            isTranscode = true,
                            videoDecision = "transcode",
                            audioDecision = "copy",
                            sourceVideoCodec = "hevc",
                            streamVideoCodec = "h264",
                            transcodeInfo =
                                TracearrTranscodeInfo(
                                    reasons = listOf("VideoCodecNotSupported"),
                                ),
                            user = TracearrHistoryUserRef(id = "tu-bob", serverUserId = "su-jf-bob", username = "bob"),
                        ),
                        // Music track with track fallback offset & missing ratingKey fallback
                        TracearrSourceHistoryRow(
                            id = "c-track-1",
                            referenceId = "c-track-1",
                            state = "stopped",
                            mediaType = "track",
                            mediaTitle = "Time",
                            artistName = "Hans Zimmer",
                            albumName = "Inception OST",
                            discNumber = 1,
                            trackNumber = 12,
                            ratingKey = null,
                            mediaId = "media-uuid-1",
                            startedAt = "2025-06-05T08:00:00Z",
                            stoppedAt = "2025-06-05T08:04:35Z",
                            durationMs = 275_000L,
                            totalDurationMs = 275_000L,
                            progressMs = 0L,
                            watched = true,
                            videoDecision = null,
                            audioDecision = "directplay",
                            sourceAudioCodec = "flac",
                            user = TracearrHistoryUserRef(id = "tu-bob", serverUserId = "su-jf-bob", username = "bob"),
                        ),
                    )

                val source =
                    FakeTracearrDataSource(
                        snapshot = snapshot,
                        users = users,
                        historyByServer = mapOf("t-plex" to plexRows, "t-jf" to jfRows),
                    )
                var historyImportedHookCalls = 0
                val profileChangedAccounts = mutableListOf<String>()

                val service =
                    TracearrImporterService(
                        dataSourceFactory = TracearrDataSourceFactory { _, _ -> Either.Right(source) },
                        importPort =
                            MiruCanonicalHistoryImportPort(
                                mediaServerRepository = serverRepo,
                                userRepository = userRepo,
                                playbackHistoryRepository = historyRepo,
                                authAccountRepository = accountRepo,
                                onAccountProfileChanged = { profileChangedAccounts += it },
                                onHistoryImported = { historyImportedHookCalls++ },
                                featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
                            ),
                    )

                val mappings =
                    listOf(
                        TracearrServerMappingRequest("t-plex", TracearrServerTargetMode.EXISTING_SERVER, plexServer.id),
                        TracearrServerMappingRequest("t-jf", TracearrServerTargetMode.EXISTING_SERVER, jfServer.id),
                    )

                // 1. Dry-run preview writes nothing
                val dryReport =
                    service
                        .import(source, TracearrImportOptions(dryRun = true, serverMappings = mappings))
                        .shouldBeRight()
                dryReport.dryRun shouldBe true
                dryReport.historyRowsRead shouldBe 7
                dryReport.historyImported shouldBe 3
                dryReport.historySkippedDuplicate shouldBe 0
                dryReport.historySkippedUnsupportedMedia shouldBe 2
                dryReport.historySkippedActive shouldBe 1
                dryReport.malformedRows shouldBe 1
                historyImportedHookCalls shouldBe 0
                historyRepo.query(HistoryFilter(limit = 50)).shouldBeRight().totalCount shouldBe 0L

                // 2. Real import commits records, reconciles identities, and fires callbacks
                val realReport =
                    service
                        .import(source, TracearrImportOptions(dryRun = false, serverMappings = mappings))
                        .shouldBeRight()
                realReport.dryRun shouldBe false
                realReport.historyImported shouldBe 3
                realReport.historySkippedUnsupportedMedia shouldBe 2
                realReport.historySkippedActive shouldBe 1
                realReport.malformedRows shouldBe 1
                historyImportedHookCalls shouldBe 1
                profileChangedAccounts shouldBe listOf(ownerAccount.id)

                // Plex owner was NOT duplicated with external_user_id="1"
                val plexUsers = userRepo.findByServer(plexServer.id).shouldBeRight()
                plexUsers.shouldHaveSize(1)
                plexUsers.first().id shouldBe existingPlexOwner.id
                accountRepo.findById(ownerAccount.id).shouldBeRight()?.displayName shouldBe "Chief Owner"

                // Jellyfin user was NOT duplicated with hyphenated UUID and received alias "Bobby"
                val jfUsers = userRepo.findByServer(jfServer.id).shouldBeRight()
                jfUsers.shouldHaveSize(1)
                jfUsers.first().id shouldBe existingJfUser.id
                jfUsers.first().alias shouldBe "Bobby"

                // Verify persisted plays & stream telemetry
                val persisted = historyRepo.query(HistoryFilter(limit = 50)).shouldBeRight().items
                persisted.shouldHaveSize(3)
                val movie = persisted.first { it.media.mediaType == "movie" }
                movie.externalImportKey shouldBe "tracearr:${plexServer.id}:c-movie-1"
                movie.streamTech.hwTranscode shouldBe true
                movie.streamTech.hdrToneMapped shouldBe true
                movie.streamTech.subtitleDecision shouldBe "burn"
                movie.streamTech.subtitleCodec shouldBe "pgs"
                movie.streamTech.videoResolution shouldBe "4k"
                movie.streamTech.transcodeVideoResolution shouldBe "1080p"
                movie.streamTech.bandwidthKbps shouldBe 24_000
                movie.primaryTranscodeCause shouldBe "subtitle_burn_in"

                val episode = persisted.first { it.media.mediaType == "episode" }
                episode.media.grandparentTitle shouldBe "Severance"
                episode.media.parentTitle shouldBe "Season 1"
                episode.media.parentIndex shouldBe 1
                episode.media.mediaIndex shouldBe 1
                episode.streamTech.serverTranscodeReasons shouldBe "VideoCodecNotSupported"

                val track = persisted.first { it.media.mediaType == "track" }
                track.media.grandparentTitle shouldBe "Hans Zimmer"
                track.media.parentTitle shouldBe "Inception OST"
                track.media.ratingKey shouldBe "tracearr-media:media-uuid-1"
                track.isWatched shouldBe true

                // 3. Re-running is 100% idempotent
                val rerunReport =
                    service
                        .import(source, TracearrImportOptions(dryRun = false, serverMappings = mappings))
                        .shouldBeRight()
                rerunReport.historyImported shouldBe 0
                rerunReport.historySkippedDuplicate shouldBe 3
                historyImportedHookCalls shouldBe 1
            }
        }

        test("CREATE_PLACEHOLDER skips DB writes during dry-run and reuses placeholder across re-runs") {
            withTestDb { serverRepo, userRepo, historyRepo, accountRepo ->
                val source =
                    FakeTracearrDataSource(
                        snapshot =
                            TracearrInspectSnapshot(
                                tracearrVersion = "2.5.0",
                                servers = listOf(TracearrSourceServer("t-hist", "Old Plex", "plex", historical = true)),
                            ),
                        historyByServer =
                            mapOf(
                                "t-hist" to
                                    listOf(
                                        TracearrSourceHistoryRow(
                                            id = "c-1",
                                            referenceId = "c-1",
                                            state = "stopped",
                                            mediaType = "movie",
                                            mediaTitle = "Akira",
                                            ratingKey = "42",
                                            startedAt = "2024-01-01T10:00:00Z",
                                            stoppedAt = "2024-01-01T12:00:00Z",
                                            watched = true,
                                            user = TracearrHistoryUserRef(serverUserId = "su-1", username = "kaneda"),
                                        ),
                                    ),
                            ),
                    )
                val service =
                    TracearrImporterService(
                        dataSourceFactory = TracearrDataSourceFactory { _, _ -> Either.Right(source) },
                        importPort =
                            MiruCanonicalHistoryImportPort(
                                mediaServerRepository = serverRepo,
                                userRepository = userRepo,
                                playbackHistoryRepository = historyRepo,
                                authAccountRepository = accountRepo,
                            ),
                    )
                val mapping = listOf(TracearrServerMappingRequest("t-hist", TracearrServerTargetMode.CREATE_PLACEHOLDER))

                val dry = service.import(source, TracearrImportOptions(dryRun = true, serverMappings = mapping)).shouldBeRight()
                dry.servers.single().createdPlaceholder shouldBe true
                serverRepo.findAll().shouldBeRight().shouldHaveSize(0)

                val first = service.import(source, TracearrImportOptions(dryRun = false, serverMappings = mapping)).shouldBeRight()
                first.servers.single().createdPlaceholder shouldBe true
                first.historyImported shouldBe 1
                val createdServer = serverRepo.findAll().shouldBeRight().single()
                createdServer.encryptedToken shouldBe null
                createdServer.machineId shouldBe "tracearr-import:t-hist"

                val second = service.import(source, TracearrImportOptions(dryRun = false, serverMappings = mapping)).shouldBeRight()
                second.servers.single().createdPlaceholder shouldBe false
                second.servers.single().miruServerId shouldBe createdServer.id
                second.historySkippedDuplicate shouldBe 1
            }
        }

        test("rejects unsupported server types, cross-type mappings, unknown servers, and invalid options") {
            withTestDb { serverRepo, userRepo, historyRepo, accountRepo ->
                val now = 1_765_000_000_000L
                val jf =
                    serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "miru-jf",
                                name = "JF",
                                serverType = "jellyfin",
                                machineId = "jf-m",
                                baseUrl = "http://jf:8096",
                                createdAtMs = now,
                                updatedAtMs = now,
                            ),
                        ).shouldBeRight()
                val source =
                    FakeTracearrDataSource(
                        snapshot =
                            TracearrInspectSnapshot(
                                tracearrVersion = "2.5.0",
                                servers =
                                    listOf(
                                        TracearrSourceServer("t-plex", "Plex", "plex", historical = false),
                                        TracearrSourceServer("t-emby", "Emby", "emby", historical = false),
                                    ),
                            ),
                    )
                val service =
                    TracearrImporterService(
                        dataSourceFactory = TracearrDataSourceFactory { _, _ -> Either.Right(source) },
                        importPort =
                            MiruCanonicalHistoryImportPort(
                                mediaServerRepository = serverRepo,
                                userRepository = userRepo,
                                playbackHistoryRepository = historyRepo,
                                authAccountRepository = accountRepo,
                            ),
                    )

                // Empty mappings
                service
                    .import(source, TracearrImportOptions(serverMappings = emptyList()))
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()

                // Unsupported Emby
                service
                    .import(
                        source,
                        TracearrImportOptions(
                            serverMappings = listOf(TracearrServerMappingRequest("t-emby", TracearrServerTargetMode.CREATE_PLACEHOLDER)),
                        ),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()

                // Cross-type Plex -> Jellyfin
                service
                    .import(
                        source,
                        TracearrImportOptions(
                            serverMappings =
                                listOf(
                                    TracearrServerMappingRequest("t-plex", TracearrServerTargetMode.EXISTING_SERVER, jf.id),
                                ),
                        ),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()

                // Unknown Tracearr server
                service
                    .import(
                        source,
                        TracearrImportOptions(
                            serverMappings = listOf(TracearrServerMappingRequest("missing", TracearrServerTargetMode.CREATE_PLACEHOLDER)),
                        ),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.NotFound>()

                // Invalid sinceMs
                service
                    .import(
                        source,
                        TracearrImportOptions(
                            sinceMs = -10L,
                            serverMappings = listOf(TracearrServerMappingRequest("t-plex", TracearrServerTargetMode.CREATE_PLACEHOLDER)),
                        ),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()

                // Blank tracearrServerId and EXISTING_SERVER without miruServerId
                service
                    .import(
                        source,
                        TracearrImportOptions(
                            serverMappings = listOf(TracearrServerMappingRequest("  ", TracearrServerTargetMode.CREATE_PLACEHOLDER)),
                        ),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                service
                    .import(
                        source,
                        TracearrImportOptions(
                            serverMappings =
                                listOf(
                                    TracearrServerMappingRequest("t-plex", TracearrServerTargetMode.EXISTING_SERVER, "   "),
                                ),
                        ),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                service
                    .import(
                        source,
                        TracearrImportOptions(
                            serverMappings =
                                listOf(
                                    TracearrServerMappingRequest(
                                        "t-plex",
                                        TracearrServerTargetMode.EXISTING_SERVER,
                                        "missing-miru-srv",
                                    ),
                                ),
                        ),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.NotFound>()
            }
        }

        test("handles Tracearr edge-case rows: userRef fallback, admin match, bad timestamps, tracks, and dry-run") {
            withTestDb { serverRepo, userRepo, historyRepo, accountRepo ->
                val now = 1_750_000_000_000L

                val plex =
                    serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "srv-plex-edge",
                                serverType = "plex",
                                name = "Edge Plex",
                                machineId = "mach-edge",
                                baseUrl = "http://plex:32400",
                                createdAtMs = now,
                                updatedAtMs = now,
                            ),
                        ).shouldBeRight()
                // Existing Plex admin whose externalUserId != "1" and no plexAccountId on Tracearr user -> matches by admin username!
                userRepo
                    .upsert(
                        UserRecord(
                            id = "u-admin",
                            serverId = plex.id,
                            externalUserId = "99999",
                            username = "admin_owner",
                            isAdmin = true,
                            createdAtMs = now,
                            updatedAtMs = now,
                        ),
                    ).shouldBeRight()

                val snapshot =
                    TracearrInspectSnapshot(
                        tracearrVersion = "2.5.0",
                        servers = listOf(TracearrSourceServer("t-plex", "  ", "plex", historical = false)),
                    )
                val users =
                    listOf(
                        TracearrSourceUserIdentity(
                            id = "tu-admin",
                            username = "admin_owner",
                            accounts =
                                listOf(
                                    TracearrSourceServerAccount(
                                        serverId = "t-plex",
                                        serverType = "plex",
                                        serverUserId = "su-admin",
                                        externalUserId = "1",
                                        username = "",
                                    ),
                                ),
                        ),
                    )
                val rows =
                    listOf(
                        // Valid track with userRef.id fallback (no serverUserId), missing ratingKey, zero bitrate & channels
                        TracearrSourceHistoryRow(
                            id = "row-track-1",
                            referenceId = "  ",
                            state = "stopped",
                            mediaType = "track",
                            mediaTitle = "Bohemian Rhapsody",
                            artistName = "Queen",
                            albumName = "A Night at the Opera",
                            mediaId = "mid-77",
                            ratingKey = "  ",
                            startedAt = "2025-06-01T10:00:00Z",
                            stoppedAt = "2025-06-01T10:05:55Z",
                            durationMs = 355_000L,
                            bitrate = 0,
                            sourceAudioChannels = 0,
                            videoDecision = "direct_play",
                            audioDecision = "direct_play",
                            subtitleInfo = TracearrSubtitleInfo(decision = "  "),
                            user = TracearrHistoryUserRef(id = "tu-fallback", serverUserId = "  ", username = "  ", thumbUrl = "  "),
                        ),
                        // Episode matched to existing Plex admin via username fallback + invalid stoppedAt < startedAt clamped/rejected
                        TracearrSourceHistoryRow(
                            id = "row-ep-1",
                            referenceId = "ref-ep-1",
                            state = "stopped",
                            mediaType = "episode",
                            mediaTitle = "Pilot",
                            showTitle = "Breaking Bad",
                            seasonNumber = 1,
                            episodeNumber = 1,
                            ratingKey = "ep-100",
                            startedAt = "2025-06-02T10:00:00Z",
                            stoppedAt = "2025-06-02T10:45:00Z",
                            transcodeInfo = TracearrTranscodeInfo(reasons = listOf("VideoCodecNotSupported", "  ")),
                            user = TracearrHistoryUserRef(serverUserId = "su-admin", username = "admin_owner"),
                        ),
                        // Malformed: invalid timestamps
                        TracearrSourceHistoryRow(
                            id = "row-bad-ts",
                            state = "stopped",
                            mediaType = "movie",
                            mediaTitle = "Bad Dates",
                            startedAt = "not-a-timestamp",
                            stoppedAt = "2025-06-02T11:00:00Z",
                            user = TracearrHistoryUserRef(serverUserId = "su-admin"),
                        ),
                        // Malformed: stoppedAt < startedAt
                        TracearrSourceHistoryRow(
                            id = "row-rev-ts",
                            state = "stopped",
                            mediaType = "movie",
                            mediaTitle = "Time Travel",
                            startedAt = "2025-06-02T12:00:00Z",
                            stoppedAt = "2025-06-02T11:00:00Z",
                            user = TracearrHistoryUserRef(serverUserId = "su-admin"),
                        ),
                        // Malformed: missing both id and referenceId
                        TracearrSourceHistoryRow(
                            id = "  ",
                            referenceId = "  ",
                            state = "stopped",
                            mediaType = "movie",
                            mediaTitle = "No ID",
                            startedAt = "2025-06-02T12:00:00Z",
                            stoppedAt = "2025-06-02T13:00:00Z",
                            user = TracearrHistoryUserRef(serverUserId = "su-admin"),
                        ),
                    )
                val source =
                    object : TracearrDataSource {
                        override suspend fun inspect() = Either.Right(snapshot)

                        override suspend fun fetchUsers(onRateLimitWait: (Long) -> Unit) = Either.Right(users)

                        override suspend fun streamHistory(
                            tracearrServerId: String,
                            sinceMs: Long?,
                            onRateLimitWait: (Long) -> Unit,
                            onRow: suspend (TracearrSourceHistoryRow) -> Either<MiruError, Unit>,
                        ): Either<MiruError, Unit> {
                            for (r in rows) onRow(r).onLeft { return Either.Left(it) }
                            return Either.Right(Unit)
                        }
                    }

                val service =
                    TracearrImporterService(
                        dataSourceFactory = TracearrDataSourceFactory { _, _ -> Either.Right(source) },
                        importPort =
                            MiruCanonicalHistoryImportPort(
                                mediaServerRepository = serverRepo,
                                userRepository = userRepo,
                                playbackHistoryRepository = historyRepo,
                                authAccountRepository = accountRepo,
                                featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
                            ),
                    )

                // Dry-run against existing Plex server exercises dry-run path + row validation
                val dryReport =
                    service
                        .import(
                            source,
                            TracearrImportOptions(
                                dryRun = true,
                                serverMappings =
                                    listOf(TracearrServerMappingRequest("t-plex", TracearrServerTargetMode.EXISTING_SERVER, plex.id)),
                            ),
                        ).shouldBeRight()
                dryReport.historyImported shouldBe 2
                dryReport.malformedRows shouldBe 3

                // Real import against existing Plex server
                val realReport =
                    service
                        .import(
                            source,
                            TracearrImportOptions(
                                dryRun = false,
                                serverMappings =
                                    listOf(TracearrServerMappingRequest("t-plex", TracearrServerTargetMode.EXISTING_SERVER, plex.id)),
                            ),
                        ).shouldBeRight()
                realReport.historyImported shouldBe 2
                realReport.malformedRows shouldBe 3
            }
        }
    })
