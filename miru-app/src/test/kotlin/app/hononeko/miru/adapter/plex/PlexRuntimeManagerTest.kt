package app.hononeko.miru.adapter.plex

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.LibraryCatalogCapability
import app.hononeko.miru.adapter.MediaDetailsCapability
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.RealtimeEventSource
import app.hononeko.miru.adapter.SessionControlCapability
import app.hononeko.miru.adapter.UserRosterCapability
import app.hononeko.miru.adapter.events
import app.hononeko.miru.adapter.fetchLibraryCount
import app.hononeko.miru.adapter.fetchLibraryItems
import app.hononeko.miru.adapter.fetchLibrarySections
import app.hononeko.miru.adapter.fetchUserLibraryAccess
import app.hononeko.miru.adapter.fetchUserRoster
import app.hononeko.miru.adapter.fetchUsers
import app.hononeko.miru.adapter.terminateSession
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserRoster
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.adapter.DelegatingMediaServerAdapter
import app.hononeko.miru.runtime.ServerInstanceRuntime
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.mediaServerSecretDecryptor
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.PlexConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.session.ReconcileTrigger
import app.hononeko.miru.session.SessionEvent
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val TEST_ENC_KEY = "runtime-manager-test-encryption-key-32c"

private class DelegatingTestStubAdapter(
    override val serverType: String = "plex",
) : MediaServerAdapter,
    LibraryCatalogCapability,
    UserRosterCapability,
    SessionControlCapability,
    MediaDetailsCapability,
    RealtimeEventSource {
    var healthResult: Either<MiruError, ServerIdentity> =
        ServerIdentity(machineIdentifier = "mach-stub", friendlyName = "Stub Plex", version = "1.0").right()

    override fun events(): Flow<MediaServerEvent> = emptyFlow()

    override suspend fun fetchMediaChildren(
        ratingKey: String,
        allLeaves: Boolean,
    ): Either<MiruError, List<MediaItemDetails>> =
        super<MediaDetailsCapability>.fetchMediaChildren(ratingKey, allLeaves)

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> = healthResult

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = emptyList<ActiveStreamSnapshot>().right()

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = emptyList<MediaUser>().right()

    override suspend fun fetchUserRoster(): Either<MiruError, MediaUserRoster> =
        MediaUserRoster(users = listOf(MediaUser(externalId = "2002", username = "yuki", displayName = "Yuki")), complete = true).right()

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> = emptyList<LibrarySectionInfo>().right()

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> = 42.right()

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> = LibraryItemsPage(totalSize = 0, offset = start, items = emptyList()).right()

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
        MediaItemDetails(ratingKey = ratingKey, mediaType = MediaType.MOVIE, title = "Stub Movie").right()

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String = "/library/metadata/$ratingKey/${if (isBackdrop) "art" else "thumb"}"

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = ArtworkData(bytes = byteArrayOf(1, 2, 3), contentType = "image/png").right()

    override suspend fun fetchUserLibraryAccess(): Either<MiruError, List<MediaUserLibraryAccess>> =
        listOf(MediaUserLibraryAccess(externalUserId = "2002", allLibraries = false, sectionKeys = setOf("1"))).right()

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> = Unit.right()
}

