package app.hononeko.miru.adapter

import app.hononeko.miru.adapter.runtime.ServerRuntimeFactory
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.runtime.ServerInstanceRuntime
import app.hononeko.miru.adapter.runtime.ServerWebsocketStateEvent
import app.hononeko.miru.adapter.plex.PlexMediaServerAdapter
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.artwork.ArtworkKind
import app.hononeko.miru.artwork.runtime.ArtworkProxyService
import app.hononeko.miru.artwork.BoundedArtworkCache
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.mediaServerSecretDecryptor
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.DeclaredMediaServerConfig
import app.hononeko.miru.config.MediaServersConfig
import app.hononeko.miru.config.PlexConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.library.LibraryStatsCollector
import app.hononeko.miru.metrics.MiruMetricsService
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.ActiveSessionRecord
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
import app.hononeko.miru.persistence.exposed.ExposedGuardrailRuleRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedStreamTerminationAuditRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.service.MediaDetailsService
import app.hononeko.miru.service.MediaSectionAccessChecker
import app.hononeko.miru.service.StreamControlService
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import app.hononeko.miru.session.SessionEvent
import app.hononeko.miru.session.StopReason
import app.hononeko.miru.webhook.DefaultWebhookContextResolver
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

private const val ROUTING_TEST_ENC_KEY = "multi-same-type-enc-key-32-chars"

private class StubMultiServerAdapter(
    override val serverType: String = "plex",
    private val machineId: String,
    private val sectionLookup: (String) -> Either<MiruError, String?> = { MiruError.NotFound("Media", it).left() },
    private val detailsLookup: (String) -> Either<MiruError, MediaItemDetails> = { MiruError.NotFound("Media", it).left() },
    private val sectionsProvider: () -> Either<MiruError, List<LibrarySectionInfo>> = { emptyList<LibrarySectionInfo>().right() },
    private val artworkLookup: (String) -> Either<MiruError, ArtworkData> = { MiruError.NotFound("Artwork", it).left() },
    private val terminateHandler: (String, String) -> Either<MiruError, Unit> = { _, _ -> Unit.right() },
) : MediaServerAdapter,
    LibraryCatalogCapability,
    UserRosterCapability,
    SessionControlCapability,
    MediaDetailsCapability,
    RealtimeEventSource {
    val terminatedSessions = mutableListOf<String>()
    val sectionFetchCount = AtomicInteger(0)

    override suspend fun fetchMediaChildren(
        ratingKey: String,
        allLeaves: Boolean,
    ): Either<MiruError, List<MediaItemDetails>> =
        super<MediaDetailsCapability>.fetchMediaChildren(ratingKey, allLeaves)

    override fun events(): Flow<MediaServerEvent> = emptyFlow()

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        ServerIdentity(machineId, "Server $machineId", "1.41.0", "Linux").right()

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
        emptyList<ActiveStreamSnapshot>().right()

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = emptyList<MediaUser>().right()

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> {
        sectionFetchCount.incrementAndGet()
        return sectionsProvider()
    }

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> = 0.right()

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> = LibraryItemsPage(totalSize = 0, offset = 0, items = emptyList()).right()

    override suspend fun fetchMediaSectionKey(ratingKey: String): Either<MiruError, String?> = sectionLookup(ratingKey)

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> = detailsLookup(ratingKey)

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String = "/library/metadata/$ratingKey/${if (isBackdrop) "art" else "thumb"}"

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = artworkLookup(path)

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> {
        terminatedSessions += sessionId
        return terminateHandler(sessionId, reason)
    }
}

