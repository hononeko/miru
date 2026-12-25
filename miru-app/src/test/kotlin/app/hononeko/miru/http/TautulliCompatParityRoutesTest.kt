package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.config.TautulliCompatConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.service.TautulliCompatService
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.StreamingRouteDeps

private const val PARITY_DAY_MS = 86_400_000L
private const val PARITY_NOW_MS = 1_795_000_000_000L
private const val PARITY_SERVER_ID = "srv-plex-1"
private const val PARITY_OTHER_SERVER_ID = "srv-plex-2"

private class FakeHealthPlexAdapter(
    var healthResult: Either<MiruError, ServerIdentity>,
) : MediaServerAdapter {
    override val serverType: String = "plex"
    val healthCalls = AtomicInteger()

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> {
        healthCalls.incrementAndGet()
        return healthResult
    }

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = emptyList<ActiveStreamSnapshot>().right()

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = emptyList<MediaUser>().right()

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> = emptyList<LibrarySectionInfo>().right()

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> = 0.right()

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> = LibraryItemsPage(0, start, emptyList()).right()

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
        MiruError.NotFound("media", ratingKey).left()

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String = "/library/metadata/$ratingKey/${if (isBackdrop) "art" else "thumb"}"

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = MiruError.NotFound("artwork", path).left()

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> = Unit.right()
}