class PlexRuntimeManagerTest :
    FunSpec({
        test("DelegatingMediaServerAdapter returns UpstreamUnavailable when unconfigured and delegates + emits when configured") {
            val adapter = DelegatingMediaServerAdapter()
            adapter.currentDelegate().shouldBeNull()

            adapter.checkHealth().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            adapter.fetchActiveSessions().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            adapter.fetchUsers().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            adapter.fetchUserRoster().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            adapter.fetchLibrarySections().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            adapter.fetchLibraryCount("1").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            adapter.fetchLibraryItems("1").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            adapter.fetchArtwork("/library/metadata/1/thumb").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            adapter.fetchUserLibraryAccess().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            adapter.terminateSession("s-1", "Maintenance").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()

            val stub = DelegatingTestStubAdapter()
            adapter.setDelegate(stub)
            adapter.currentDelegate() shouldBe stub

            adapter.checkHealth().shouldBeRight().machineIdentifier shouldBe "mach-stub"
            adapter.fetchActiveSessions().shouldBeRight().shouldBeEmpty()
            adapter.fetchUsers().shouldBeRight().shouldBeEmpty()
            // The roster, and whether it is complete, comes from the delegate rather than the incomplete default.
            adapter.fetchUserRoster().shouldBeRight() shouldBe
                MediaUserRoster(users = listOf(MediaUser(externalId = "2002", username = "yuki", displayName = "Yuki")), complete = true)
            adapter.fetchLibrarySections().shouldBeRight().shouldBeEmpty()
            adapter.fetchLibraryCount("1").shouldBeRight() shouldBe 42
            adapter.fetchLibraryItems("1").shouldBeRight().totalSize shouldBe 0
            adapter.fetchArtwork("/library/metadata/1/thumb").shouldBeRight().contentType shouldBe "image/png"
            adapter.fetchUserLibraryAccess().shouldBeRight() shouldBe
                listOf(MediaUserLibraryAccess(externalUserId = "2002", allLibraries = false, sectionKeys = setOf("1")))
            adapter.terminateSession("s-1", "Maintenance").shouldBeRight()

            val event = MediaServerEvent.PlayingEvent(sessionKey = "10", ratingKey = "20", state = PlaybackState.PLAYING)
            val received = CompletableDeferred<MediaServerEvent>()
            val job = launch { received.complete(adapter.events().first()) }
            kotlinx.coroutines.yield()
            adapter.emitEvent(event)
            withTimeout(2_000) { received.await() } shouldBe event
            job.cancel()
        }

        test("PlexRuntimeManager supports zero-config startup, decrypt failure, reload, sync hook, and DB fallback") {
            val tempDir = Files.createTempDirectory("miru-runtime-mgr-test-")
            try {
                val dbPath = tempDir.resolve("runtime.db").toString()
                val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
                val serverRepo = ExposedMediaServerRepository(handle)
                val reachable = AtomicBoolean(true)
                val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

                val mockEngine =
                    MockEngine { req ->
                        if (!reachable.get()) {
                            respond("Down", HttpStatusCode.ServiceUnavailable)
                        } else {
                            when (req.url.encodedPath) {
                                "/" ->
                                    respond(
                                        content =
                                            """
                                            {"MediaContainer":{"machineIdentifier":"mach-1","friendlyName":"Plex 1","version":"1.41"}}
                                            """.trimIndent(),
                                        status = HttpStatusCode.OK,
                                        headers = jsonHeaders,
                                    )
                                "/status/sessions" ->
                                    respond(
                                        content = PlexFixtures.localOwnerSessionJson,
                                        status = HttpStatusCode.OK,
                                        headers = jsonHeaders,
                                    )
                                "/api/v2/user" ->
                                    respond(
                                        content = PlexFixtures.plexTvUserJson,
                                        status = HttpStatusCode.OK,
                                        headers = jsonHeaders,
                                    )
                                else -> respond("Not found", HttpStatusCode.NotFound)
                            }
                        }
                    }

                val manager =
                    ServerInstanceRuntime(
                        provider = PlexMediaServerProvider(httpClientEngineFactory = { mockEngine }),
                        options = PlexConfig(websocketEnabled = false).toRuntimeOptions(),
                        databaseHandle = handle,
                        sessionConfig = SessionConfig(),
                        mediaServerRepository = serverRepo,
                        secretDecryptor = mediaServerSecretDecryptor(TEST_ENC_KEY),
                    )

                // Zero-config state
                manager.initialize().shouldBeRight() shouldBe false
                manager.isConfigured() shouldBe false
                manager.currentCredentialSource() shouldBe CredentialSource.NOT_CONFIGURED
                manager.currentServerName().shouldBeNull()
                manager.serverIdProvider().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()

                // Reload activates pipeline and triggers sync callback (even if callback throws)
                val syncCalled = CompletableDeferred<Unit>()
                manager.setOnReloadLibrarySync {
                    syncCalled.complete(Unit)
                    error("simulated sync failure")
                }
                manager.reload(baseUrl = "http://plex.local:32400", secret = "tok-1", machineId = "mach-1")
                withTimeout(2_000) { syncCalled.await() }
                manager.isConfigured() shouldBe true
                manager.currentBaseUrl() shouldBe "http://plex.local:32400"
                manager.currentMachineId() shouldBe "mach-1"
                manager.currentCredentialSource() shouldBe CredentialSource.STORED_ENCRYPTED

                // serverIdProvider resolves via checkHealth and caches id; default plex.tv lookup resolves local owner
                val resolvedId = manager.serverIdProvider().shouldBeRight()
                manager.serverIdProvider().shouldBeRight() shouldBe resolvedId
                manager.currentServerName() shouldBe "Plex 1"
                val active = manager.adapter.fetchActiveSessions().shouldBeRight().single()
                active.user.externalId shouldBe "99887766"
                active.user.username shouldBe "kerrlab"

                // Reload while Plex unreachable exercises DB fallback for serverIdProvider
                reachable.set(false)
                manager.reload(baseUrl = "http://plex.local:32400/", secret = "tok-2", machineId = "mach-1")
                manager.serverIdProvider().shouldBeRight() shouldBe resolvedId

                manager.stop()
                manager.isConfigured() shouldBe false
                manager.currentCredentialSource() shouldBe CredentialSource.NOT_CONFIGURED
                manager.currentBaseUrl().shouldBeNull()
                manager.currentServerName().shouldBeNull()

                // Encrypted DB record with missing key returns Left on initialize
                val encrypted =
                    CredentialCrypto
                        .encrypt("tok-stored", TEST_ENC_KEY, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "mach-stored")
                        .shouldBeRight()
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-stored",
                            name = "Stored Plex",
                            serverType = "plex",
                            machineId = "mach-stored",
                            baseUrl = "http://stored.local:32400",
                            encryptedToken = encrypted,
                            clientIdentifier = "cid-stored",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val noKeyManager =
                    ServerInstanceRuntime(
                        provider = PlexMediaServerProvider(httpClientEngineFactory = { mockEngine }),
                        options = PlexConfig(websocketEnabled = false).toRuntimeOptions(),
                        databaseHandle = handle,
                        mediaServerRepository = serverRepo,
                        secretDecryptor = mediaServerSecretDecryptor(null),
                    )
                noKeyManager.initialize().shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                noKeyManager.stop()

                // Static env config ignores reloadFromStoredCredentials and activates via start()
                val staticManager =
                    ServerInstanceRuntime(
                        provider = PlexMediaServerProvider(httpClientEngineFactory = { mockEngine }),
                        options =
                            PlexConfig(
                                baseUrl = "http://env.local:32400",
                                token = "env-tok",
                                websocketEnabled = false,
                            ).toRuntimeOptions(),
                        databaseHandle = handle,
                        mediaServerRepository = serverRepo,
                        secretDecryptor = mediaServerSecretDecryptor(TEST_ENC_KEY),
                    )
                val staticSynced = CompletableDeferred<Unit>()
                staticManager.setOnReloadLibrarySync { staticSynced.complete(Unit) }
                staticManager.start()
                withTimeout(2_000) { staticSynced.await() }
                staticManager.isConfigured() shouldBe true
                staticManager.currentCredentialSource() shouldBe CredentialSource.ENV_OVERRIDE
                staticManager.reloadFromStoredCredentials().shouldBeRight() shouldBe false
                // machineId=null matches baseUrl strictly; unmatched baseUrl does not fall back to another server row
                staticManager.reload(baseUrl = "http://plex.local:32400", secret = "tok-p", machineId = null)
                staticManager.currentServerName() shouldBe "Plex 1"
                staticManager.reload(baseUrl = "http://other.local:32400", secret = "tok-o", machineId = null)
                staticManager.currentServerName().shouldBeNull()
                staticManager.stop()

                handle.close()
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        test("PlexRuntimeManager forwards websocketConnected and websocketReconnected across reconnect and hot-reload") {
            val tempDir = Files.createTempDirectory("miru-runtime-ws-test-")
            val connections = AtomicInteger(0)
            val wsServer =
                embeddedServer(Netty, host = "127.0.0.1", port = 0) {
                    install(WebSockets)
                    routing {
                        webSocket("/:/websockets/notifications") {
                            val attempt = connections.incrementAndGet()
                            if (attempt == 1) {
                                // Drop first connection immediately to trigger reconnect
                                close(CloseReason(CloseReason.Codes.GOING_AWAY, "restart"))
                            } else {
                                do {
                                    val result = incoming.receiveCatching()
                                } while (result.isSuccess)
                            }
                        }
                    }
                }.start(wait = false)
            val dbPath = tempDir.resolve("ws.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val port = wsServer.engine.resolvedConnectors().first().port
                val manager =
                    ServerInstanceRuntime(
                        provider = PlexMediaServerProvider(),
                        options = PlexConfig(websocketEnabled = true).toRuntimeOptions(),
                        databaseHandle = handle,
                        mediaServerRepository = ExposedMediaServerRepository(handle),
                        secretDecryptor = mediaServerSecretDecryptor(TEST_ENC_KEY),
                    )
                manager.websocketConnected.value shouldBe false

                val reconnected = async { manager.websocketReconnected.first() }
                manager.reload(baseUrl = "http://127.0.0.1:$port", secret = "ws-tok", machineId = "mach-ws")

                withTimeout(10_000) {
                    reconnected.await()
                    manager.websocketConnected.first { it } shouldBe true
                }

                // Hot-reload cleanly resets and re-establishes websocketConnected without leaking old pipeline
                manager.reload(baseUrl = "http://127.0.0.1:$port", secret = "ws-tok-2", machineId = "mach-ws")
                withTimeout(5_000) {
                    manager.websocketConnected.first { it } shouldBe true
                }

                manager.stop()
                manager.websocketConnected.value shouldBe false
            } finally {
                handle.close()
                wsServer.stop(0, 1_000)
                tempDir.toFile().deleteRecursively()
            }
        }

        test("PlexRuntimeManager activates the active/latest stored Plex row when historical Plex rows exist") {
            val tempDir = Files.createTempDirectory("miru-runtime-switch-test-")
            try {
                val dbPath = tempDir.resolve("switch.db").toString()
                val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
                val serverRepo = ExposedMediaServerRepository(handle)
                val encA =
                    CredentialCrypto
                        .encrypt("tok-a", TEST_ENC_KEY, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "mach-a")
                        .shouldBeRight()
                val encB =
                    CredentialCrypto
                        .encrypt("tok-b", TEST_ENC_KEY, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "mach-b")
                        .shouldBeRight()

                // Seed legacy multi-token Plex rows (A older, B newer)
                serverRepo.upsert(
                    MediaServerRecord(
                        id = "srv-a",
                        name = "Plex A",
                        serverType = "plex",
                        machineId = "mach-a",
                        baseUrl = "http://plex-a.local:32400",
                        encryptedToken = encA,
                        clientIdentifier = "cid-1",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
                serverRepo.upsert(
                    MediaServerRecord(
                        id = "srv-b",
                        name = "Plex B",
                        serverType = "plex",
                        machineId = "mach-b",
                        baseUrl = "http://plex-b.local:32400",
                        encryptedToken = encB,
                        clientIdentifier = "cid-1",
                        createdAtMs = 2_000L,
                        updatedAtMs = 2_000L,
                    ),
                ).shouldBeRight()

                val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                val mockEngine =
                    MockEngine { req ->
                        when (req.url.encodedPath) {
                            "/" ->
                                respond(
                                    """{"MediaContainer":{"machineIdentifier":"mach-b","friendlyName":"Plex B","version":"1.41"}}""",
                                    HttpStatusCode.OK,
                                    jsonHeaders,
                                )
                            else -> respond("{}", HttpStatusCode.OK, jsonHeaders)
                        }
                    }

                val manager =
                    ServerInstanceRuntime(
                        provider = PlexMediaServerProvider(httpClientEngineFactory = { mockEngine }),
                        options = PlexConfig(websocketEnabled = false).toRuntimeOptions(),
                        databaseHandle = handle,
                        mediaServerRepository = serverRepo,
                        secretDecryptor = mediaServerSecretDecryptor(TEST_ENC_KEY),
                    )
                manager.initialize().shouldBeRight() shouldBe true
                manager.currentBaseUrl() shouldBe "http://plex-b.local:32400"
                manager.currentMachineId() shouldBe "mach-b"
                manager.stop()

                // Also verify clearing srv-a credentials leaves only B with a stored token
                serverRepo.clearCredentials("srv-a", 3_000L).shouldBeRight()
                serverRepo.findById("srv-a").shouldBeRight()?.encryptedToken.shouldBeNull()

                val restarted =
                    ServerInstanceRuntime(
                        provider = PlexMediaServerProvider(httpClientEngineFactory = { mockEngine }),
                        options = PlexConfig(websocketEnabled = false).toRuntimeOptions(),
                        databaseHandle = handle,
                        mediaServerRepository = serverRepo,
                        secretDecryptor = mediaServerSecretDecryptor(TEST_ENC_KEY),
                    )
                restarted.initialize().shouldBeRight() shouldBe true
                restarted.currentBaseUrl() shouldBe "http://plex-b.local:32400"
                restarted.currentMachineId() shouldBe "mach-b"
                restarted.stop()
                handle.close()
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        test("ServerInstanceRuntime wires SessionStateEngine and resolves serverId lazily with offline fallback") {
            DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(":memory:")).shouldBeRight().use { handle ->
                val servers = ExposedMediaServerRepository(handle)
                val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                var plexUp = false
                val mockEngine =
                    MockEngine { request ->
                        if (!plexUp) {
                            respond(content = "down", status = HttpStatusCode.ServiceUnavailable)
                        } else {
                            when (request.url.encodedPath) {
                                "/" -> respond(content = PlexFixtures.serverRootJson, status = HttpStatusCode.OK, headers = jsonHeaders)
                                "/status/sessions" ->
                                    respond(content = PlexFixtures.emptySessionsJson, status = HttpStatusCode.OK, headers = jsonHeaders)
                                else -> respond(content = "", status = HttpStatusCode.NotFound)
                            }
                        }
                    }

                val runtime =
                    ServerInstanceRuntime(
                        provider =
                            PlexMediaServerProvider(
                                httpClientEngineFactory = { mockEngine },
                                plexTvBaseUrl = null,
                            ),
                        options =
                            PlexConfig(
                                baseUrl = "http://plex.local:32400",
                                token = "test-token",
                                websocketEnabled = false,
                            ).toRuntimeOptions(),
                        databaseHandle = handle,
                        sessionConfig = SessionConfig(minPlayDurationSeconds = 30),
                        mediaServerRepository = servers,
                    )
                runtime.initialize().shouldBeRight() shouldBe true
                val engine = runtime.sessionEngine

                engine.reconcile(emptyList(), ReconcileTrigger.PERIODIC).shouldBeLeft()
                engine.onSnapshots(emptyList(), ReconcileTrigger.PERIODIC, emptySet())

                plexUp = true
                runtime.ensureServerRegistered().shouldBeRight()
                engine.reconcile(emptyList(), ReconcileTrigger.PERIODIC).shouldBeRight().shouldBeEmpty()
                val persistedServer = servers.findByMachineId("abc123machine").shouldBeRight().shouldNotBeNull()
                persistedServer.name shouldBe "KerrLab Plex"

                plexUp = false
                val runtimeFallback =
                    ServerInstanceRuntime(
                        provider =
                            PlexMediaServerProvider(
                                httpClientEngineFactory = { MockEngine { respond("down", HttpStatusCode.ServiceUnavailable) } },
                                plexTvBaseUrl = null,
                            ),
                        options =
                            PlexConfig(
                                baseUrl = "http://plex.local:32400",
                                token = "test-token",
                                websocketEnabled = false,
                            ).toRuntimeOptions(),
                        databaseHandle = handle,
                        mediaServerRepository = servers,
                    )
                runtimeFallback.initialize().shouldBeRight() shouldBe true
                val fallbackEngine = runtimeFallback.sessionEngine
                val sampleSnap =
                    ActiveStreamSnapshot(
                        sessionId = "plex-sess-1",
                        sessionKey = "10",
                        state = PlaybackState.PLAYING,
                        viewOffsetMs = 10_000L,
                        media = StreamMedia(ratingKey = "100", mediaType = MediaType.MOVIE, title = "Dune", durationMs = 1_000_000L),
                        user = StreamUser(externalId = "1", username = "alice"),
                        player =
                            StreamPlayer(
                                machineIdentifier = "p-1",
                                product = "Plex Web",
                                location = StreamLocation.LAN,
                                isLocal = true,
                            ),
                        technical = StreamTechnicalInfo(decision = StreamDecision.DIRECT_PLAY),
                    )
                val started =
                    fallbackEngine
                        .reconcile(listOf(sampleSnap), ReconcileTrigger.PERIODIC)
                        .shouldBeRight()
                        .single()
                        .shouldBeInstanceOf<SessionEvent.SessionStarted>()
                started.serverId shouldBe persistedServer.id

                runtime.stop()
                runtimeFallback.stop()
            }
        }
    })
