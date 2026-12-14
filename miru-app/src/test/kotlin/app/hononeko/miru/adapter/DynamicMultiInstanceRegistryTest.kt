package app.hononeko.miru.adapter

import app.hononeko.miru.adapter.runtime.ServerRuntimeFactory
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.runtime.ServerInstanceRuntime
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.mediaServerSecretDecryptor
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.DeclaredMediaServerConfig
import app.hononeko.miru.config.MediaServersConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.service.ConnectMediaServerCommand
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.ExternalUrlUpdate
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.SlugUpdate
import app.hononeko.miru.persistence.repository.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.service.MediaServerManagementService
import app.hononeko.miru.service.MediaServerOnboardingService
import app.hononeko.miru.service.MediaServerStatusService
import app.hononeko.miru.session.LiveActiveSessionRepository
import app.hononeko.miru.webhook.RealtimeConnectionWebhookSource
import app.hononeko.miru.webhook.ServerHealthWebhookSource
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong

private const val MULTI_ENC_KEY = "multi-instance-encryption-key-32c"

private data class MockMediaNode(
    val hostPort: String,
    val serverType: String,
    val machineId: String,
    val name: String,
    val token: String,
    val activeSessionsJson: () -> String = {
        if (serverType == "plex") """{"MediaContainer":{"size":0,"Metadata":[]}}""" else "[]"
    },
)