private class ParityHarness(
    private val tempDir: Path,
    private val dbHandle: DatabaseHandle,
    val authService: AuthService,
    val adminKey: String,
    val userKey: String,
) : AutoCloseable {
    val servers = ExposedMediaServerRepository(dbHandle)
    val history = ExposedPlaybackHistoryRepository(dbHandle)
    val library = ExposedLibraryRepository(dbHandle)
    val users = ExposedUserRepository(dbHandle)
    val accounts = ExposedAuthAccountRepository(dbHandle)
    val activeSessions = ExposedActiveSessionRepository(dbHandle)
    val liveTechnical = LinkedHashMap<ActiveSessionKey, StreamTechnicalInfo>()
    var nowMs: Long = PARITY_NOW_MS
    var plexAdapter: MediaServerAdapter? = null
    private val ids = AtomicInteger()

    val service =
        TautulliCompatService(
            playbackHistoryRepository = history,
            userRepository = users,
            libraryRepository = library,
            mediaServerRepository = servers,
            adapterResolver = ServerAdapterResolver.of(adapterForServer = { id -> if (id == PARITY_SERVER_ID) plexAdapter else null }),
            clock = { nowMs },
            authAccountRepository = accounts,
            activeSessionRepository = activeSessions,
            liveTechnicalProvider = { liveTechnical.toMap() },
            serverInfoCacheTtlMs = 60_000L,
            featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
        )

    suspend fun play(
        ratingKey: String,
        title: String,
        mediaType: String = "movie",
        grandparentTitle: String? = null,
        sectionKey: String? = "1",
        userId: String = "u-1",
        daysAgo: Int = 1,
        watchedSec: Int = 600,
        serverId: String = PARITY_SERVER_ID,
    ) {
        val id = ids.incrementAndGet()
        val stoppedAtMs = nowMs - daysAgo * PARITY_DAY_MS + id
        history
            .insert(
                PlaybackHistoryRecord(
                    id = "parity-play-$id",
                    serverId = serverId,
                    userId = userId,
                    media =
                        MediaMetadataRecord(
                            ratingKey = ratingKey,
                            mediaType = mediaType,
                            title = title,
                            grandparentTitle = grandparentTitle,
                            librarySectionKey = sectionKey,
                            durationMs = 1_200_000L,
                        ),
                    viewOffsetMs = 1_200_000L,
                    watchedDurationSec = watchedSec,
                    completionPercent = 100.0,
                    isWatched = true,
                    streamTech = StreamTechRecord(streamDecision = "direct_play"),
                    player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS", location = "lan"),
                    startedAtMs = stoppedAtMs - watchedSec * 1_000L,
                    stoppedAtMs = stoppedAtMs,
                ),
            ).shouldBeRight()
    }

    suspend fun section(
        key: String,
        title: String,
        type: String,
        itemCount: Int,
        childCount: Int = 0,
        leafCount: Int = itemCount,
        serverId: String = PARITY_SERVER_ID,
    ) {
        library
            .upsertSection(
                LibrarySectionRecord(
                    serverId = serverId,
                    sectionKey = key,
                    title = title,
                    sectionType = type,
                    itemCount = itemCount,
                    childCount = childCount,
                    leafCount = leafCount,
                    updatedAtMs = nowMs,
                ),
            ).shouldBeRight()
    }

    override fun close() {
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private suspend fun createParityHarness(): ParityHarness {
    val dir = Files.createTempDirectory("miru-tautulli-parity-test-")
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
    val servers = ExposedMediaServerRepository(handle)
    val users = ExposedUserRepository(handle)

    servers
        .upsert(
            MediaServerRecord(
                id = PARITY_SERVER_ID,
                name = "Home Plex",
                serverType = "plex",
                machineId = "plex-machine-primary",
                baseUrl = "http://10.0.0.10:32400",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    servers
        .upsert(
            MediaServerRecord(
                id = PARITY_OTHER_SERVER_ID,
                name = "Backup Plex",
                serverType = "plex",
                machineId = "plex-machine-backup",
                baseUrl = "http://10.0.0.20:32400",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()

    users
        .upsert(
            UserRecord(
                id = "u-1",
                serverId = PARITY_SERVER_ID,
                externalUserId = "1001",
                username = "alice",
                displayName = "Alice",
                email = "alice@example.com",
                thumbUrl = "https://plex.tv/users/alice/avatar",
                isAdmin = true,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    users
        .upsert(
            UserRecord(
                id = "u-2",
                serverId = PARITY_SERVER_ID,
                externalUserId = "1002",
                username = "bob",
                displayName = "Bob",
                email = "bob@example.com",
                thumbUrl = "/library/metadata/internal-thumb",
                isAdmin = false,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    users
        .upsert(
            UserRecord(
                id = "u-3",
                serverId = PARITY_SERVER_ID,
                externalUserId = "1003",
                username = "carol",
                displayName = "Carol",
                isAdmin = false,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    users
        .upsert(
            UserRecord(
                id = "u-deactivated",
                serverId = PARITY_SERVER_ID,
                externalUserId = "1004",
                username = "former_user",
                displayName = "Former",
                deactivatedAtMs = PARITY_NOW_MS - 1_000L,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    users
        .upsert(
            UserRecord(
                id = "u-other",
                serverId = PARITY_OTHER_SERVER_ID,
                externalUserId = "1001",
                username = "alice",
                displayName = "Alice Backup",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()

    val authService =
        AuthService(
            accountRepository = ExposedAuthAccountRepository(handle),
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = users,
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
            authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = "super-secret-session-signing-key-32-chars"),
        )
    val login = authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
    val adminKey = authService.createApiKey(login.principal.accountId, "ha", MiruRole.ADMIN).shouldBeRight().rawKey
    val userKey = authService.createApiKey(login.principal.accountId, "viewer", MiruRole.USER).shouldBeRight().rawKey
    return ParityHarness(dir, handle, authService, adminKey, userKey)
}

private fun ApplicationTestBuilder.setupParityApp(harness: ParityHarness) {
    application {
        miruModule(
            config =
                AppConfig(
                    server = ServerConfig(host = "127.0.0.1", port = 8080),
                    database = DatabaseConfig.Sqlite(":memory:"),
                    session = SessionConfig(watchedThresholdPercent = 80),
                    auth = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = "super-secret-session-signing-key-32-chars"),
                    tautulliCompat = TautulliCompatConfig(enabled = true),
                ),
            serverOptions = HttpServerOptions(appVersion = "2.0.0"),
            auth = AuthRouteDeps(authService = harness.authService),
            streaming = StreamingRouteDeps(tautulliCompatService = harness.service),
        )
    }
}

private suspend fun HttpClient.apiV2(
    vararg params: Pair<String, Any>,
    serverRef: String = "home-plex",
): HttpResponse =
    get("/tautulli/$serverRef/api/v2") {
        params.forEach { (name, value) -> parameter(name, value) }
    }

private suspend fun HttpResponse.responseObj(): JsonObject =
    MiruJson.parseToJsonElement(bodyAsText()).jsonObject.getValue("response").jsonObject

private val JsonObject.resResult get() = getValue("result").jsonPrimitive.content
private val JsonObject.resMessage get() = getValue("message").jsonPrimitive.content
private val JsonObject.resData: JsonElement get() = getValue("data")

class TautulliCompatParityRoutesTest :
    FunSpec({
        test("get_activity satisfies idle contract, aggregates streams/bandwidth, merges live tech, and supports session filters") {
            createParityHarness().use { harness ->
                harness.section("1", "Movies", "movie", itemCount = 120)
                harness.section("2", "TV Shows", "show", itemCount = 30, childCount = 80, leafCount = 900)
                harness.library
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = PARITY_SERVER_ID,
                                ratingKey = "501",
                                sectionKey = "2",
                                mediaType = "episode",
                                title = "Good News",
                                grandparentTitle = "Severance",
                                grandparentRatingKey = "500",
                                addedAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ),
                    ).shouldBeRight()

                testApplication {
                    setupParityApp(harness)

                    // Idle state MUST return full non-empty activity object (Homepage treats {} as an error)
                    val idleResp = client.apiV2("apikey" to harness.adminKey, "cmd" to "get_activity")
                    idleResp.status shouldBe HttpStatusCode.OK
                    idleResp.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                    val idle = idleResp.responseObj().resData.jsonObject
                    idle.getValue("stream_count").jsonPrimitive.int shouldBe 0
                    idle.getValue("stream_count_direct_play").jsonPrimitive.int shouldBe 0
                    idle.getValue("stream_count_direct_stream").jsonPrimitive.int shouldBe 0
                    idle.getValue("stream_count_transcode").jsonPrimitive.int shouldBe 0
                    idle.getValue("total_bandwidth").jsonPrimitive.int shouldBe 0
                    idle.getValue("lan_bandwidth").jsonPrimitive.int shouldBe 0
                    idle.getValue("wan_bandwidth").jsonPrimitive.int shouldBe 0
                    idle.getValue("sessions").jsonArray.shouldBeEmpty()

                    // Filtered lookup when missing returns {}
                    val missingFiltered =
                        client.apiV2("apikey" to harness.adminKey, "cmd" to "get_activity", "session_key" to "999")
                    missingFiltered.status shouldBe HttpStatusCode.OK
                    missingFiltered.responseObj().resData shouldBe JsonObject(emptyMap())

                    // Seed 3 sessions on primary server (direct play LAN, direct stream WAN, HW transcode WAN) + 1 on other server
                    val dpSession =
                        ActiveSessionRecord(
                            serverId = PARITY_SERVER_ID,
                            sessionKey = "10",
                            sessionId = "sid-dp",
                            userId = "u-1",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "100",
                                    mediaType = "movie",
                                    title = "Arrival",
                                    year = 2016,
                                    thumbPath = "/library/metadata/100/thumb/1",
                                    librarySectionKey = "1",
                                    durationMs = 7_000_000L,
                                ),
                            viewOffsetMs = 3_500_000L,
                            state = "playing",
                            streamTech =
                                StreamTechRecord(
                                    streamDecision = "direct_play",
                                    videoCodec = "hevc",
                                    audioCodec = "truehd",
                                    videoResolution = "4k",
                                    container = "mkv",
                                    bandwidthKbps = 45_000,
                                ),
                            player =
                                PlayerRecord(
                                    playerName = "Living Room",
                                    playerPlatform = "tvOS",
                                    playerProduct = "Plex for Apple TV",
                                    playerMachineId = "appletv-1",
                                    ipAddress = "192.168.1.50",
                                    location = "lan",
                                ),
                            startedAtMs = PARITY_NOW_MS - 30_000L,
                            lastSeenAtMs = PARITY_NOW_MS,
                        )
                    val dsEpisodeNoIndex =
                        ActiveSessionRecord(
                            serverId = PARITY_SERVER_ID,
                            sessionKey = "11",
                            sessionId = "sid-ds",
                            userId = "u-2",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "501",
                                    mediaType = "episode",
                                    title = "Good News",
                                    parentTitle = "Season 1",
                                    grandparentTitle = "Severance",
                                    parentIndex = null,
                                    mediaIndex = null,
                                    librarySectionKey = "2",
                                    durationMs = 3_000_000L,
                                ),
                            viewOffsetMs = 600_000L,
                            state = "paused",
                            streamTech =
                                StreamTechRecord(
                                    streamDecision = "direct_stream",
                                    videoDecision = "copy",
                                    audioDecision = "copy",
                                    videoCodec = "h264",
                                    audioCodec = "aac",
                                    videoResolution = "1080",
                                    container = "mkv",
                                    transcodeContainer = "mp4",
                                    bandwidthKbps = 8_000,
                                ),
                            player =
                                PlayerRecord(
                                    playerName = "iPhone",
                                    playerPlatform = "iOS",
                                    playerProduct = "Plex for iOS",
                                    playerMachineId = "ios-1",
                                    ipAddress = "203.0.113.10",
                                    location = "wan",
                                ),
                            startedAtMs = PARITY_NOW_MS - 20_000L,
                            lastSeenAtMs = PARITY_NOW_MS,
                        )
                    val txSession =
                        ActiveSessionRecord(
                            serverId = PARITY_SERVER_ID,
                            sessionKey = "12",
                            sessionId = "sid-tx",
                            userId = "u-3",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "502",
                                    mediaType = "episode",
                                    title = "Half Loop",
                                    parentTitle = "Season 1",
                                    grandparentTitle = "Severance",
                                    parentIndex = 1,
                                    mediaIndex = 2,
                                    librarySectionKey = "2",
                                    durationMs = 3_000_000L,
                                ),
                            viewOffsetMs = 1_500_000L,
                            state = "buffering",
                            streamTech =
                                StreamTechRecord(
                                    streamDecision = "transcode",
                                    videoDecision = "transcode",
                                    audioDecision = "transcode",
                                    hwTranscode = true,
                                    videoCodec = "hevc",
                                    audioCodec = "eac3",
                                    videoResolution = "4k",
                                    container = "mkv",
                                    bandwidthKbps = 4_000,
                                ),
                            player =
                                PlayerRecord(
                                    playerName = "Chrome",
                                    playerPlatform = "Chrome",
                                    playerProduct = "Plex Web",
                                    playerMachineId = "web-1",
                                    ipAddress = "203.0.113.20",
                                    location = "wan",
                                ),
                            startedAtMs = PARITY_NOW_MS - 10_000L,
                            lastSeenAtMs = PARITY_NOW_MS,
                        )
                    val otherServerSession =
                        dpSession.copy(serverId = PARITY_OTHER_SERVER_ID, sessionKey = "99", sessionId = "sid-other", userId = "u-other")

                    harness.activeSessions.upsertBatch(listOf(dpSession, dsEpisodeNoIndex, txSession, otherServerSession)).shouldBeRight()
                    harness.liveTechnical[txSession.key] =
                        StreamTechnicalInfo(
                            decision = StreamDecision.TRANSCODE,
                            isHwTranscode = true,
                            transcodeVideoCodec = "h264",
                            transcodeAudioCodec = "aac",
                            transcodeVideoResolution = "720",
                            transcodeContainer = "mpegts",
                            bitrateKbps = 4_500,
                            transcodeProgress = 64.4,
                            transcodeSpeed = 0.8,
                        )

                    val active = client.apiV2("apikey" to harness.adminKey, "cmd" to "get_activity").responseObj().resData.jsonObject
                    active.getValue("stream_count").jsonPrimitive.int shouldBe 3
                    active.getValue("stream_count_direct_play").jsonPrimitive.int shouldBe 1
                    active.getValue("stream_count_direct_stream").jsonPrimitive.int shouldBe 1
                    active.getValue("stream_count_transcode").jsonPrimitive.int shouldBe 1
                    active.getValue("lan_bandwidth").jsonPrimitive.int shouldBe 45_000
                    active.getValue("wan_bandwidth").jsonPrimitive.int shouldBe 12_500
                    active.getValue("total_bandwidth").jsonPrimitive.int shouldBe 57_500

                    val sessions = active.getValue("sessions").jsonArray.map { it.jsonObject }
                    sessions shouldHaveSize 3

                    val dp = sessions.single { it.getValue("session_key").jsonPrimitive.content == "10" }
                    dp.getValue("user_id") shouldBe JsonPrimitive(1001)
                    dp.getValue("username") shouldBe JsonPrimitive("alice")
                    dp.getValue("user") shouldBe JsonPrimitive("alice")
                    dp.getValue("friendly_name") shouldBe JsonPrimitive("Alice")
                    dp.getValue("user_thumb") shouldBe JsonPrimitive("https://plex.tv/users/alice/avatar")
                    dp.getValue("duration").jsonPrimitive.long shouldBe 7_000_000L
                    dp.getValue("view_offset").jsonPrimitive.long shouldBe 3_500_000L
                    dp.getValue("progress_percent").jsonPrimitive.int shouldBe 50
                    dp.getValue("transcode_decision") shouldBe JsonPrimitive("direct play")
                    dp.getValue("video_decision") shouldBe JsonPrimitive("direct play")
                    dp.getValue("audio_decision") shouldBe JsonPrimitive("direct play")
                    dp.getValue("stream_video_decision") shouldBe JsonPrimitive("direct play")
                    dp.getValue("stream_audio_decision") shouldBe JsonPrimitive("direct play")
                    dp.getValue("library_name") shouldBe JsonPrimitive("Movies")
                    dp.getValue("section_id") shouldBe JsonPrimitive(1)
                    dp.getValue("location") shouldBe JsonPrimitive("lan")
                    dp.getValue("local") shouldBe JsonPrimitive("1")

                    val ds = sessions.single { it.getValue("session_key").jsonPrimitive.content == "11" }
                    ds.getValue("transcode_decision") shouldBe JsonPrimitive("copy")
                    ds.getValue("video_decision") shouldBe JsonPrimitive("copy")
                    ds.getValue("grandparent_rating_key") shouldBe JsonPrimitive(500)
                    ds.getValue("full_title") shouldBe JsonPrimitive("Severance - Good News")
                    // Episode indices must NEVER be JsonNull (Homepage calls .toString().padStart(2, "0"))
                    ds.getValue("media_index") shouldBe JsonPrimitive("")
                    ds.getValue("parent_media_index") shouldBe JsonPrimitive("")
                    ds.getValue("user_thumb") shouldBe JsonPrimitive("")
                    ds.getValue("local") shouldBe JsonPrimitive("0")

                    val tx = sessions.single { it.getValue("session_key").jsonPrimitive.content == "12" }
                    tx.getValue("state") shouldBe JsonPrimitive("buffering")
                    tx.getValue("media_index") shouldBe JsonPrimitive(2)
                    tx.getValue("parent_media_index") shouldBe JsonPrimitive(1)
                    tx.getValue("transcode_decision") shouldBe JsonPrimitive("transcode")
                    tx.getValue("stream_video_resolution") shouldBe JsonPrimitive("720")
                    tx.getValue("stream_video_codec") shouldBe JsonPrimitive("h264")
                    tx.getValue("stream_audio_codec") shouldBe JsonPrimitive("aac")
                    tx.getValue("stream_container") shouldBe JsonPrimitive("mpegts")
                    tx.getValue("transcode_progress").jsonPrimitive.int shouldBe 64
                    tx.getValue("transcode_speed").jsonPrimitive.double shouldBe 0.8
                    tx.getValue("transcode_throttled").jsonPrimitive.int shouldBe 1
                    tx.getValue("transcode_hw_decoding").jsonPrimitive.int shouldBe 1
                    tx.getValue("transcode_hw_encoding").jsonPrimitive.int shouldBe 1
                    tx.getValue("bandwidth").jsonPrimitive.int shouldBe 4_500

                    // Filtered by session_key and session_id returns single session object directly
                    val byKey =
                        client.apiV2("apikey" to harness.adminKey, "cmd" to "get_activity", "session_key" to "12").responseObj().resData
                            .jsonObject
                    byKey.getValue("session_id") shouldBe JsonPrimitive("sid-tx")
                    val byId =
                        client.apiV2("apikey" to harness.adminKey, "cmd" to "get_activity", "session_id" to "sid-dp").responseObj().resData
                            .jsonObject
                    byId.getValue("session_key") shouldBe JsonPrimitive("10")
                    val mismatched =
                        client
                            .apiV2("apikey" to harness.adminKey, "cmd" to "get_activity", "session_key" to "10", "session_id" to "sid-tx")
                            .responseObj()
                            .resData
                    mismatched shouldBe JsonObject(emptyMap())
                }
            }
        }

        test("get_users returns active users with Home Assistant fields, shared_libraries, and user_id parity with get_activity") {
            createParityHarness().use { harness ->
                harness.section("1", "Movies", "movie", itemCount = 50)
                harness.section("2", "TV Shows", "show", itemCount = 20)
                harness.section("10", "Music", "artist", itemCount = 15)
                harness.library
                    .replaceUserLibraryAccess(
                        PARITY_SERVER_ID,
                        listOf(
                            UserLibraryAccessRecord(PARITY_SERVER_ID, "1001", allLibraries = true, updatedAtMs = PARITY_NOW_MS),
                            UserLibraryAccessRecord(
                                PARITY_SERVER_ID,
                                "1002",
                                allLibraries = false,
                                sectionKeys = setOf("2", "1"),
                                updatedAtMs = PARITY_NOW_MS,
                            ),
                        ),
                    ).shouldBeRight()
                harness.accounts
                    .insert(
                        AuthAccountRecord(
                            id = "acc-bob",
                            username = "bob-acc",
                            usernameNormalized = "bob-acc",
                            passwordHash = "",
                            role = "USER",
                            displayName = "Bobby",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.accounts.replaceLinkedMediaUserIds("acc-bob", setOf("u-2"), createdAtMs = 2_000L).shouldBeRight()

                testApplication {
                    setupParityApp(harness)
                    val users =
                        client
                            .apiV2("apikey" to harness.adminKey, "cmd" to "get_users")
                            .responseObj()
                            .resData.jsonArray
                            .map { it.jsonObject }

                    // Deactivated user (1004) and other server user must be excluded
                    users.map { it.getValue("user_id") } shouldContainExactly
                        listOf(JsonPrimitive(1001), JsonPrimitive(1002), JsonPrimitive(1003))

                    val alice = users[0]
                    alice.keys shouldContainAll
                        listOf(
                            "row_id", "user_id", "username", "friendly_name", "thumb", "email", "is_active", "is_admin",
                            "is_home_user", "is_allow_sync", "is_restricted", "do_notify", "keep_history", "allow_guest",
                            "shared_libraries",
                        )
                    alice.getValue("row_id").jsonPrimitive.int shouldBe 1
                    alice.getValue("username") shouldBe JsonPrimitive("alice")
                    alice.getValue("friendly_name") shouldBe JsonPrimitive("Alice")
                    alice.getValue("thumb") shouldBe JsonPrimitive("https://plex.tv/users/alice/avatar")
                    alice.getValue("email") shouldBe JsonPrimitive("alice@example.com")
                    alice.getValue("is_active").jsonPrimitive.int shouldBe 1
                    alice.getValue("is_admin").jsonPrimitive.int shouldBe 1
                    alice.getValue("shared_libraries").jsonArray.map { it.jsonPrimitive.content } shouldContainExactly
                        listOf("1", "2", "10")

                    val bob = users[1]
                    bob.getValue("friendly_name") shouldBe JsonPrimitive("Bobby")
                    bob.getValue("thumb") shouldBe JsonPrimitive("")
                    bob.getValue("is_admin").jsonPrimitive.int shouldBe 0
                    bob.getValue("shared_libraries").jsonArray.map { it.jsonPrimitive.content } shouldContainExactly listOf("1", "2")

                    val carol = users[2]
                    carol.getValue("shared_libraries").jsonArray.shouldBeEmpty()
                }
            }
        }

        test("get_server_info caches live checkHealth identity and degrades gracefully to DB record when Plex is unreachable") {
            createParityHarness().use { harness ->
                val adapter =
                    FakeHealthPlexAdapter(
                        ServerIdentity(
                            machineIdentifier = "plex-machine-primary",
                            friendlyName = "Live Home Plex",
                            version = "1.41.5.9522",
                            platform = "Linux",
                        ).right(),
                    )
                harness.plexAdapter = adapter

                testApplication {
                    setupParityApp(harness)

                    val first =
                        client
                            .apiV2("apikey" to harness.adminKey, "cmd" to "get_server_info")
                            .responseObj()
                            .resData.jsonObject
                    first.getValue("pms_identifier") shouldBe JsonPrimitive("plex-machine-primary")
                    first.getValue("pms_name") shouldBe JsonPrimitive("Home Plex")
                    first.getValue("pms_platform") shouldBe JsonPrimitive("Linux")
                    first.getValue("pms_version") shouldBe JsonPrimitive("1.41.5.9522")
                    first.getValue("pms_ip") shouldBe JsonPrimitive("10.0.0.10")
                    first.getValue("pms_port").jsonPrimitive.int shouldBe 32400
                    first.getValue("pms_ssl").jsonPrimitive.int shouldBe 0
                    first.getValue("pms_url") shouldBe JsonPrimitive("http://10.0.0.10:32400")
                    first.getValue("pms_url_manual").jsonPrimitive.int shouldBe 0
                    first.getValue("pms_is_remote").jsonPrimitive.int shouldBe 0
                    first.getValue("pms_plexpass").jsonPrimitive.int shouldBe 0
                    adapter.healthCalls.get() shouldBe 1

                    // Within 60s TTL: cached identity is reused without re-calling checkHealth()
                    harness.nowMs += 30_000L
                    client
                        .apiV2("apikey" to harness.adminKey, "cmd" to "get_server_info")
                        .responseObj()
                        .resData.jsonObject
                        .getValue("pms_version") shouldBe JsonPrimitive("1.41.5.9522")
                    adapter.healthCalls.get() shouldBe 1

                    // Past TTL while Plex is unreachable: degrades gracefully to DB record with empty version/platform
                    harness.nowMs += 35_000L
                    adapter.healthResult = MiruError.UpstreamUnavailable("plex", "Connection refused").left()
                    val degraded =
                        client
                            .apiV2("apikey" to harness.adminKey, "cmd" to "get_server_info")
                            .responseObj()
                            .resData.jsonObject
                    adapter.healthCalls.get() shouldBe 2
                    degraded.getValue("pms_identifier") shouldBe JsonPrimitive("plex-machine-primary")
                    degraded.getValue("pms_name") shouldBe JsonPrimitive("Home Plex")
                    degraded.getValue("pms_version") shouldBe JsonPrimitive("")
                    degraded.getValue("pms_platform") shouldBe JsonPrimitive("")

                    // HTTPS URL with default port and embedded credentials sanitized
                    harness.servers
                        .upsert(
                            MediaServerRecord(
                                id = PARITY_SERVER_ID,
                                name = "Secure Plex",
                                serverType = "plex",
                                machineId = "plex-machine-primary",
                                baseUrl = "https://user:secret@plex.example.com/",
                                createdAtMs = 1_000L,
                                updatedAtMs = 2_000L,
                            ),
                        ).shouldBeRight()
                    harness.plexAdapter = null
                    val httpsInfo =
                        client
                            .apiV2("apikey" to harness.adminKey, "cmd" to "get_server_info")
                            .responseObj()
                            .resData.jsonObject
                    httpsInfo.getValue("pms_ssl").jsonPrimitive.int shouldBe 1
                    httpsInfo.getValue("pms_ip") shouldBe JsonPrimitive("plex.example.com")
                    httpsInfo.getValue("pms_port").jsonPrimitive.int shouldBe 443
                    httpsInfo.getValue("pms_url") shouldBe JsonPrimitive("https://plex.example.com")

                    // Unknown serverRef returns 404 error envelope
                    val missingResp =
                        client.apiV2("apikey" to harness.adminKey, "cmd" to "get_server_info", serverRef = "srv-missing")
                    missingResp.status shouldBe HttpStatusCode.NotFound
                    missingResp.responseObj().resResult shouldBe "error"
                }
            }
        }

        test("get_home_stats includes top_users and respects time_range, stats_type, pagination, section_id, and user_id") {
            createParityHarness().use { harness ->
                // Alice: 3 plays (300s total) in section 1; Bob: 2 plays (2000s total) in section 2; Carol: 1 old play
                repeat(3) { harness.play("10$it", "Movie $it", sectionKey = "1", userId = "u-1", daysAgo = 2, watchedSec = 100) }
                repeat(2) {
                    harness.play(
                        "20$it",
                        "Ep $it",
                        mediaType = "episode",
                        grandparentTitle = "Show",
                        sectionKey = "2",
                        userId = "u-2",
                        daysAgo = 3,
                        watchedSec = 1000,
                    )
                }
                harness.play("301", "Old Movie", sectionKey = "1", userId = "u-3", daysAgo = 45, watchedSec = 5000)
                harness.play("900", "Live", mediaType = "live_tv", sectionKey = null, userId = "u-3", daysAgo = 1, watchedSec = 9999)
                harness.play("101", "Other Server", sectionKey = "1", userId = "u-other", serverId = PARITY_OTHER_SERVER_ID, daysAgo = 1)
                harness.users.updateAlias("u-1", "Ally", updatedAtMs = 2_000L).shouldBeRight()

                testApplication {
                    setupParityApp(harness)

                    val defaultStats =
                        client
                            .apiV2("apikey" to harness.adminKey, "cmd" to "get_home_stats")
                            .responseObj()
                            .resData.jsonArray
                            .map { it.jsonObject }
                    defaultStats.map { it.getValue("stat_id").jsonPrimitive.content } shouldContainExactly
                        listOf("top_movies", "popular_movies", "top_tv", "popular_tv", "top_music", "popular_music", "top_users")

                    val topUsersDefault = defaultStats.last()
                    topUsersDefault.getValue("stat_title") shouldBe JsonPrimitive("Most Active Users")
                    topUsersDefault.getValue("stat_type") shouldBe JsonPrimitive("total_plays")
                    val rowsByPlays = topUsersDefault.getValue("rows").jsonArray.map { it.jsonObject }
                    rowsByPlays.map { it.getValue("user").jsonPrimitive.content } shouldContainExactly listOf("alice", "bob")
                    rowsByPlays[0].getValue("user_id") shouldBe JsonPrimitive(1001)
                    rowsByPlays[0].getValue("friendly_name") shouldBe JsonPrimitive("Ally")
                    rowsByPlays[0].getValue("user_thumb") shouldBe JsonPrimitive("https://plex.tv/users/alice/avatar")
                    rowsByPlays[0].getValue("total_plays").jsonPrimitive.int shouldBe 3
                    rowsByPlays[0].getValue("total_duration").jsonPrimitive.long shouldBe 300L

                    // By duration: Bob beats Alice
                    val byDuration =
                        client
                            .apiV2(
                                "apikey" to harness.adminKey,
                                "cmd" to "get_home_stats",
                                "stat_id" to "top_users",
                                "stats_type" to "duration",
                            ).responseObj()
                            .resData.jsonArray
                            .single()
                            .jsonObject
                    byDuration.getValue("stat_type") shouldBe JsonPrimitive("total_duration")
                    byDuration.getValue("rows").jsonArray.map { it.jsonObject.getValue("user").jsonPrimitive.content } shouldContainExactly
                        listOf("bob", "alice")

                    // time_range=60 includes Carol, stats_start/stats_count paginate, section_id & user_id filter
                    val wide =
                        client
                            .apiV2(
                                "apikey" to harness.adminKey,
                                "cmd" to "get_home_stats",
                                "stat_id" to "top_users",
                                "time_range" to 60,
                                "stats_type" to "duration",
                                "stats_start" to 1,
                                "stats_count" to 1,
                            ).responseObj()
                            .resData.jsonArray
                            .single()
                            .jsonObject
                            .getValue("rows")
                            .jsonArray
                    wide.single().jsonObject.getValue("user") shouldBe JsonPrimitive("bob")

                    val sectionFiltered =
                        client
                            .apiV2("apikey" to harness.adminKey, "cmd" to "get_home_stats", "stat_id" to "top_users", "section_id" to 2)
                            .responseObj()
                            .resData.jsonArray
                            .single()
                            .jsonObject
                            .getValue("rows")
                            .jsonArray
                    sectionFiltered.single().jsonObject.getValue("user") shouldBe JsonPrimitive("bob")

                    val userFiltered =
                        client
                            .apiV2("apikey" to harness.adminKey, "cmd" to "get_home_stats", "stat_id" to "top_users", "user_id" to 1001)
                            .responseObj()
                            .resData.jsonArray
                            .single()
                            .jsonObject
                            .getValue("rows")
                            .jsonArray
                    userFiltered.single().jsonObject.getValue("user") shouldBe JsonPrimitive("alice")
                }
            }
        }

        test("get_libraries, get_library_names, and get_libraries_table return scoped libraries with aggregates and sorting") {
            createParityHarness().use { harness ->
                harness.section("1", "Movies", "movie", itemCount = 150, childCount = 0, leafCount = 150)
                harness.section("2", "TV Shows", "show", itemCount = 40, childCount = 120, leafCount = 1400)
                harness.section("3", "Music", "artist", itemCount = 80, childCount = 240, leafCount = 3000)
                harness.section("9", "Backup Movies", "movie", itemCount = 500, serverId = PARITY_OTHER_SERVER_ID)

                harness.play("100", "Arrival", sectionKey = "1", daysAgo = 2, watchedSec = 600)
                harness.play("101", "Heat", sectionKey = "1", daysAgo = 1, watchedSec = 900)
                harness.play(
                    "201",
                    "Good News",
                    mediaType = "episode",
                    grandparentTitle = "Severance",
                    sectionKey = "2",
                    daysAgo = 1,
                    watchedSec = 2500,
                )

                testApplication {
                    setupParityApp(harness)

                    val libs =
                        client
                            .apiV2("apikey" to harness.adminKey, "cmd" to "get_libraries")
                            .responseObj()
                            .resData.jsonArray
                            .map { it.jsonObject }
                    libs.map { it.getValue("section_name").jsonPrimitive.content } shouldContainExactly
                        listOf("Movies", "Music", "TV Shows")
                    val tvLib = libs.single { it.getValue("section_id") == JsonPrimitive(2) }
                    tvLib.getValue("section_type") shouldBe JsonPrimitive("show")
                    tvLib.getValue("count").jsonPrimitive.int shouldBe 40
                    tvLib.getValue("parent_count").jsonPrimitive.int shouldBe 120
                    tvLib.getValue("child_count").jsonPrimitive.int shouldBe 1400
                    tvLib.getValue("is_active").jsonPrimitive.int shouldBe 1
                    tvLib.getValue("thumb") shouldBe JsonPrimitive("")
                    tvLib.getValue("art") shouldBe JsonPrimitive("")
                    tvLib.getValue("agent") shouldBe JsonPrimitive("")

                    val names =
                        client
                            .apiV2("apikey" to harness.adminKey, "cmd" to "get_library_names")
                            .responseObj()
                            .resData.jsonArray
                            .map { it.jsonObject }
                    names shouldHaveSize 3
                    names.first().keys shouldBe setOf("section_id", "section_name", "section_type", "agent", "is_archived")

                    val table =
                        client
                            .apiV2(
                                "apikey" to harness.adminKey,
                                "cmd" to "get_libraries_table",
                                "draw" to 4,
                                "order_column" to "plays",
                                "order_dir" to "desc",
                            ).responseObj()
                            .resData.jsonObject
                    table.getValue("draw").jsonPrimitive.int shouldBe 4
                    table.getValue("recordsTotal").jsonPrimitive.int shouldBe 3
                    table.getValue("recordsFiltered").jsonPrimitive.int shouldBe 3
                    val rows = table.getValue("data").jsonArray.map { it.jsonObject }
                    rows.map { it.getValue("section_name").jsonPrimitive.content } shouldContainExactly
                        listOf("Movies", "TV Shows", "Music")

                    val moviesRow = rows[0]
                    moviesRow.getValue("plays").jsonPrimitive.long shouldBe 2L
                    moviesRow.getValue("duration").jsonPrimitive.long shouldBe 1500L
                    moviesRow.getValue("last_played") shouldBe JsonPrimitive("Heat")
                    moviesRow.getValue("rating_key") shouldBe JsonPrimitive(101)
                    moviesRow.getValue("media_type") shouldBe JsonPrimitive("movie")
                    moviesRow.getValue("server_id") shouldBe JsonPrimitive(PARITY_SERVER_ID)
                    moviesRow.getValue("is_active").jsonPrimitive.int shouldBe 1
                    moviesRow.getValue("is_archived").jsonPrimitive.int shouldBe 0
                    moviesRow.getValue("keep_history").jsonPrimitive.int shouldBe 1

                    val tvRow = rows[1]
                    tvRow.getValue("last_played") shouldBe JsonPrimitive("Severance - Good News")
                    tvRow.getValue("media_type") shouldBe JsonPrimitive("episode")

                    val musicRow = rows[2]
                    musicRow.getValue("plays").jsonPrimitive.long shouldBe 0L
                    musicRow.getValue("duration").jsonPrimitive.long shouldBe 0L
                    musicRow.getValue("last_accessed") shouldBe JsonNull
                    musicRow.getValue("last_played") shouldBe JsonPrimitive("")
                    musicRow.getValue("rating_key") shouldBe JsonPrimitive("")

                    // Search + pagination + sorting by duration
                    val searched =
                        client
                            .apiV2("apikey" to harness.adminKey, "cmd" to "get_libraries_table", "search" to "severance")
                            .responseObj()
                            .resData.jsonObject
                    searched.getValue("recordsTotal").jsonPrimitive.int shouldBe 3
                    searched.getValue("recordsFiltered").jsonPrimitive.int shouldBe 1
                    searched.getValue("data").jsonArray.single().jsonObject.getValue("section_name") shouldBe JsonPrimitive("TV Shows")

                    val paged =
                        client
                            .apiV2(
                                "apikey" to harness.adminKey,
                                "cmd" to "get_libraries_table",
                                "order_column" to "duration",
                                "order_dir" to "desc",
                                "start" to 1,
                                "length" to 1,
                            ).responseObj()
                            .resData.jsonObject
                    paged.getValue("data").jsonArray.single().jsonObject.getValue("section_name") shouldBe JsonPrimitive("Movies")

                    val sortCols =
                        listOf("section_name", "section_type", "count", "parent_count", "child_count", "last_accessed", "last_played")
                    for (col in sortCols) {
                        client
                            .apiV2("apikey" to harness.adminKey, "cmd" to "get_libraries_table", "order_column" to col)
                            .status shouldBe HttpStatusCode.OK
                    }

                    // Unsupported and invalid parameters rejected cleanly
                    val badRequests =
                        listOf(
                            "order_column" to "invalid_col",
                            "order_dir" to "sideways",
                            "json_data" to "{}",
                            "length" to "0",
                            "start" to "-1",
                        )
                    for ((param, value) in badRequests) {
                        val resp = client.apiV2("apikey" to harness.adminKey, "cmd" to "get_libraries_table", param to value)
                        resp.status shouldBe HttpStatusCode.BadRequest
                        resp.responseObj().resResult shouldBe "error"
                        resp.responseObj().resMessage shouldContain param
                    }
                }
            }
        }

        test("simulates Homepage, Homarr v2 Custom Widget, and Home Assistant (pytautulli) client flows with auth & redaction") {
            createParityHarness().use { harness ->
                harness.plexAdapter =
                    FakeHealthPlexAdapter(
                        ServerIdentity("plex-machine-primary", "Home Plex", "1.41.5.9522", "Linux").right(),
                    )
                harness.section("1", "Movies", "movie", itemCount = 100)
                harness.section("2", "TV Shows", "show", itemCount = 25, childCount = 60, leafCount = 500)
                harness.play("100", "Arrival", sectionKey = "1", userId = "u-1", daysAgo = 1, watchedSec = 3600)
                harness.activeSessions
                    .upsert(
                        ActiveSessionRecord(
                            serverId = PARITY_SERVER_ID,
                            sessionKey = "42",
                            sessionId = "ha-session-42",
                            userId = "u-1",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "505",
                                    mediaType = "episode",
                                    title = "Pilot",
                                    parentTitle = "Season 1",
                                    grandparentTitle = "Andor",
                                    parentIndex = 1,
                                    mediaIndex = 3,
                                    librarySectionKey = "2",
                                    durationMs = 2_400_000L,
                                ),
                            viewOffsetMs = 1_200_000L,
                            state = "playing",
                            streamTech = StreamTechRecord(streamDecision = "direct_play", bandwidthKbps = 12_000),
                            player = PlayerRecord(playerName = "Shield", playerPlatform = "Android", location = "lan"),
                            startedAtMs = PARITY_NOW_MS - 60_000L,
                            lastSeenAtMs = PARITY_NOW_MS,
                        ),
                    ).shouldBeRight()

                val appender = ListAppender<ILoggingEvent>().apply { start() }
                val rootLogger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
                val appLogger = LoggerFactory.getLogger("app.hononeko.miru") as Logger
                val prevLevel = appLogger.level
                appLogger.level = Level.DEBUG
                rootLogger.addAppender(appender)

                try {
                    testApplication {
                        setupParityApp(harness)

                        // 1. Home Assistant config flow: invalid key must be HTTP 401; valid key calls get_server_info
                        val badKey = client.apiV2("apikey" to "ha-wrong-key", "cmd" to "get_server_info")
                        badKey.status shouldBe HttpStatusCode.Unauthorized
                        badKey.responseObj().resResult shouldBe "error"

                        val viewerKey = client.apiV2("apikey" to harness.userKey, "cmd" to "get_activity")
                        viewerKey.status shouldBe HttpStatusCode.Forbidden

                        val serverInfo =
                            client.apiV2("apikey" to harness.adminKey, "cmd" to "get_server_info").responseObj().resData.jsonObject
                        serverInfo.getValue("pms_identifier").jsonPrimitive.content shouldBe "plex-machine-primary"
                        serverInfo.getValue("pms_name").jsonPrimitive.content shouldBe "Home Plex"

                        // 2. Home Assistant coordinator poll: get_activity + get_home_stats + get_users
                        val haActivity =
                            client.apiV2("apikey" to harness.adminKey, "cmd" to "get_activity").responseObj().resData.jsonObject
                        val haHomeStats =
                            client.apiV2("apikey" to harness.adminKey, "cmd" to "get_home_stats").responseObj().resData.jsonArray
                        val haUsers =
                            client.apiV2("apikey" to harness.adminKey, "cmd" to "get_users").responseObj().resData.jsonArray

                        // HA per-user session matching: session.user_id == user.user_id (exact JSON type equality!)
                        val haSession = haActivity.getValue("sessions").jsonArray.single().jsonObject
                        val matchedUser =
                            haUsers
                                .map { it.jsonObject }
                                .single { it.getValue("user_id") == haSession.getValue("user_id") }
                        matchedUser.getValue("username") shouldBe JsonPrimitive("alice")

                        // HA top_user sensor: stat.rows[0].user
                        val topUserStat =
                            haHomeStats
                                .map { it.jsonObject }
                                .single { it.getValue("stat_id") == JsonPrimitive("top_users") }
                        topUserStat.getValue("rows").jsonArray.first().jsonObject.getValue("user") shouldBe JsonPrimitive("alice")

                        // 3. Homepage widget: non-empty activity, episode formatting .toString().padStart(2, "0")
                        haActivity.isNotEmpty() shouldBe true
                        val sNum = haSession.getValue("parent_media_index").jsonPrimitive.content.padStart(2, '0')
                        val eNum = haSession.getValue("media_index").jsonPrimitive.content.padStart(2, '0')
                        "S${sNum}E$eNum" shouldBe "S01E03"

                        // 4. Homarr v2 Custom Widget: get_activity + get_libraries_table
                        val homarrLibs =
                            client.apiV2("apikey" to harness.adminKey, "cmd" to "get_libraries_table").responseObj().resData.jsonObject
                        (homarrLibs.getValue("data") as JsonArray) shouldHaveSize 2
                    }
                } finally {
                    rootLogger.detachAppender(appender)
                    appLogger.level = prevLevel
                }

                val log = appender.list.joinToString("\n") { it.formattedMessage }
                log shouldNotContain harness.adminKey
                log shouldNotContain "ha-wrong-key"
            }
        }
    })