class MultiSameTypeServerRoutingDefectsTest :
    FunSpec({
        test("R1: env Plex server with colliding slug does not suppress stored Plex server boot or hijack its routing") {
            val dir = Files.createTempDirectory("miru-r1-slug-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val serverRepo = ExposedMediaServerRepository(handle)
            val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            val engine =
                MockEngine { req ->
                    when ("${req.url.host}:${req.url.port}" to req.url.encodedPath) {
                        "plex1.local:32400" to "/" ->
                            respond(
                                """{"MediaContainer":{"machineIdentifier":"mach-plex-1","friendlyName":"Plex One","version":"1.41"}}""",
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                        "plex2.local:32400" to "/" ->
                            respond(
                                """{"MediaContainer":{"machineIdentifier":"mach-plex-2","friendlyName":"Plex Two","version":"1.41"}}""",
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                        else -> respond("""{"MediaContainer":{"size":0,"Metadata":[]}}""", HttpStatusCode.OK, jsonHeaders)
                    }
                }
            val encryptedToken =
                CredentialCrypto
                    .encrypt("tok-plex-1", ROUTING_TEST_ENC_KEY, CredentialPurpose.MEDIA_SERVER_TOKEN, "mach-plex-1")
                    .shouldBeRight()
            val storedPlex1 =
                MediaServerRecord(
                    id = "srv-plex-1",
                    slug = "home",
                    name = "Plex One",
                    serverType = "plex",
                    baseUrl = "http://plex1.local:32400",
                    machineId = "mach-plex-1",
                    encryptedToken = encryptedToken,
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            serverRepo.upsert(storedPlex1).shouldBeRight()

            val envPlex2 =
                DeclaredMediaServerConfig(
                    key = "PLEX2",
                    serverType = "plex",
                    baseUrl = "http://plex2.local:32400",
                    token = "tok-plex-2",
                    slug = "home",
                    name = "Plex Two",
                    websocketEnabled = false,
                )
            val plexProvider = PlexMediaServerProvider(httpClientEngineFactory = { engine })
            val registry =
                MediaServerRegistry(
                    mediaServerRepository = serverRepo,
                    providers = mapOf("plex" to plexProvider),
                    mediaServersConfig = MediaServersConfig(servers = listOf(envPlex2), websocketEnabled = false),
                    runtimeFactory =
                        ServerRuntimeFactory { provider, _, options, targetServerId, onServerIdResolved ->
                            ServerInstanceRuntime(
                                provider = provider,
                                options = options,
                                databaseHandle = handle,
                                sessionConfig = SessionConfig(),
                                mediaServerRepository = serverRepo,
                                secretDecryptor = mediaServerSecretDecryptor(ROUTING_TEST_ENC_KEY),
                                targetServerId = targetServerId,
                                onServerIdResolved = onServerIdResolved,
                            )
                        },
                )
            try {
                registry.bootConfiguredServers()

                // Both servers must be active; Plex-2's colliding slug must not skip booting Plex-1
                // or cause Plex-1 to be misclassified as env-managed / routed to Plex-2.
                registry.isEnvManaged(storedPlex1) shouldBe false
                registry.envKeyForRecord(storedPlex1).shouldBeNull()
                val plex1Adapter = registry.adapterForServer(storedPlex1.id).shouldNotBeNull()
                plex1Adapter.checkHealth().shouldBeRight().machineIdentifier shouldBe "mach-plex-1"
            } finally {
                registry.stop()
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("R2: active Plex server reusing historical Plex baseUrl does not hijack adapterForServer for the historical server") {
            val dir = Files.createTempDirectory("miru-r2-url-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val serverRepo = ExposedMediaServerRepository(handle)
            val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/" ->
                            respond(
                                """{"MediaContainer":{"machineIdentifier":"mach-plex-2","friendlyName":"New Plex","version":"1.41"}}""",
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                        else -> respond("""{"MediaContainer":{"size":0,"Metadata":[]}}""", HttpStatusCode.OK, jsonHeaders)
                    }
                }
            val historicalPlex1 =
                MediaServerRecord(
                    id = "srv-plex-old",
                    slug = "old-plex",
                    name = "Old Plex",
                    serverType = "plex",
                    baseUrl = "http://192.168.1.50:32400",
                    machineId = "mach-plex-1",
                    encryptedToken = null,
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            serverRepo.upsert(historicalPlex1).shouldBeRight()

            val envPlex2 =
                DeclaredMediaServerConfig(
                    key = "NEW_PLEX",
                    serverType = "plex",
                    baseUrl = "http://192.168.1.50:32400",
                    token = "tok-plex-2",
                    name = "New Plex",
                    websocketEnabled = false,
                )
            val plexProvider = PlexMediaServerProvider(httpClientEngineFactory = { engine })
            val registry =
                MediaServerRegistry(
                    mediaServerRepository = serverRepo,
                    providers = mapOf("plex" to plexProvider),
                    mediaServersConfig = MediaServersConfig(servers = listOf(envPlex2), websocketEnabled = false),
                    runtimeFactory =
                        ServerRuntimeFactory { provider, _, options, targetServerId, onServerIdResolved ->
                            ServerInstanceRuntime(
                                provider = provider,
                                options = options,
                                databaseHandle = handle,
                                sessionConfig = SessionConfig(),
                                mediaServerRepository = serverRepo,
                                secretDecryptor = mediaServerSecretDecryptor(ROUTING_TEST_ENC_KEY),
                                targetServerId = targetServerId,
                                onServerIdResolved = onServerIdResolved,
                            )
                        },
                )
            try {
                registry.bootConfiguredServers()

                // Historical Plex-1 (different machineId & id, disconnected) must NOT resolve to Plex-2's adapter.
                registry.adapterForServer(historicalPlex1.id).shouldBeNull()
                registry.isEnvManaged(historicalPlex1) shouldBe false
            } finally {
                registry.stop()
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("R3: active stream thumbUrl includes serverId so colliding ratingKeys across two Plex servers fetch from the right server") {
            val dir = Files.createTempDirectory("miru-r3-thumb-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val serverRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val activeRepo = ExposedActiveSessionRepository(handle)
            val historyRepo = ExposedPlaybackHistoryRepository(handle)
            try {
                serverRepo.upsert(routingPlexServer("srv-plex-a", "plex-a", "Plex A", "mach-a", "http://plex-a:32400")).shouldBeRight()
                serverRepo.upsert(routingPlexServer("srv-plex-b", "plex-b", "Plex B", "mach-b", "http://plex-b:32400")).shouldBeRight()
                userRepo.upsert(UserRecord("u-a", "srv-plex-a", "ext-1", "alice", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()
                userRepo.upsert(UserRecord("u-b", "srv-plex-b", "ext-1", "bob", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()

                activeRepo.upsert(
                    ActiveSessionRecord(
                        serverId = "srv-plex-a",
                        sessionKey = "1",
                        sessionId = "sess-a",
                        userId = "u-a",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "100",
                                mediaType = "movie",
                                title = "The Matrix",
                                thumbPath = "/library/metadata/100/thumb/1",
                                durationMs = 7_200_000L,
                            ),
                        viewOffsetMs = 60_000L,
                        state = "playing",
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV"),
                        startedAtMs = 1_000L,
                        lastSeenAtMs = 2_000L,
                    ),
                ).shouldBeRight()
                activeRepo.upsert(
                    ActiveSessionRecord(
                        serverId = "srv-plex-b",
                        sessionKey = "1",
                        sessionId = "sess-b",
                        userId = "u-b",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "100",
                                mediaType = "movie",
                                title = "Spirited Away",
                                thumbPath = "/library/metadata/100/thumb/2",
                                durationMs = 7_500_000L,
                            ),
                        viewOffsetMs = 60_000L,
                        state = "playing",
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Shield"),
                        startedAtMs = 1_000L,
                        lastSeenAtMs = 2_000L,
                    ),
                ).shouldBeRight()

                val service =
                    StreamsAndUsersService(
                        activeSessionRepository = activeRepo,
                        userRepository = userRepo,
                        playbackHistoryRepository = historyRepo,
                        mediaServerRepository = serverRepo,
                    )
                val admin = routingAdminPrincipal()
                val response = service.listActiveStreams(admin).shouldBeRight()
                response.streams shouldHaveSize 2

                val streamA = response.streams.first { it.serverId == "srv-plex-a" }
                val streamB = response.streams.first { it.serverId == "srv-plex-b" }
                streamA.media.thumbUrl.shouldNotBeNull() shouldContain "serverId=srv-plex-a"
                streamB.media.thumbUrl.shouldNotBeNull() shouldContain "serverId=srv-plex-b"
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("R4: MediaSectionAccessChecker denies non-admin access when DB miss resolves section '1' on a forbidden sibling Plex server") {
            val dir = Files.createTempDirectory("miru-r4-rbac-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val serverRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val libraryRepo = ExposedLibraryRepository(handle)
            try {
                serverRepo.upsert(routingPlexServer("srv-plex-a", "plex-a", "Plex A", "mach-a", "http://plex-a:32400")).shouldBeRight()
                serverRepo.upsert(routingPlexServer("srv-plex-b", "plex-b", "Plex B", "mach-b", "http://plex-b:32400")).shouldBeRight()
                userRepo.upsert(UserRecord("u-a", "srv-plex-a", "ext-alice", "alice", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()
                libraryRepo.upsertSection(LibrarySectionRecord("srv-plex-a", "1", "Movies", "movie", updatedAtMs = 1L)).shouldBeRight()
                libraryRepo.upsertSection(LibrarySectionRecord("srv-plex-b", "1", "Private", "movie", updatedAtMs = 1L)).shouldBeRight()
                // Alice ONLY has access to Plex A section "1", ZERO access to Plex B.
                libraryRepo.replaceUserLibraryAccess(
                    serverId = "srv-plex-a",
                    records =
                        listOf(
                            UserLibraryAccessRecord(
                                serverId = "srv-plex-a",
                                externalUserId = "ext-alice",
                                allLibraries = false,
                                sectionKeys = setOf("1"),
                                updatedAtMs = 1L,
                            ),
                        ),
                ).shouldBeRight()

                val plexAAdapter =
                    StubMultiServerAdapter(
                        machineId = "mach-a",
                        sectionLookup = { MiruError.NotFound("Media", it).left() },
                    )
                val plexBAdapter =
                    StubMultiServerAdapter(
                        machineId = "mach-b",
                        sectionLookup = { key -> if (key == "999") "1".right() else MiruError.NotFound("Media", key).left() },
                    )
                val resolver =
                    object : ServerAdapterResolver {
                        override suspend fun activeServerAdapters(): List<Pair<String?, MediaServerAdapter>> =
                            listOf("srv-plex-a" to plexAAdapter, "srv-plex-b" to plexBAdapter)

                        override suspend fun adapterForServer(serverId: String?): MediaServerAdapter? =
                            when (serverId) {
                                "srv-plex-a" -> plexAAdapter
                                "srv-plex-b" -> plexBAdapter
                                else -> plexAAdapter
                            }
                    }

                val checker = MediaSectionAccessChecker(libraryRepository = libraryRepo, adapterResolver = resolver)
                val alice =
                    MiruPrincipal(
                        accountId = "acc-alice",
                        username = "alice",
                        role = MiruRole.USER,
                        authSource = AuthSource.SESSION_COOKIE,
                        linkedMediaUserIds = setOf("u-a"),
                    )

                // Item "999" ONLY lives on Plex B in section "1"; Alice has no access to Plex B.
                val result = checker.requireAccessForRatingKey(principal = alice, ratingKey = "999", serverId = null)
                result.shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test(
            "R5: MediaDetailsService without serverId resolves accessible Plex B item " +
                "instead of failing 403 on forbidden Plex A collision",
        ) {
            val dir = Files.createTempDirectory("miru-r5-details-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val serverRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val libraryRepo = ExposedLibraryRepository(handle)
            val historyRepo = ExposedPlaybackHistoryRepository(handle)
            try {
                serverRepo.upsert(routingPlexServer("srv-plex-a", "plex-a", "Plex A", "mach-a", "http://plex-a:32400")).shouldBeRight()
                serverRepo.upsert(routingPlexServer("srv-plex-b", "plex-b", "Plex B", "mach-b", "http://plex-b:32400")).shouldBeRight()
                userRepo.upsert(UserRecord("u-a", "srv-plex-a", "ext-a", "alice", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()
                userRepo.upsert(UserRecord("u-b", "srv-plex-b", "ext-b", "alice", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()
                libraryRepo.upsertSection(LibrarySectionRecord("srv-plex-a", "1", "Movies", "movie", updatedAtMs = 1L)).shouldBeRight()
                libraryRepo.upsertSection(LibrarySectionRecord("srv-plex-a", "2", "Private", "movie", updatedAtMs = 1L)).shouldBeRight()
                libraryRepo.upsertSection(LibrarySectionRecord("srv-plex-b", "2", "Anime", "movie", updatedAtMs = 1L)).shouldBeRight()
                // Alice can access Plex A section "1" (NOT "2") and Plex B section "2".
                libraryRepo.replaceUserLibraryAccess(
                    serverId = "srv-plex-a",
                    records =
                        listOf(
                            UserLibraryAccessRecord(
                                serverId = "srv-plex-a",
                                externalUserId = "ext-a",
                                allLibraries = false,
                                sectionKeys = setOf("1"),
                                updatedAtMs = 1L,
                            ),
                        ),
                ).shouldBeRight()
                libraryRepo.replaceUserLibraryAccess(
                    serverId = "srv-plex-b",
                    records =
                        listOf(
                            UserLibraryAccessRecord(
                                serverId = "srv-plex-b",
                                externalUserId = "ext-b",
                                allLibraries = false,
                                sectionKeys = setOf("2"),
                                updatedAtMs = 1L,
                            ),
                        ),
                ).shouldBeRight()
                // ratingKey "100" exists on BOTH Plex A (section "2", forbidden) and Plex B (section "2", allowed).
                libraryRepo.upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord("srv-plex-a", "100", "2", "movie", "Secret Film", addedAtMs = 1L, updatedAtMs = 1L),
                        MediaItemCacheRecord("srv-plex-b", "100", "2", "movie", "Spirited Away", addedAtMs = 1L, updatedAtMs = 1L),
                    ),
                ).shouldBeRight()

                val plexAAdapter =
                    StubMultiServerAdapter(
                        machineId = "mach-a",
                        detailsLookup = {
                            MediaItemDetails(
                                ratingKey = "100",
                                mediaType = MediaType.MOVIE,
                                title = "Secret Film",
                                librarySectionId = "2",
                                librarySectionTitle = "Private",
                            ).right()
                        },
                    )
                val plexBAdapter =
                    StubMultiServerAdapter(
                        machineId = "mach-b",
                        detailsLookup = {
                            MediaItemDetails(
                                ratingKey = "100",
                                mediaType = MediaType.MOVIE,
                                title = "Spirited Away",
                                librarySectionId = "2",
                                librarySectionTitle = "Anime",
                            ).right()
                        },
                    )
                val resolver =
                    object : ServerAdapterResolver {
                        override suspend fun activeServerAdapters(): List<Pair<String?, MediaServerAdapter>> =
                            listOf("srv-plex-a" to plexAAdapter, "srv-plex-b" to plexBAdapter)

                        override suspend fun adapterForServer(serverId: String?): MediaServerAdapter? =
                            when (serverId) {
                                "srv-plex-a" -> plexAAdapter
                                "srv-plex-b" -> plexBAdapter
                                else -> plexAAdapter
                            }
                    }

                val checker = MediaSectionAccessChecker(libraryRepository = libraryRepo, adapterResolver = resolver)
                val service =
                    MediaDetailsService(
                        adapterResolver = resolver,
                        playbackHistoryRepository = historyRepo,
                        libraryRepository = libraryRepo,
                        sectionAccessChecker = checker,
                        mediaServerRepository = serverRepo,
                        userRepository = userRepo,
                    )
                val alice =
                    MiruPrincipal(
                        accountId = "acc-alice",
                        username = "alice",
                        role = MiruRole.USER,
                        authSource = AuthSource.SESSION_COOKIE,
                        linkedMediaUserIds = setOf("u-a", "u-b"),
                    )

                val details = service.getMediaDetails(principal = alice, ratingKey = "100", serverId = null).shouldBeRight()
                details.title shouldBe "Spirited Away"
                details.serverId shouldBe "srv-plex-b"
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("R6: StreamControlService rejects ambiguous sessionKey='1' termination without serverId instead of killing Plex A's session") {
            val dir = Files.createTempDirectory("miru-r6-term-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val serverRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val activeRepo = ExposedActiveSessionRepository(handle)
            val guardrailRepo = ExposedGuardrailRuleRepository(handle)
            val auditRepo = ExposedStreamTerminationAuditRepository(handle)
            try {
                serverRepo.upsert(routingPlexServer("srv-plex-a", "plex-a", "Plex A", "mach-a", "http://plex-a:32400")).shouldBeRight()
                serverRepo.upsert(routingPlexServer("srv-plex-b", "plex-b", "Plex B", "mach-b", "http://plex-b:32400")).shouldBeRight()
                userRepo.upsert(UserRecord("u-a", "srv-plex-a", "ext-1", "alice", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()
                userRepo.upsert(UserRecord("u-b", "srv-plex-b", "ext-1", "bob", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()

                activeRepo.upsert(
                    ActiveSessionRecord(
                        serverId = "srv-plex-a",
                        sessionKey = "1",
                        sessionId = "plex-a-1",
                        userId = "u-a",
                        media = MediaMetadataRecord(ratingKey = "10", mediaType = "movie", title = "Movie A", durationMs = 7_200_000L),
                        viewOffsetMs = 60_000L,
                        state = "playing",
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV"),
                        startedAtMs = 1_000L,
                        lastSeenAtMs = 2_000L,
                    ),
                ).shouldBeRight()
                activeRepo.upsert(
                    ActiveSessionRecord(
                        serverId = "srv-plex-b",
                        sessionKey = "1",
                        sessionId = "plex-b-1",
                        userId = "u-b",
                        media = MediaMetadataRecord(ratingKey = "20", mediaType = "movie", title = "Movie B", durationMs = 7_200_000L),
                        viewOffsetMs = 60_000L,
                        state = "playing",
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Shield"),
                        startedAtMs = 1_000L,
                        lastSeenAtMs = 2_000L,
                    ),
                ).shouldBeRight()

                val plexAAdapter = StubMultiServerAdapter(machineId = "mach-a")
                val plexBAdapter = StubMultiServerAdapter(machineId = "mach-b")
                val resolver =
                    object : ServerAdapterResolver {
                        override suspend fun activeServerAdapters(): List<Pair<String?, MediaServerAdapter>> =
                            listOf("srv-plex-a" to plexAAdapter, "srv-plex-b" to plexBAdapter)

                        override suspend fun adapterForServer(serverId: String?): MediaServerAdapter? =
                            when (serverId) {
                                "srv-plex-a" -> plexAAdapter
                                "srv-plex-b" -> plexBAdapter
                                else -> plexAAdapter
                            }
                    }

                val service =
                    StreamControlService(
                        adapterResolver = resolver,
                        activeSessionRepository = activeRepo,
                        userRepository = userRepo,
                        guardrailRuleRepository = guardrailRepo,
                        auditRepository = auditRepo,
                    )
                val admin = routingAdminPrincipal()

                val result = service.terminateStream(principal = admin, sessionId = "1", reason = "Stop", serverId = null)
                result.shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
                plexAAdapter.terminatedSessions shouldBe emptyList()
                plexBAdapter.terminatedSessions shouldBe emptyList()
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("R7: DefaultWebhookContextResolver does not inject Plex A name/externalUrl into Plex B payload when lookup misses") {
            val dir = Files.createTempDirectory("miru-r7-wh-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val userRepo = ExposedUserRepository(handle)
            try {
                val plexASummary =
                    ServerSummary(
                        id = "srv-plex-a",
                        name = "Home Plex",
                        externalUrl = "https://home.example.com",
                    )
                val resolver =
                    DefaultWebhookContextResolver(
                        userRepository = userRepo,
                        serverSummaryById = { id -> if (id == "srv-plex-a") plexASummary else null },
                        defaultServerSummary = { plexASummary },
                    )

                val resolved = resolver.resolveServer("srv-plex-b").shouldNotBeNull()
                resolved.id shouldBe "srv-plex-b"
                resolved.name.shouldBeNull()
                resolved.externalUrl.shouldBeNull()
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test(
            "R8: MiruMetricsService keeps separate miru_websocket_connected series for two declarative Plex servers " +
                "before serverId resolves",
        ) {
            val initialStates =
                listOf(
                    ServerWebsocketStateEvent("env:PLEX1", serverId = null, serverName = "Plex", connected = true),
                    ServerWebsocketStateEvent("env:PLEX2", serverId = null, serverName = "Plex", connected = false),
                )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val service =
                MiruMetricsService(
                    sessionEvents = emptyFlow(),
                    activeSessionsProvider = { emptyList() },
                    allServerNamesProvider = { emptyMap() },
                    websocketStateEvents = emptyFlow(),
                    currentWebsocketStatesProvider = { initialStates },
                    scope = scope,
                )
            try {
                service.start()
                delay(150L)

                val scrape = service.scrape()
                val wsLines = scrape.lineSequence().filter { it.startsWith("miru_websocket_connected{") }.toList()
                wsLines shouldHaveSize 2
            } finally {
                service.stop()
                scope.cancel()
            }
        }

        test("R9: MediaServerRegistry.triggerSync with sectionKey='1' and serverId=null rejects ambiguity across two Plex servers") {
            val dir = Files.createTempDirectory("miru-r9-sync-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val serverRepo = ExposedMediaServerRepository(handle)
            val libraryRepo = ExposedLibraryRepository(handle)
            val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            val engine =
                MockEngine { req ->
                    when ("${req.url.host}:${req.url.port}" to req.url.encodedPath) {
                        "plex1.local:32400" to "/" ->
                            respond(
                                """{"MediaContainer":{"machineIdentifier":"mach-1","friendlyName":"Plex 1","version":"1.41"}}""",
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                        "plex2.local:32400" to "/" ->
                            respond(
                                """{"MediaContainer":{"machineIdentifier":"mach-2","friendlyName":"Plex 2","version":"1.41"}}""",
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                        "plex1.local:32400" to "/library/sections" ->
                            respond(
                                """{"MediaContainer":{"Directory":[{"key":"1","title":"Movies","type":"movie"}]}}""",
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                        "plex2.local:32400" to "/library/sections" ->
                            respond(
                                """{"MediaContainer":{"Directory":[{"key":"1","title":"Anime","type":"movie"}]}}""",
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                        else -> respond("""{"MediaContainer":{"size":0,"totalSize":0,"Metadata":[]}}""", HttpStatusCode.OK, jsonHeaders)
                    }
                }
            val envServers =
                listOf(
                    DeclaredMediaServerConfig(
                        key = "PLEX1",
                        serverType = "plex",
                        baseUrl = "http://plex1.local:32400",
                        token = "tok-1",
                        name = "Plex 1",
                        websocketEnabled = false,
                    ),
                    DeclaredMediaServerConfig(
                        key = "PLEX2",
                        serverType = "plex",
                        baseUrl = "http://plex2.local:32400",
                        token = "tok-2",
                        name = "Plex 2",
                        websocketEnabled = false,
                    ),
                )
            val plexProvider = PlexMediaServerProvider(httpClientEngineFactory = { engine })
            val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val registry =
                MediaServerRegistry(
                    mediaServerRepository = serverRepo,
                    providers = mapOf("plex" to plexProvider),
                    mediaServersConfig = MediaServersConfig(servers = envServers, websocketEnabled = false),
                    runtimeFactory =
                        ServerRuntimeFactory { provider, _, options, targetServerId, onServerIdResolved ->
                            val runtime =
                                ServerInstanceRuntime(
                                    provider = provider,
                                    options = options,
                                    databaseHandle = handle,
                                    sessionConfig = SessionConfig(),
                                    mediaServerRepository = serverRepo,
                                    targetServerId = targetServerId,
                                    onServerIdResolved = onServerIdResolved,
                                )
                            runtime.attachSyncWorkers(
                                libraryStatsCollector =
                                    LibraryStatsCollector(
                                        adapter = runtime.adapter,
                                        serverIdProvider = runtime.serverIdProvider,
                                        libraryRepository = libraryRepo,
                                        scope = syncScope,
                                    ),
                                userSyncService = null,
                            )
                            runtime
                        },
                )
            try {
                registry.bootConfiguredServers()
                // Both Plex servers have sectionKey="1" (Movies vs Anime).
                // Triggering sync for sectionKey="1" without serverId must fail with Conflict rather than syncing both!
                val result = registry.triggerSync(deep = false, sectionKey = "1", serverId = null)
                result.shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
            } finally {
                registry.stop()
                syncScope.cancel()
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test(
            "S1: ArtworkProxyService tries multiple unresolved servers (serverId=null) " +
                "without dropping the second or poisoning shared cache",
        ) {
            val dir = Files.createTempDirectory("miru-s1-art-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val userRepo = ExposedUserRepository(handle)
            try {
                val bytesB = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
                val adapterA = StubMultiServerAdapter(machineId = "mach-a", artworkLookup = { MiruError.NotFound("Artwork", it).left() })
                val adapterB = StubMultiServerAdapter(machineId = "mach-b", artworkLookup = { ArtworkData(bytesB, "image/png").right() })
                val resolver =
                    object : ServerAdapterResolver {
                        override suspend fun activeServerAdapters(): List<Pair<String?, MediaServerAdapter>> =
                            listOf(null to adapterA, null to adapterB)

                        override suspend fun adapterForServer(serverId: String?): MediaServerAdapter? = adapterA
                    }
                val proxy =
                    ArtworkProxyService(
                        adapterResolver = resolver,
                        userRepository = userRepo,
                        cache = BoundedArtworkCache(maxBytes = 1024 * 1024),
                    )
                val admin = routingAdminPrincipal()

                // Both unresolved servers (sid == null) must be tried, resolving artwork from adapterB.
                val fetched =
                    proxy
                        .getMediaArtwork(principal = admin, ratingKey = "42", kind = ArtworkKind.THUMB, serverId = null)
                        .shouldBeRight()
                fetched.bytes shouldBe bytesB
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("S2: ServerInstanceRuntime rejects 'unknown' machineId and does not permanently cache an old serverId during startup outage") {
            val dir = Files.createTempDirectory("miru-s2-runtime-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val serverRepo = ExposedMediaServerRepository(handle)
            val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            var online = false
            var machineIdToReturn = "unknown"
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/" ->
                            if (!online) {
                                respond("offline", HttpStatusCode.ServiceUnavailable)
                            } else {
                                val payload =
                                    """{"MediaContainer":{"machineIdentifier":"$machineIdToReturn",""" +
                                        """"friendlyName":"New Plex","version":"1.41"}}"""
                                respond(
                                    payload,
                                    HttpStatusCode.OK,
                                    jsonHeaders,
                                )
                            }
                        else -> respond("""{"MediaContainer":{"size":0,"Metadata":[]}}""", HttpStatusCode.OK, jsonHeaders)
                    }
                }
            try {
                // Historical disconnected Plex-1 previously lived at the same URL.
                serverRepo.upsert(
                    MediaServerRecord(
                        id = "srv-old-1",
                        slug = "old-plex",
                        name = "Old Plex",
                        serverType = "plex",
                        machineId = "mach-old-1",
                        baseUrl = "http://192.168.1.50:32400",
                        encryptedToken = null,
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                ).shouldBeRight()

                val runtime =
                    ServerInstanceRuntime(
                        provider = PlexMediaServerProvider(httpClientEngineFactory = { engine }),
                        options =
                            ServerRuntimeOptions(
                                websocketEnabled = false,
                                staticConfig =
                                    StaticServerConfig(
                                        baseUrl = "http://192.168.1.50:32400",
                                        secret = "tok-new",
                                        envKey = "NEW_PLEX",
                                    ),
                            ),
                        databaseHandle = handle,
                        mediaServerRepository = serverRepo,
                    )
                runtime.initialize().shouldBeRight() shouldBe true

                // While offline, baseUrl fallback returns old ID transiently without mutating DB or caching it.
                runtime.serverIdProvider().shouldBeRight() shouldBe "srv-old-1"
                runtime.cachedServerIdOrNull().shouldBeNull()

                // Online with placeholder "unknown" machineId is rejected by registration instead of colliding on "unknown".
                online = true
                machineIdToReturn = "unknown"
                runtime.ensureServerRegistered().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                runtime.cachedServerIdOrNull().shouldBeNull()

                // Once real machineIdentifier is returned, explicit registration creates & caches a distinct server ID (NOT srv-old-1).
                machineIdToReturn = "mach-new-2"
                val resolvedId = runtime.ensureServerRegistered().shouldBeRight()
                resolvedId shouldNotBe "srv-old-1"
                runtime.cachedServerIdOrNull() shouldBe resolvedId
                runtime.serverIdProvider().shouldBeRight() shouldBe resolvedId
                runtime.stop()
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test(
            "S3: PlexMediaServerAdapter filters out sibling Plex server friends using /api/users <Server> tags " +
                "when shared_servers fails",
        ) {
            val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            val xmlHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Xml.toString())
            val engine =
                MockEngine { req ->
                    when {
                        req.url.host == "plex.tv" && req.url.encodedPath == "/api/v2/user" ->
                            respond(
                                """{"id":999,"username":"owner","title":"Owner","email":"owner@example.com"}""",
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                        req.url.host == "plex.tv" && req.url.encodedPath == "/api/users" ->
                            respond(
                                """
                                <MediaContainer>
                                  <User id="2002" username="alice" title="Alice" email="alice@example.com" home="0">
                                    <Server machineIdentifier="mach-plex-1" />
                                  </User>
                                  <User id="3003" username="bob" title="Bob" email="bob@example.com" home="0">
                                    <Server machineIdentifier="mach-plex-2" />
                                  </User>
                                </MediaContainer>
                                """.trimIndent(),
                                HttpStatusCode.OK,
                                xmlHeaders,
                            )
                        req.url.host == "plex.tv" && req.url.encodedPath.endsWith("/shared_servers") ->
                            respond("rate limited", HttpStatusCode.TooManyRequests)
                        req.url.encodedPath == "/" ->
                            respond(
                                """{"MediaContainer":{"machineIdentifier":"mach-plex-1","friendlyName":"Plex 1","version":"1.41"}}""",
                                HttpStatusCode.OK,
                                jsonHeaders,
                            )
                        req.url.encodedPath == "/accounts" ->
                            respond("""{"MediaContainer":{"Account":[{"id":1,"name":"owner"}]}}""", HttpStatusCode.OK, jsonHeaders)
                        else -> respond("not found", HttpStatusCode.NotFound)
                    }
                }
            val httpClient = createPlexHttpClient(engine)
            val adapter =
                PlexMediaServerAdapter(
                    config = PlexConfig(baseUrl = "http://plex1.local:32400", token = "tok-1"),
                    httpClient = httpClient,
                    plexTvBaseUrl = "https://plex.tv",
                )
            try {
                val roster = adapter.fetchUserRoster().shouldBeRight()
                val usernames = roster.users.map { it.username }
                ("owner" in usernames) shouldBe true
                ("alice" in usernames) shouldBe true
                // Bob only has access to mach-plex-2 and must NOT be imported into mach-plex-1!
                usernames.none { it == "bob" } shouldBe true
            } finally {
                httpClient.close()
            }
        }

        test("S4: MiruMetricsService refreshes disambiguated server labels when a second same-named server is added at runtime") {
            val serverNames = linkedMapOf("1111-aaaa" to "Plex")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val service =
                MiruMetricsService(
                    sessionEvents = emptyFlow(),
                    activeSessionsProvider = { emptyList() },
                    allServerNamesProvider = { serverNames.toMap() },
                    scope = scope,
                )
            try {
                service.start()
                val s1 =
                    ActiveSessionRecord(
                        serverId = "1111-aaaa",
                        sessionKey = "1",
                        sessionId = "s1",
                        userId = "u1",
                        media = MediaMetadataRecord(ratingKey = "10", mediaType = "movie", title = "Dune", durationMs = 7_200_000L),
                        viewOffsetMs = 60_000L,
                        state = "playing",
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV", location = "lan"),
                        startedAtMs = 1_000L,
                        lastSeenAtMs = 2_000L,
                    )
                service.handleSessionEvent(SessionEvent.SessionStarted("1111-aaaa", s1.key, 1_000L, s1))

                // Now a second Plex server named "Plex" is added at runtime.
                serverNames["2222-bbbb"] = "Plex"
                val s2 = s1.copy(serverId = "2222-bbbb", sessionId = "s2")
                service.handleSessionEvent(SessionEvent.SessionStarted("2222-bbbb", s2.key, 2_000L, s2))

                val scrapeAfterStart = service.scrape()
                scrapeAfterStart shouldContain """server="Plex (1111)""""
                scrapeAfterStart shouldContain """server="Plex (2222)""""
                scrapeAfterStart shouldNotContain """server="Plex""""

                // Stopping s1 must record miru_plays_completed_total with the disambiguated label "Plex (1111)".
                val history1 =
                    PlaybackHistoryRecord(
                        id = "h1",
                        serverId = "1111-aaaa",
                        userId = "u1",
                        media = s1.media,
                        viewOffsetMs = 6_800_000L,
                        watchedDurationSec = 6800,
                        completionPercent = 95.0,
                        isWatched = true,
                        streamTech = s1.streamTech,
                        player = s1.player,
                        startedAtMs = 1_000L,
                        stoppedAtMs = 6_801_000L,
                    )
                service.handleSessionEvent(
                    SessionEvent.SessionStopped(
                        serverId = "1111-aaaa",
                        key = s1.key,
                        timestampMs = 6_801_000L,
                        session = s1,
                        historyRecord = history1,
                        mergedIntoHistory = false,
                        reason = StopReason.EXPLICIT_STOP,
                    ),
                )
                val scrapeAfterStop = service.scrape()
                val expectedCounter =
                    """miru_plays_completed_total{decision="direct_play",media_type="movie",server="Plex (1111)"}"""
                scrapeAfterStop shouldContain expectedCounter
            } finally {
                service.stop()
                scope.cancel()
            }
        }

        test("S5: StreamsAndUsersService.listActiveStreams joins all server names for admins on unfiltered multi-server requests") {
            val dir = Files.createTempDirectory("miru-s5-srvname-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val serverRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val activeRepo = ExposedActiveSessionRepository(handle)
            val historyRepo = ExposedPlaybackHistoryRepository(handle)
            try {
                serverRepo.upsert(routingPlexServer("srv-plex-a", "plex-a", "Plex A", "mach-a", "http://plex-a:32400")).shouldBeRight()
                serverRepo.upsert(routingPlexServer("srv-plex-b", "plex-b", "Plex B", "mach-b", "http://plex-b:32400")).shouldBeRight()

                val service =
                    StreamsAndUsersService(
                        activeSessionRepository = activeRepo,
                        userRepository = userRepo,
                        playbackHistoryRepository = historyRepo,
                        serverNameProvider = { "Plex A" },
                        mediaServerRepository = serverRepo,
                    )
                val admin = routingAdminPrincipal()
                val response = service.listActiveStreams(admin, serverId = null).shouldBeRight()
                response.serverName.shouldNotBeNull() shouldContain "Plex A"
                response.serverName.shouldNotBeNull() shouldContain "Plex B"
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })

private fun routingPlexServer(
    id: String,
    slug: String,
    name: String,
    machineId: String,
    baseUrl: String,
): MediaServerRecord =
    MediaServerRecord(
        id = id,
        slug = slug,
        name = name,
        serverType = "plex",
        machineId = machineId,
        baseUrl = baseUrl,
        createdAtMs = 1L,
        updatedAtMs = 1L,
    )

private fun routingAdminPrincipal(): MiruPrincipal =
    MiruPrincipal(
        accountId = "admin-1",
        username = "admin",
        role = MiruRole.ADMIN,
        authSource = AuthSource.SESSION_COOKIE,
    )