private fun createMultiNodeMockEngine(nodes: List<MockMediaNode>): MockEngine {
    val byHost = nodes.associateBy { it.hostPort }
    val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
    return MockEngine { req ->
        val hostPort = "${req.url.host}:${req.url.port}"
        val node = byHost[hostPort] ?: return@MockEngine respond("Unknown host $hostPort", HttpStatusCode.NotFound)
        if (node.serverType == "plex") {
            val tok = req.headers["X-Plex-Token"]
            if (tok != node.token) return@MockEngine respond("Unauthorized", HttpStatusCode.Unauthorized)
            when (req.url.encodedPath) {
                "/" ->
                    respond(
                        """{"MediaContainer":{"machineIdentifier":"${node.machineId}","friendlyName":"${node.name}","version":"1.41.0"}}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                "/status/sessions" -> respond(node.activeSessionsJson(), HttpStatusCode.OK, jsonHeaders)
                else -> respond("Not found", HttpStatusCode.NotFound)
            }
        } else {
            val auth = req.headers[HttpHeaders.Authorization].orEmpty()
            if (!auth.contains("""Token="${node.token}"""")) return@MockEngine respond("Unauthorized", HttpStatusCode.Unauthorized)
            when (req.url.encodedPath) {
                "/System/Info" ->
                    respond(
                        """{"Id":"${node.machineId}","ServerName":"${node.name}","Version":"10.10.3"}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                "/Sessions" -> respond(node.activeSessionsJson(), HttpStatusCode.OK, jsonHeaders)
                else -> respond("Not found", HttpStatusCode.NotFound)
            }
        }
    }
}

private class MultiInstanceHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val serverRepo: MediaServerRepository,
    val userRepo: ExposedUserRepository,
    val registry: MediaServerRegistry,
    val statusService: MediaServerStatusService,
    val onboardingService: MediaServerOnboardingService,
    val managementService: MediaServerManagementService,
    val liveActiveSessionRepository: LiveActiveSessionRepository,
    val engine: MockEngine,
    val disconnectedIds: MutableList<String>,
) : AutoCloseable {
    override fun close() {
        runCatching { runBlocking { registry.stop() } }.fold(onSuccess = {}, onFailure = {})
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createMultiInstanceHarness(
    nodes: List<MockMediaNode>,
    mediaServersConfig: MediaServersConfig = MediaServersConfig(websocketEnabled = false),
    encryptionKey: String? = MULTI_ENC_KEY,
    existingHandle: DatabaseHandle? = null,
    existingDir: Path? = null,
    serverRepoDecorator: (MediaServerRepository) -> MediaServerRepository = { it },
): MultiInstanceHarness {
    val dir = existingDir ?: Files.createTempDirectory("miru-multi-instance-")
    val handle =
        existingHandle ?: DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
    val nowMs = AtomicLong(1_700_000_000_000L)
    val serverRepo = serverRepoDecorator(ExposedMediaServerRepository(handle))
    val userRepo = ExposedUserRepository(handle)
    val engine = createMultiNodeMockEngine(nodes)
    val decryptor = mediaServerSecretDecryptor(encryptionKey)
    val plexProvider = PlexMediaServerProvider(httpClientEngineFactory = { engine })
    val jfProvider = JellyfinMediaServerProvider(httpClientEngineFactory = { engine })
    val registry =
        MediaServerRegistry(
            mediaServerRepository = serverRepo,
            providers = mapOf(plexProvider.serverType to plexProvider, jfProvider.serverType to jfProvider),
            mediaServersConfig = mediaServersConfig,
            runtimeFactory =
                ServerRuntimeFactory { provider, runtimeKey, options, targetServerId, onServerIdResolved ->
                    ServerInstanceRuntime(
                        provider = provider,
                        options = options,
                        databaseHandle = handle,
                        sessionConfig = SessionConfig(),
                        mediaServerRepository = serverRepo,
                        secretDecryptor = decryptor,
                        clock = { nowMs.get() },
                        targetServerId = targetServerId,
                        runtimeKey = runtimeKey,
                        onServerIdResolved = onServerIdResolved,
                    )
                },
        )
    val statusService = MediaServerStatusService(registry, serverRepo, userRepo, encryptionKey = encryptionKey)
    val onboardingService =
        MediaServerOnboardingService(
            mediaServerRegistry = registry,
            mediaServerRepository = serverRepo,
            encryptionKey = encryptionKey,
            clock = { nowMs.get() },
            dnsResolver = DnsResolver { listOf(InetAddress.getByName("192.168.10.10")) },
        )
    val disconnectedIds = mutableListOf<String>()
    val managementService =
        MediaServerManagementService(
            mediaServerRegistry = registry,
            mediaServerRepository = serverRepo,
            mediaServerStatusService = statusService,
            encryptionKey = encryptionKey,
            onServerDisconnected = { id -> disconnectedIds += id },
            clock = { nowMs.get() },
        )
    val liveActive =
        LiveActiveSessionRepository(
            delegate = ExposedActiveSessionRepository(handle),
            enginesProvider = { registry.runtimes.map { it.sessionEngine } },
            mediaServerRepository = serverRepo,
            topologyVersionProvider = { registry.topologyVersion() },
        )
    return MultiInstanceHarness(
        tempDir = dir,
        dbHandle = handle,
        serverRepo = serverRepo,
        userRepo = userRepo,
        registry = registry,
        statusService = statusService,
        onboardingService = onboardingService,
        managementService = managementService,
        liveActiveSessionRepository = liveActive,
        engine = engine,
        disconnectedIds = disconnectedIds,
    )
}

private val TEST_ADMIN =
    MiruPrincipal(
        accountId = "acc-admin",
        username = "admin",
        email = null,
        role = MiruRole.ADMIN,
        linkedMediaUserIds = emptySet(),
        authSource = AuthSource.API_KEY,
    )

@OptIn(ExperimentalCoroutinesApi::class)
class DynamicMultiInstanceRegistryTest :
    FunSpec({
        test(
            "runs 2 Plex + 2 Jellyfin concurrently (env + stored mix), enforces strict GitOps on env servers, " +
                "and survives HA stop/re-boot",
        ) {
            val nodes =
                listOf(
                    MockMediaNode("192.168.10.11:32400", "plex", "mach-plex-1", "Home Plex", "tok-plex-1"),
                    MockMediaNode("192.168.10.12:32400", "plex", "mach-plex-2", "Plex 4K", "tok-plex-2"),
                    MockMediaNode("192.168.10.21:8096", "jellyfin", "mach-jf-1", "Studio Jellyfin", "tok-jf-1"),
                    MockMediaNode("192.168.10.22:8096", "jellyfin", "mach-jf-2", "Cabin Jellyfin", "tok-jf-2"),
                )
            val envConfig =
                MediaServersConfig(
                    pollIntervalSeconds = 25,
                    websocketEnabled = false,
                    maxServers = 10,
                    servers =
                        listOf(
                            DeclaredMediaServerConfig(
                                key = "HOME",
                                serverType = "plex",
                                baseUrl = "http://192.168.10.11:32400",
                                token = "tok-plex-1",
                                name = "Home Plex Override",
                                slug = "home-plex",
                                externalUrl = "https://home-plex.example.com",
                                pollIntervalSeconds = 12,
                            ),
                            DeclaredMediaServerConfig(
                                key = "STUDIO",
                                serverType = "jellyfin",
                                baseUrl = "http://192.168.10.21:8096",
                                token = "tok-jf-1",
                            ),
                        ),
                )

            createMultiInstanceHarness(nodes, envConfig).use { harness ->
                val initialTopo = harness.registry.topologyVersion()
                harness.registry.bootConfiguredServers()
                harness.registry.runtimes shouldHaveSize 2
                (harness.registry.topologyVersion() > initialTopo) shouldBe true

                // Hot-connect a 2nd Plex and a 2nd Jellyfin via MediaServerOnboardingService
                val addedPlex =
                    harness.onboardingService
                        .connectServer(
                            TEST_ADMIN,
                            ConnectMediaServerCommand(
                                serverType = "plex",
                                baseUrl = "http://192.168.10.12:32400",
                                token = "tok-plex-2",
                                slug = "plex-4k",
                            ),
                        ).shouldBeRight()
                addedPlex.slug shouldBe "plex-4k"
                addedPlex.hotReloaded shouldBe true

                val addedJf =
                    harness.onboardingService
                        .connectServer(
                            TEST_ADMIN,
                            ConnectMediaServerCommand(
                                serverType = "jellyfin",
                                baseUrl = "http://192.168.10.22:8096",
                                token = "tok-jf-2",
                                slug = "cabin-jf",
                            ),
                        ).shouldBeRight()
                addedJf.slug shouldBe "cabin-jf"
                addedJf.hotReloaded shouldBe true

                // All 4 servers are running concurrently with distinct IDs and accurate metadata
                harness.registry.runtimes shouldHaveSize 4
                val adminStatus = harness.statusService.listAdminServers()
                adminStatus.maxServers shouldBe 10
                adminStatus.activeCount shouldBe 4
                adminStatus.encryptionKeyConfigured shouldBe true
                adminStatus.servers shouldHaveSize 4

                val homeDto = adminStatus.servers.first { it.machineId == "mach-plex-1" }
                homeDto.envManaged shouldBe true
                homeDto.envKey shouldBe "HOME"
                homeDto.credentialSource shouldBe CredentialSource.ENV_OVERRIDE
                homeDto.slug shouldBe "home-plex"
                homeDto.externalUrl shouldBe "https://home-plex.example.com"
                homeDto.pollIntervalSeconds shouldBe 12

                val studioDto = adminStatus.servers.first { it.machineId == "mach-jf-1" }
                studioDto.envManaged shouldBe true
                studioDto.envKey shouldBe "STUDIO"
                studioDto.pollIntervalSeconds shouldBe 25 // global default fallback

                val plex4kDto = adminStatus.servers.first { it.machineId == "mach-plex-2" }
                plex4kDto.envManaged shouldBe false
                plex4kDto.envKey.shouldBeNull()
                plex4kDto.credentialSource shouldBe CredentialSource.STORED_ENCRYPTED
                plex4kDto.pollIntervalSeconds shouldBe 25

                // Strict GitOps: env-managed servers reject PATCH, disconnect, remove, and manual credential overwrite with 409
                val homeId = homeDto.id.shouldNotBeNull()
                val patchErr =
                    harness.managementService
                        .updateServer(
                            TEST_ADMIN,
                            homeId,
                            externalUrl = ExternalUrlUpdate.Set("https://changed.example.com"),
                            slug = SlugUpdate.Unchanged,
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.Conflict>()
                patchErr.message shouldContain "MEDIA_SERVER_HOME_*"

                val discErr =
                    harness.managementService
                        .disconnectServer(TEST_ADMIN, homeId)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.Conflict>()
                discErr.message shouldContain "MEDIA_SERVER_HOME_*"

                val rmErr =
                    harness.managementService
                        .removeServer(TEST_ADMIN, homeId)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.Conflict>()
                rmErr.message shouldContain "MEDIA_SERVER_HOME_*"

                val overwriteErr =
                    harness.onboardingService
                        .connectServer(
                            TEST_ADMIN,
                            ConnectMediaServerCommand(
                                serverType = "plex",
                                baseUrl = "http://192.168.10.11:32400",
                                token = "tok-plex-1",
                            ),
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.Conflict>()
                overwriteErr.message shouldContain "MEDIA_SERVER_HOME_*"

                // Disconnect one stored Plex server independently — sibling Plex & both Jellyfin stay active!
                val plex4kId = plex4kDto.id.shouldNotBeNull()
                harness.managementService.disconnectServer(TEST_ADMIN, plex4kId).shouldBeRight()
                harness.disconnectedIds shouldBe listOf(plex4kId)
                harness.registry.runtimes shouldHaveSize 3
                harness.registry.runtimes.map { it.currentMachineId() } shouldContainExactlyInAnyOrder
                    listOf("mach-plex-1", "mach-jf-1", "mach-jf-2")

                // LiveActiveSessionRepository reads cleanly across dynamic topology changes
                harness.liveActiveSessionRepository.findAll().shouldBeRight() shouldHaveSize 0

                // Simulate HA leader step-down (stop clears dynamic runtimes) and leader re-acquire (re-boot restores all 3 active servers)
                harness.registry.stop()
                harness.registry.runtimes shouldHaveSize 0
                harness.registry.bootConfiguredServers()
                harness.registry.runtimes shouldHaveSize 3
                harness.registry.runtimes.map { it.currentMachineId() } shouldContainExactlyInAnyOrder
                    listOf("mach-plex-1", "mach-jf-1", "mach-jf-2")
            }
        }

        test("enforces MIRU_MAX_MEDIA_SERVERS with 409 Conflict while permitting in-place reconnect of existing server") {
            val nodes =
                listOf(
                    MockMediaNode("192.168.10.11:32400", "plex", "mach-plex-1", "Plex One", "tok-1"),
                    MockMediaNode("192.168.10.12:32400", "plex", "mach-plex-2", "Plex Two", "tok-2"),
                    MockMediaNode("192.168.10.13:32400", "plex", "mach-plex-3", "Plex Three", "tok-3"),
                )
            val cappedConfig =
                MediaServersConfig(
                    websocketEnabled = false,
                    maxServers = 2,
                    servers =
                        listOf(
                            DeclaredMediaServerConfig(
                                key = "ENV1",
                                serverType = "plex",
                                baseUrl = "http://192.168.10.11:32400",
                                token = "tok-1",
                            ),
                        ),
                )

            createMultiInstanceHarness(nodes, cappedConfig).use { harness ->
                harness.registry.bootConfiguredServers()
                harness.registry.runtimes shouldHaveSize 1

                // Slot 2/2 succeeds
                harness.onboardingService
                    .connectServer(
                        TEST_ADMIN,
                        ConnectMediaServerCommand("plex", "http://192.168.10.12:32400", "tok-2"),
                    ).shouldBeRight()
                harness.registry.runtimes shouldHaveSize 2

                // Slot 3/2 fails with 409 Conflict mentioning MIRU_MAX_MEDIA_SERVERS
                val capErr =
                    harness.onboardingService
                        .connectServer(
                            TEST_ADMIN,
                            ConnectMediaServerCommand("plex", "http://192.168.10.13:32400", "tok-3"),
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.Conflict>()
                capErr.message shouldContain "MIRU_MAX_MEDIA_SERVERS"

                // In-place reconnect of already-tracked mach-plex-2 succeeds even at cap!
                val reconnected =
                    harness.onboardingService
                        .connectServer(
                            TEST_ADMIN,
                            ConnectMediaServerCommand("plex", "http://192.168.10.12:32400", "tok-2"),
                        ).shouldBeRight()
                reconnected.machineId shouldBe "mach-plex-2"
                harness.registry.runtimes shouldHaveSize 2
            }
        }

        test("deduplicates declarative env server over stored DB server matching by URL or machineId") {
            val nodes =
                listOf(
                    MockMediaNode("192.168.10.11:32400", "plex", "mach-plex-dup", "Env Plex", "tok-env"),
                )
            val envConfig =
                MediaServersConfig(
                    websocketEnabled = false,
                    servers =
                        listOf(
                            DeclaredMediaServerConfig(
                                key = "PRIMARY",
                                serverType = "plex",
                                baseUrl = "http://192.168.10.11:32400",
                                token = "tok-env",
                            ),
                        ),
                )
            createMultiInstanceHarness(nodes, envConfig).use { harness ->
                // Pre-seed a stored DB row with a different URL but the SAME machineId
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-stored-dup",
                            name = "Old Stored Plex",
                            serverType = "plex",
                            machineId = "mach-plex-dup",
                            baseUrl = "http://192.168.10.99:32400",
                            encryptedToken = "v2:dummy.cipher",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                harness.registry.bootConfiguredServers()
                // Env runtime supersedes stored duplicate when machineId resolves
                harness.registry.runtimes shouldHaveSize 1
                harness.registry.runtimes.single().isEnvConfigured() shouldBe true
                harness.registry.runtimes.single().envKey() shouldBe "PRIMARY"
            }
        }

        test("webhook sources clearServerState cancels pending debounce timers on server disconnect") {
            runTest {
                val emitted = mutableListOf<WebhookEvent>()
                val emitter =
                    WebhookEmitter { event ->
                        emitted += event
                        true
                    }
                val rtSource =
                    RealtimeConnectionWebhookSource(
                        emitter = emitter,
                        scope = backgroundScope,
                        degradedThreshold = 150.milliseconds,
                        clock = { 1_000L },
                    )
                val healthSource =
                    ServerHealthWebhookSource(
                        emitter = emitter,
                        unreachableFailureThreshold = 2,
                    )

                // Emit connected then disconnected (arms 150ms debounce timer), then clearServerState before timer fires
                rtSource.onSignal(
                    RealtimeConnectionSignal(connected = true, timestampMs = 1_000L, serverId = "srv-1", stateLabel = "CONNECTED"),
                )
                rtSource.onSignal(
                    RealtimeConnectionSignal(connected = false, timestampMs = 1_050L, serverId = "srv-1", stateLabel = "RECONNECTING"),
                )
                rtSource.clearServerState("srv-1")

                // Emit 1 failure on healthSource, clearServerState, then emit 1 more -> should NOT reach threshold of 2
                healthSource.onHealthSignal(
                    ReconcileHealthSignal(reachable = false, timestampMs = 1_000L, errorMessage = "err1", serverId = "srv-1"),
                )
                healthSource.clearServerState("srv-1")
                healthSource.onHealthSignal(
                    ReconcileHealthSignal(reachable = false, timestampMs = 1_100L, errorMessage = "err2", serverId = "srv-1"),
                )
                advanceTimeBy(220.milliseconds)
                runCurrent()

                emitted shouldHaveSize 0
            }
        }

        test("declarative explicit slug takes precedence over sibling auto-slug and falls back if already owned in DB") {
            val nodes =
                listOf(
                    MockMediaNode("192.168.10.21:32400", "plex", "mach-backup", "Plex", "tok-backup"),
                    MockMediaNode("192.168.10.22:32400", "plex", "mach-main", "Main Server", "tok-main"),
                    MockMediaNode("192.168.10.23:32400", "plex", "mach-extra", "Extra Server", "tok-extra"),
                )
            val config =
                MediaServersConfig(
                    websocketEnabled = false,
                    servers =
                        listOf(
                            // Alphabetically earlier without _SLUG, upstream name "Plex"
                            DeclaredMediaServerConfig(
                                key = "BACKUP",
                                serverType = "plex",
                                baseUrl = "http://192.168.10.21:32400",
                                token = "tok-backup",
                                name = "Plex",
                            ),
                            // Alphabetically later with explicit _SLUG="plex"
                            DeclaredMediaServerConfig(
                                key = "MAIN",
                                serverType = "plex",
                                baseUrl = "http://192.168.10.22:32400",
                                token = "tok-main",
                                name = "Main Server",
                                slug = "plex",
                            ),
                            // Explicit _SLUG colliding with a pre-existing DB row
                            DeclaredMediaServerConfig(
                                key = "EXTRA",
                                serverType = "plex",
                                baseUrl = "http://192.168.10.23:32400",
                                token = "tok-extra",
                                name = "Extra Server",
                                slug = "taken-slug",
                            ),
                        ),
                )
            createMultiInstanceHarness(nodes, config).use { harness ->
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-preexisting",
                            slug = "taken-slug",
                            name = "Preexisting",
                            serverType = "plex",
                            machineId = "mach-preexisting",
                            baseUrl = "http://192.168.10.99:32400",
                            createdAtMs = 500L,
                            updatedAtMs = 500L,
                        ),
                    ).shouldBeRight()

                harness.registry.bootConfiguredServers()
                harness.registry.runtimes shouldHaveSize 3

                val mainRow = harness.serverRepo.findByMachineId("mach-main").shouldBeRight().shouldNotBeNull()
                val backupRow = harness.serverRepo.findByMachineId("mach-backup").shouldBeRight().shouldNotBeNull()
                val extraRow = harness.serverRepo.findByMachineId("mach-extra").shouldBeRight().shouldNotBeNull()

                mainRow.slug shouldBe "plex"
                backupRow.slug shouldBe "plex-2"
                extraRow.slug shouldBe "extra-server"
            }
        }

        test("removing MEDIA_SERVER_<KEY>_EXTERNAL_URL clears persisted external_url on env-managed restart") {
            val nodes =
                listOf(
                    MockMediaNode("192.168.10.30:32400", "plex", "mach-home", "Home Plex", "tok-home"),
                )
            val configWithoutExternalUrl =
                MediaServersConfig(
                    websocketEnabled = false,
                    servers =
                        listOf(
                            DeclaredMediaServerConfig(
                                key = "HOME",
                                serverType = "plex",
                                baseUrl = "http://192.168.10.30:32400",
                                token = "tok-home",
                                externalUrl = null,
                            ),
                        ),
                )
            createMultiInstanceHarness(nodes, configWithoutExternalUrl).use { harness ->
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-home",
                            slug = "home-plex",
                            name = "Home Plex",
                            serverType = "plex",
                            machineId = "mach-home",
                            baseUrl = "http://192.168.10.30:32400",
                            externalUrl = "https://old-plex.example.com",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                harness.registry.bootConfiguredServers()
                val refreshed = harness.serverRepo.findById("srv-home").shouldBeRight().shouldNotBeNull()
                refreshed.externalUrl shouldBe null
            }
        }

        test("serverIdProvider does not publish cachedServerId before env-managed external_url sync finishes") {
            val nodes =
                listOf(
                    MockMediaNode("192.168.10.31:32400", "plex", "mach-home-sync", "Home Plex", "tok-home"),
                )
            val configWithoutExternalUrl =
                MediaServersConfig(
                    websocketEnabled = false,
                    servers =
                        listOf(
                            DeclaredMediaServerConfig(
                                key = "HOME",
                                serverType = "plex",
                                baseUrl = "http://192.168.10.31:32400",
                                token = "tok-home",
                                externalUrl = null,
                            ),
                        ),
                )
            val enteredExternalUrlUpdate = CompletableDeferred<Unit>()
            val releaseExternalUrlUpdate = CompletableDeferred<Unit>()
            createMultiInstanceHarness(
                nodes = nodes,
                mediaServersConfig = configWithoutExternalUrl,
                serverRepoDecorator = { delegate ->
                    object : MediaServerRepository by delegate {
                        override suspend fun updateExternalUrl(
                            id: String,
                            externalUrl: String?,
                            updatedAtMs: Long,
                        ) = run {
                            enteredExternalUrlUpdate.complete(Unit)
                            releaseExternalUrlUpdate.await()
                            delegate.updateExternalUrl(id, externalUrl, updatedAtMs)
                        }
                    }
                },
            ).use { harness ->
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-home-sync",
                            slug = "home-plex-sync",
                            name = "Home Plex",
                            serverType = "plex",
                            machineId = "mach-home-sync",
                            baseUrl = "http://192.168.10.31:32400",
                            externalUrl = "https://old-plex.example.com",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val bootJob = async { harness.registry.bootConfiguredServers() }
                try {
                    enteredExternalUrlUpdate.await()
                    val runtime = harness.registry.runtimes.single()
                    runtime.cachedServerIdOrNull().shouldBeNull()
                    withTimeoutOrNull(100.milliseconds) { runtime.serverIdProvider() }.shouldBeNull()
                    bootJob.isCompleted shouldBe false
                } finally {
                    releaseExternalUrlUpdate.complete(Unit)
                }

                bootJob.await()
                val refreshed = harness.serverRepo.findById("srv-home-sync").shouldBeRight().shouldNotBeNull()
                refreshed.externalUrl.shouldBeNull()
            }
        }
    })
