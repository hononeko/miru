package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.runtime.ServerInstanceRuntime
import app.hononeko.miru.runtime.ServerInstanceRuntime
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider
import app.hononeko.miru.adapter.jellyfin.toRuntimeOptions
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.plex.toRuntimeOptions
import app.hononeko.miru.auth.mediaServerSecretDecryptor
import app.hononeko.miru.service.MediaServerStatusService
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.adapter.jellyfin.JellyfinConfig
import app.hononeko.miru.config.MetricsConfig
import app.hononeko.miru.adapter.plex.PlexConfig
import app.hononeko.miru.config.SecurityConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.CachingLibraryExclusionRepository
import app.hononeko.miru.persistence.repository.CachingMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryExclusionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.service.LibraryExclusionService
import app.hononeko.miru.service.MediaServerManagementService
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.MediaRouteDeps

private const val SRV_ENC_KEY = "server-routes-encryption-key-32-chars"
private const val SRV_SESSION_SECRET = "server-routes-session-secret-32-chars"
private const val ENV_PLEX_URL = "http://plex-env-internal:32400"
private const val ENV_PLEX_TOKEN = "plex-env-secret-token"
private const val ENV_JF_URL = "http://jellyfin-env-internal:8096"
private const val ENV_JF_KEY = "jellyfin-env-secret-api-key"

private class ServerRoutesHarness(
    val dir: Path,
    val handle: DatabaseHandle,
    val serverRepo: CachingMediaServerRepository,
    val libraryRepo: ExposedLibraryRepository,
    val exclusionRepo: CachingLibraryExclusionRepository,
    val userRepo: ExposedUserRepository,
    val accountRepo: ExposedAuthAccountRepository,
    val authService: AuthService,
    val plexRuntime: ServerInstanceRuntime,
    val jfRuntime: ServerInstanceRuntime,
    val registry: MediaServerRegistry,
    val statusService: MediaServerStatusService,
    val managementService: MediaServerManagementService,
    val exclusionService: LibraryExclusionService,
    val appConfig: AppConfig,
) : AutoCloseable {
    fun seedAdminAndViewerKeys(): Triple<String, String, String> =
        runBlocking {
            val admin = authService.setupInitialAdmin("admin", "AdminPassword123!").shouldBeRight()
            val viewer = authService.createAccount("viewer", "ViewerPassword123!", role = MiruRole.USER).shouldBeRight()
            val adminKey =
                authService
                    .createApiKey(accountId = admin.principal.accountId, name = "admin-key", role = MiruRole.ADMIN)
                    .shouldBeRight()
                    .rawKey
            val viewerKey =
                authService
                    .createApiKey(accountId = viewer.account.id, name = "viewer-key", role = MiruRole.USER)
                    .shouldBeRight()
                    .rawKey
            Triple(adminKey, viewerKey, viewer.account.id)
        }

    fun setupInto(
        builder: ApplicationTestBuilder,
        leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    ) {
        builder.application {
            miruModule(
                config = appConfig,
                serverOptions = HttpServerOptions(leadershipState = leadershipState),
                auth = AuthRouteDeps(authService = authService),
                media =
                    MediaRouteDeps(
                    mediaServerRegistry = registry,
                    mediaServerStatusService = statusService,
                    mediaServerManagementService = managementService,
                    libraryExclusionService = exclusionService,
                    ),
            )
        }
    }

    override fun close() {
        runCatching { runBlocking { registry.stop() } }.fold(onSuccess = {}, onFailure = {})
        handle.close()
        dir.toFile().deleteRecursively()
    }
}

@Suppress("LongMethod")
private fun createServerRoutesHarness(
    plexConfig: PlexConfig =
        PlexConfig(
            baseUrl = ENV_PLEX_URL,
            token = ENV_PLEX_TOKEN,
            websocketEnabled = false,
        ),
    jfConfig: JellyfinConfig = JellyfinConfig(websocketEnabled = false),
    tautulliCompatEnabled: Boolean = false,
): ServerRoutesHarness {
    val dir = Files.createTempDirectory("miru-server-routes-test-")
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
    val serverRepo = CachingMediaServerRepository(ExposedMediaServerRepository(handle))
    val libraryRepo = ExposedLibraryRepository(handle)
    val exclusionRepo = CachingLibraryExclusionRepository(ExposedLibraryExclusionRepository(handle))
    val userRepo = ExposedUserRepository(handle)
    val accountRepo = ExposedAuthAccountRepository(handle)
    val authService =
        AuthService(
            accountRepository = accountRepo,
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = userRepo,
            passwordHasher = Argon2idPasswordHasher(Argon2Params(iterations = 1, memoryKb = 1024, parallelism = 1)),
            authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = SRV_SESSION_SECRET),
        )
    val plexEngine =
        MockEngine { req ->
            when (req.url.encodedPath) {
                "/" ->
                    respond(
                        """{"MediaContainer":{"machineIdentifier":"plex-env-mid","friendlyName":"Env Plex","version":"1.41"}}""",
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                "/library/sections" ->
                    respond(
                        """{"MediaContainer":{"Directory":[""" +
                            """{"key":"1","title":"Movies","type":"movie"},""" +
                            """{"key":"2","title":"Home Videos","type":"movie"}""" +
                            """]}}""",
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                else ->
                    respond(
                        """{"MediaContainer":{"size":0}}""",
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
            }
        }
    val jfEngine =
        MockEngine { req ->
            when (req.url.encodedPath) {
                "/System/Info" ->
                    respond(
                        """{"Id":"jf-mid-1","ServerName":"Studio Jellyfin","Version":"10.10.3"}""",
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                else ->
                    respond("[]", headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
            }
        }
    val plexRuntime =
        ServerInstanceRuntime(
            provider = PlexMediaServerProvider(httpClientEngineFactory = { plexEngine }, plexTvBaseUrl = "https://plex.tv"),
            options = plexConfig.toRuntimeOptions(),
            databaseHandle = handle,
            sessionConfig = SessionConfig(),
            mediaServerRepository = serverRepo,
            secretDecryptor = mediaServerSecretDecryptor(SRV_ENC_KEY),
        )
    val jfRuntime =
        ServerInstanceRuntime(
            provider = JellyfinMediaServerProvider(httpClientEngineFactory = { jfEngine }),
            options = jfConfig.toRuntimeOptions(),
            databaseHandle = handle,
            sessionConfig = SessionConfig(),
            mediaServerRepository = serverRepo,
            secretDecryptor = mediaServerSecretDecryptor(SRV_ENC_KEY),
        )
    val registry =
        MediaServerRegistry(
            runtimes = listOf(plexRuntime, jfRuntime),
            mediaServerRepository = serverRepo,
        )
    val statusService =
        MediaServerStatusService(
            mediaServerRegistry = registry,
            mediaServerRepository = serverRepo,
            userRepository = userRepo,
            libraryExclusionRepository = exclusionRepo,
            tautulliCompatEnabled = tautulliCompatEnabled,
        )
    val managementService =
        MediaServerManagementService(
            mediaServerRegistry = registry,
            mediaServerRepository = serverRepo,
            mediaServerStatusService = statusService,
            encryptionKey = SRV_ENC_KEY,
            clock = { 1_700_000_005_000L },
        )
    val exclusionService =
        LibraryExclusionService(
            mediaServerRegistry = registry,
            mediaServerRepository = serverRepo,
            libraryRepository = libraryRepo,
            libraryExclusionRepository = exclusionRepo,
            clock = { 1_700_000_005_000L },
        )
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 8080),
            database = DatabaseConfig.Sqlite(":memory:"),
            session = SessionConfig(),
            auth = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = SRV_SESSION_SECRET),
            security = SecurityConfig(encryptionKey = SRV_ENC_KEY),
            metrics = MetricsConfig(enabled = false),
        )
    return ServerRoutesHarness(
        dir = dir,
        handle = handle,
        serverRepo = serverRepo,
        libraryRepo = libraryRepo,
        exclusionRepo = exclusionRepo,
        userRepo = userRepo,
        accountRepo = accountRepo,
        authService = authService,
        plexRuntime = plexRuntime,
        jfRuntime = jfRuntime,
        registry = registry,
        statusService = statusService,
        managementService = managementService,
        exclusionService = exclusionService,
        appConfig = appConfig,
    )
}

class ServerRoutesTest :
    FunSpec({
        test(
            "PATCH /api/v1/admin/servers/{id} enforces ADMIN RBAC, validates externalUrl, " +
                "audits, clears, and supports env-managed servers",
        ) {
            createServerRoutesHarness().use { harness ->
                val (adminKey, viewerKey, _) = harness.seedAdminAndViewerKeys()
                harness.plexRuntime.initialize().shouldBeRight()
                val plexId = harness.plexRuntime.serverIdProvider().shouldBeRight()

                val encryptedJf =
                    CredentialCrypto
                        .encrypt("jf-token-xyz", SRV_ENC_KEY, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "jf-mid-1")
                        .shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-jf-ui",
                            name = "Studio Jellyfin",
                            serverType = "jellyfin",
                            machineId = "jf-mid-1",
                            baseUrl = "http://jellyfin-internal:8096",
                            encryptedToken = encryptedJf,
                            clientIdentifier = "miru-jf",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.jfRuntime.reloadFromStoredCredentials().shouldBeRight()
                harness.jfRuntime.serverIdProvider().shouldBeRight()

                val logAppender = ListAppender<ILoggingEvent>()
                logAppender.start()
                val mgmtLogger = LoggerFactory.getLogger(MediaServerManagementService::class.java) as Logger
                mgmtLogger.addAppender(logAppender)

                try {
                    testApplication {
                        harness.setupInto(this)

                        // 1. Unauthenticated -> 401
                        val unauthResp =
                            client.patch("/api/v1/admin/servers/$plexId") {
                                contentType(ContentType.Application.Json)
                                setBody("""{"externalUrl":"https://plex.example.com"}""")
                            }
                        unauthResp.status shouldBe HttpStatusCode.Unauthorized

                        // 2. Non-admin USER -> 403
                        val forbiddenResp =
                            client.patch("/api/v1/admin/servers/$plexId") {
                                header("X-Api-Key", viewerKey)
                                contentType(ContentType.Application.Json)
                                setBody("""{"externalUrl":"https://plex.example.com"}""")
                            }
                        forbiddenResp.status shouldBe HttpStatusCode.Forbidden

                        // 3. Unknown server ID -> 404
                        val notFoundResp =
                            client.patch("/api/v1/admin/servers/missing-id") {
                                header("X-Api-Key", adminKey)
                                contentType(ContentType.Application.Json)
                                setBody("""{"externalUrl":"https://plex.example.com"}""")
                            }
                        notFoundResp.status shouldBe HttpStatusCode.NotFound

                        // 4. Invalid URL -> 400 with fieldErrors["externalUrl"]
                        val invalidResp =
                            client.patch("/api/v1/admin/servers/srv-jf-ui") {
                                header("X-Api-Key", adminKey)
                                contentType(ContentType.Application.Json)
                                setBody("""{"externalUrl":"ftp://user:pass@jellyfin.example.com?q=1"}""")
                            }
                        invalidResp.status shouldBe HttpStatusCode.BadRequest
                        val problem = MiruJson.decodeFromString<ProblemDetails>(invalidResp.bodyAsText())
                        problem.errors.shouldNotBeNull() shouldContainKey "externalUrl"

                        // 5. Env-managed Plex server rejects PATCH with 409 Conflict (strict GitOps)
                        val envUpdateResp =
                            client.patch("/api/v1/admin/servers/$plexId") {
                                header("X-Api-Key", adminKey)
                                contentType(ContentType.Application.Json)
                                setBody("""{"externalUrl":"  https://app.plex.tv/  "}""")
                            }
                        envUpdateResp.status shouldBe HttpStatusCode.Conflict

                        // 6. UI-configured Jellyfin server accepts reverse-proxy path prefix (normalization strips trailing /)
                        val jfUpdateResp =
                            client.patch("/api/v1/admin/servers/srv-jf-ui") {
                                header("X-Api-Key", adminKey)
                                contentType(ContentType.Application.Json)
                                setBody("""{"externalUrl":"  https://media.example.com/jellyfin/  "}""")
                            }
                        jfUpdateResp.status shouldBe HttpStatusCode.OK
                        val updatedJf = MiruJson.decodeFromString<AdminServerStatusDto>(jfUpdateResp.bodyAsText())
                        updatedJf.externalUrl shouldBe "https://media.example.com/jellyfin"

                        // 7. GET /api/v1/admin/servers shows baseUrl, envManaged, and externalUrl
                        val adminListResp =
                            client.get("/api/v1/admin/servers") {
                                header("X-Api-Key", adminKey)
                            }
                        adminListResp.status shouldBe HttpStatusCode.OK
                        val adminList = MiruJson.decodeFromString<AdminServersResponse>(adminListResp.bodyAsText())
                        adminList.servers.first { it.id == plexId }.envManaged shouldBe true
                        adminList.servers.first { it.id == "srv-jf-ui" }.externalUrl shouldBe "https://media.example.com/jellyfin"

                        // 8. GET /api/v1/servers returns externalUrl without leaking baseUrl or machineId
                        val publicListResp =
                            client.get("/api/v1/servers") {
                                header("X-Api-Key", adminKey)
                            }
                        publicListResp.status shouldBe HttpStatusCode.OK
                        val publicBody = publicListResp.bodyAsText()
                        publicBody shouldNotContain ENV_PLEX_URL
                        publicBody shouldNotContain "jellyfin-internal"
                        publicBody shouldNotContain "plex-env-mid"
                        publicBody shouldNotContain "jf-mid-1"
                        val publicList = MiruJson.decodeFromString<MediaServersResponse>(publicBody)
                        publicList.servers.first { it.id == "srv-jf-ui" }.externalUrl shouldBe "https://media.example.com/jellyfin"

                        // 9. Clearing externalUrl via blank string or null removes it and omits from JSON
                        val clearResp =
                            client.patch("/api/v1/admin/servers/srv-jf-ui") {
                                header("X-Api-Key", adminKey)
                                contentType(ContentType.Application.Json)
                                setBody("""{"externalUrl":"   "}""")
                            }
                        clearResp.status shouldBe HttpStatusCode.OK
                        val clearedJf = MiruJson.decodeFromString<AdminServerStatusDto>(clearResp.bodyAsText())
                        clearedJf.externalUrl.shouldBeNull()

                        val publicAfterClear =
                            client.get("/api/v1/servers") {
                                header("X-Api-Key", adminKey)
                            }
                        val serversJson = MiruJson.parseToJsonElement(publicAfterClear.bodyAsText()).jsonObject["servers"]!!.jsonArray
                        val jfPublicObj = serversJson.first { it.jsonObject["id"]?.jsonPrimitive?.content == "srv-jf-ui" }.jsonObject
                        jfPublicObj.containsKey("externalUrl") shouldBe false
                    }

                    val auditMessages = logAppender.list.map { it.formattedMessage }
                    auditMessages.any {
                        it.contains("action=update_external_url") &&
                            it.contains("serverId=srv-jf-ui") &&
                            it.contains("externalUrl=https://media.example.com/jellyfin")
                    } shouldBe true
                    auditMessages.any {
                        it.contains("action=update_external_url") &&
                            it.contains("serverId=srv-jf-ui") &&
                            it.contains("externalUrl=<cleared>")
                    } shouldBe true
                } finally {
                    mgmtLogger.detachAppender(logAppender)
                }
            }
        }

        test("GET /api/v1/servers scopes externalUrl to linked servers for USER and rejects PATCH on env-managed Jellyfin") {
            val envJfConfig = JellyfinConfig(baseUrl = ENV_JF_URL, apiKey = ENV_JF_KEY, websocketEnabled = false)
            createServerRoutesHarness(
                plexConfig = PlexConfig(websocketEnabled = false),
                jfConfig = envJfConfig,
            ).use { harness ->
                val (adminKey, viewerKey, viewerAccountId) = harness.seedAdminAndViewerKeys()
                harness.jfRuntime.initialize().shouldBeRight()
                val jfId = harness.jfRuntime.serverIdProvider().shouldBeRight()
                // Simulate externalUrl populated declaratively via env config in DB
                harness.serverRepo.updateExternalUrl(jfId, "https://jf.example.com", 1_500L).shouldBeRight()

                val jfUser =
                    UserRecord(
                        id = "u-jf-viewer",
                        serverId = jfId,
                        externalUserId = "ext-1",
                        username = "viewer",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    )
                harness.userRepo.upsert(jfUser).shouldBeRight()
                harness.accountRepo.replaceLinkedMediaUserIds(viewerAccountId, setOf(jfUser.id), 1_000L).shouldBeRight()

                testApplication {
                    harness.setupInto(this)

                    val patchResp =
                        client.patch("/api/v1/admin/servers/$jfId") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"externalUrl":"https://jf.example.com/"}""")
                        }
                    patchResp.status shouldBe HttpStatusCode.Conflict

                    val viewerServersResp =
                        client.get("/api/v1/servers") {
                            header("X-Api-Key", viewerKey)
                        }
                    viewerServersResp.status shouldBe HttpStatusCode.OK
                    viewerServersResp.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                    val viewerBody = viewerServersResp.bodyAsText()
                    viewerBody shouldNotContain ENV_JF_URL
                    val viewerServers = MiruJson.decodeFromString<MediaServersResponse>(viewerBody)
                    viewerServers.servers shouldHaveSize 1
                    viewerServers.servers.single().id shouldBe jfId
                    viewerServers.servers.single().externalUrl shouldBe "https://jf.example.com"

                    val adminServersResp =
                        client.get("/api/v1/admin/servers") {
                            header("X-Api-Key", adminKey)
                        }
                    adminServersResp.status shouldBe HttpStatusCode.OK
                    adminServersResp.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                    val adminServers = MiruJson.decodeFromString<AdminServersResponse>(adminServersResp.bodyAsText())
                    val jfAdmin = adminServers.servers.first { it.id == jfId }
                    jfAdmin.slug shouldBe "studio-jellyfin"
                    viewerServers.servers.single().slug shouldBe "studio-jellyfin"
                }
            }
        }

        test(
            "PATCH /api/v1/admin/servers/{id} updates slug independently or with externalUrl, " +
                "validates format/reserved/conflicts, and notifies status listeners",
        ) {
            createServerRoutesHarness(plexConfig = PlexConfig(websocketEnabled = false)).use { harness ->
                val (adminKey, _, _) = harness.seedAdminAndViewerKeys()
                val encryptedPlex =
                    CredentialCrypto
                        .encrypt("plex-token-slug", SRV_ENC_KEY, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "plex-env-mid")
                        .shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex-slug",
                            name = "Env Plex",
                            serverType = "plex",
                            machineId = "plex-env-mid",
                            baseUrl = ENV_PLEX_URL,
                            encryptedToken = encryptedPlex,
                            clientIdentifier = "miru-plex",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.plexRuntime.reloadFromStoredCredentials().shouldBeRight()
                val plexId = "srv-plex-slug"

                val encryptedJf =
                    CredentialCrypto
                        .encrypt("jf-token-slug", SRV_ENC_KEY, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "jf-mid-slug")
                        .shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-jf-slug",
                            name = "Studio Jellyfin",
                            serverType = "jellyfin",
                            machineId = "jf-mid-slug",
                            baseUrl = "http://jellyfin-internal:8096",
                            externalUrl = "https://jf.example.com",
                            encryptedToken = encryptedJf,
                            clientIdentifier = "miru-jf",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.jfRuntime.reloadFromStoredCredentials().shouldBeRight()

                val statusNotifications = AtomicInteger(0)
                val statusCollector =
                    launch(Dispatchers.Unconfined) {
                        harness.registry.serverStatusChanges.collect { statusNotifications.incrementAndGet() }
                    }

                val logAppender = ListAppender<ILoggingEvent>()
                logAppender.start()
                val mgmtLogger = LoggerFactory.getLogger(MediaServerManagementService::class.java) as Logger
                mgmtLogger.addAppender(logAppender)

                try {
                    testApplication {
                        harness.setupInto(this)

                        // Initial auto-generated slugs exposed on both /api/v1/servers and /api/v1/admin/servers.
                        val initialPublic =
                            MiruJson.decodeFromString<MediaServersResponse>(
                                client.get("/api/v1/servers") { header("X-Api-Key", adminKey) }.bodyAsText(),
                            )
                        initialPublic.servers.first { it.id == plexId }.slug shouldBe "env-plex"
                        initialPublic.servers.first { it.id == "srv-jf-slug" }.slug shouldBe "studio-jellyfin"

                        // 1. Update slug alone: trims/lowercases, keeps externalUrl untouched, emits status notification.
                        val slugOnlyResp =
                            client.patch("/api/v1/admin/servers/srv-jf-slug") {
                                header("X-Api-Key", adminKey)
                                contentType(ContentType.Application.Json)
                                setBody("""{"slug":"  JF-Main-4K  "}""")
                            }
                        slugOnlyResp.status shouldBe HttpStatusCode.OK
                        val slugOnlyDto = MiruJson.decodeFromString<AdminServerStatusDto>(slugOnlyResp.bodyAsText())
                        slugOnlyDto.slug shouldBe "jf-main-4k"
                        slugOnlyDto.externalUrl shouldBe "https://jf.example.com"
                        statusNotifications.get() shouldBe 1

                        // 2. Update externalUrl alone: keeps customized slug untouched.
                        val extOnlyResp =
                            client.patch("/api/v1/admin/servers/srv-jf-slug") {
                                header("X-Api-Key", adminKey)
                                contentType(ContentType.Application.Json)
                                setBody("""{"externalUrl":"https://media.example.com/jf/"}""")
                            }
                        extOnlyResp.status shouldBe HttpStatusCode.OK
                        val extOnlyDto = MiruJson.decodeFromString<AdminServerStatusDto>(extOnlyResp.bodyAsText())
                        extOnlyDto.slug shouldBe "jf-main-4k"
                        extOnlyDto.externalUrl shouldBe "https://media.example.com/jf"

                        // 3. Combined update updates both slug and externalUrl atomically.
                        val combinedResp =
                            client.patch("/api/v1/admin/servers/$plexId") {
                                header("X-Api-Key", adminKey)
                                contentType(ContentType.Application.Json)
                                setBody("""{"slug":"plex-main","externalUrl":"https://app.plex.tv/"}""")
                            }
                        combinedResp.status shouldBe HttpStatusCode.OK
                        val combinedDto = MiruJson.decodeFromString<AdminServerStatusDto>(combinedResp.bodyAsText())
                        combinedDto.slug shouldBe "plex-main"
                        combinedDto.externalUrl shouldBe "https://app.plex.tv"

                        // 4. Idempotent update to server's own current slug succeeds.
                        val sameSlugResp =
                            client.patch("/api/v1/admin/servers/$plexId") {
                                header("X-Api-Key", adminKey)
                                contentType(ContentType.Application.Json)
                                setBody("""{"slug":"plex-main"}""")
                            }
                        sameSlugResp.status shouldBe HttpStatusCode.OK

                        // 5. Empty JSON object is a safe no-op that preserves both fields.
                        val emptyPatchResp =
                            client.patch("/api/v1/admin/servers/$plexId") {
                                header("X-Api-Key", adminKey)
                                contentType(ContentType.Application.Json)
                                setBody("""{}""")
                            }
                        emptyPatchResp.status shouldBe HttpStatusCode.OK
                        val afterEmpty = MiruJson.decodeFromString<AdminServerStatusDto>(emptyPatchResp.bodyAsText())
                        afterEmpty.slug shouldBe "plex-main"
                        afterEmpty.externalUrl shouldBe "https://app.plex.tv"

                        // 6. Invalid format, null, blank, non-string, and reserved slugs return 400 with fieldErrors["slug"].
                        val badSlugPayloads =
                            listOf(
                                """{"slug":null}""",
                                """{"slug":"   "}""",
                                """{"slug":123}""",
                                """{"slug":"-leading-dash"}""",
                                """{"slug":"has space"}""",
                                """{"slug":"admin"}""",
                                """{"slug":"tautulli"}""",
                                """{"slug":"API"}""",
                            )
                        for (payload in badSlugPayloads) {
                            val resp =
                                client.patch("/api/v1/admin/servers/$plexId") {
                                    header("X-Api-Key", adminKey)
                                    contentType(ContentType.Application.Json)
                                    setBody(payload)
                                }
                            resp.status shouldBe HttpStatusCode.BadRequest
                            val problem = MiruJson.decodeFromString<ProblemDetails>(resp.bodyAsText())
                            problem.errors.shouldNotBeNull() shouldContainKey "slug"
                        }

                        // 7. Non-string externalUrl returns 400 with fieldErrors["externalUrl"].
                        val badExtTypeResp =
                            client.patch("/api/v1/admin/servers/$plexId") {
                                header("X-Api-Key", adminKey)
                                contentType(ContentType.Application.Json)
                                setBody("""{"externalUrl":42}""")
                            }
                        badExtTypeResp.status shouldBe HttpStatusCode.BadRequest
                        MiruJson.decodeFromString<ProblemDetails>(badExtTypeResp.bodyAsText()).errors.shouldNotBeNull() shouldContainKey
                            "externalUrl"

                        // 8. Duplicate slug owned by another server returns 409 Conflict.
                        val conflictResp =
                            client.patch("/api/v1/admin/servers/srv-jf-slug") {
                                header("X-Api-Key", adminKey)
                                contentType(ContentType.Application.Json)
                                setBody("""{"slug":"plex-main"}""")
                            }
                        conflictResp.status shouldBe HttpStatusCode.Conflict
                        MiruJson.decodeFromString<ProblemDetails>(conflictResp.bodyAsText()).status shouldBe 409

                        // 9. Updated slugs appear on GET /api/v1/servers and GET /api/v1/admin/servers.
                        val finalPublic =
                            MiruJson.decodeFromString<MediaServersResponse>(
                                client.get("/api/v1/servers") { header("X-Api-Key", adminKey) }.bodyAsText(),
                            )
                        finalPublic.servers.first { it.id == plexId }.slug shouldBe "plex-main"
                        finalPublic.servers.first { it.id == "srv-jf-slug" }.slug shouldBe "jf-main-4k"
                    }

                    val auditMessages = logAppender.list.map { it.formattedMessage }
                    auditMessages.any {
                        it.contains("action=update_slug") &&
                            it.contains("serverId=srv-jf-slug") &&
                            it.contains("previousSlug=studio-jellyfin") &&
                            it.contains("slug=jf-main-4k")
                    } shouldBe true
                    auditMessages.any {
                        it.contains("action=update_server") &&
                            it.contains("serverId=$plexId") &&
                            it.contains("slug=plex-main") &&
                            it.contains("externalUrl=https://app.plex.tv")
                    } shouldBe true
                } finally {
                    statusCollector.cancel()
                    mgmtLogger.detachAppender(logAppender)
                }
            }
        }

        test(
            "PATCH /api/v1/admin/servers/{id} renames UI-managed servers, validates name, " +
                "rejects env-managed servers with 409, and notifies status listeners",
        ) {
            val envPlexConfig = PlexConfig(baseUrl = ENV_PLEX_URL, token = ENV_PLEX_TOKEN, websocketEnabled = false)
            createServerRoutesHarness(plexConfig = envPlexConfig).use { harness ->
                val (adminKey, _, _) = harness.seedAdminAndViewerKeys()
                harness.plexRuntime.initialize().shouldBeRight()
                val envPlexId = harness.plexRuntime.serverIdProvider().shouldBeRight()

                val encryptedJf =
                    CredentialCrypto
                        .encrypt("jf-token-rename", SRV_ENC_KEY, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "jf-mid-rename")
                        .shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-jf-rename",
                            slug = "studio-jellyfin",
                            name = "Studio Jellyfin",
                            serverType = "jellyfin",
                            machineId = "jf-mid-rename",
                            baseUrl = "http://jellyfin-internal:8096",
                            externalUrl = "https://jf.example.com",
                            encryptedToken = encryptedJf,
                            clientIdentifier = "miru-jf",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.jfRuntime.reloadFromStoredCredentials().shouldBeRight()

                val statusNotifications = AtomicInteger(0)
                val statusCollector =
                    launch(Dispatchers.Unconfined) {
                        harness.registry.serverStatusChanges.collect { statusNotifications.incrementAndGet() }
                    }

                val logAppender = ListAppender<ILoggingEvent>()
                logAppender.start()
                val mgmtLogger = LoggerFactory.getLogger(MediaServerManagementService::class.java) as Logger
                mgmtLogger.addAppender(logAppender)

                try {
                    testApplication {
                        harness.setupInto(this)

                        // 1. Standalone rename trims whitespace, preserves slug & externalUrl, and notifies SSE listeners.
                        val renameResp =
                            client.patch("/api/v1/admin/servers/srv-jf-rename") {
                                header("X-Api-Key", adminKey)
                                contentType(ContentType.Application.Json)
                                setBody("""{"name":"  Living Room Jellyfin  "}""")
                            }
                        renameResp.status shouldBe HttpStatusCode.OK
                        val renamedDto = MiruJson.decodeFromString<AdminServerStatusDto>(renameResp.bodyAsText())
                        renamedDto.name shouldBe "Living Room Jellyfin"
                        renamedDto.slug shouldBe "studio-jellyfin"
                        renamedDto.externalUrl shouldBe "https://jf.example.com"
                        statusNotifications.get() shouldBe 1

                        // 2. Updated name appears on both GET /api/v1/servers and GET /api/v1/admin/servers.
                        val publicList =
                            MiruJson.decodeFromString<MediaServersResponse>(
                                client.get("/api/v1/servers") { header("X-Api-Key", adminKey) }.bodyAsText(),
                            )
                        publicList.servers.first { it.id == "srv-jf-rename" }.name shouldBe "Living Room Jellyfin"

                        val adminList =
                            MiruJson.decodeFromString<AdminServersResponse>(
                                client.get("/api/v1/admin/servers") { header("X-Api-Key", adminKey) }.bodyAsText(),
                            )
                        adminList.servers.first { it.id == "srv-jf-rename" }.name shouldBe "Living Room Jellyfin"

                        // 3. Combined update changes name, slug, and externalUrl atomically.
                        val combinedResp =
                            client.patch("/api/v1/admin/servers/srv-jf-rename") {
                                header("X-Api-Key", adminKey)
                                contentType(ContentType.Application.Json)
                                setBody("""{"name":"Cinema Jellyfin","slug":"cinema-jf","externalUrl":"https://cinema.example.com"}""")
                            }
                        combinedResp.status shouldBe HttpStatusCode.OK
                        val combinedDto = MiruJson.decodeFromString<AdminServerStatusDto>(combinedResp.bodyAsText())
                        combinedDto.name shouldBe "Cinema Jellyfin"
                        combinedDto.slug shouldBe "cinema-jf"
                        combinedDto.externalUrl shouldBe "https://cinema.example.com"

                        // 4. Rejects null, blank, non-string, >128 chars, and control chars with 400 + fieldErrors["name"].
                        val tooLongName = "a".repeat(129)
                        val badNamePayloads =
                            listOf(
                                """{"name":null}""",
                                """{"name":""}""",
                                """{"name":"   "}""",
                                """{"name":123}""",
                                """{"name":true}""",
                                """{"name":"$tooLongName"}""",
                                """{"name":"Bad\nName"}""",
                                """{"name":"Bad\u0007Name"}""",
                            )
                        for (payload in badNamePayloads) {
                            val resp =
                                client.patch("/api/v1/admin/servers/srv-jf-rename") {
                                    header("X-Api-Key", adminKey)
                                    contentType(ContentType.Application.Json)
                                    setBody(payload)
                                }
                            resp.status shouldBe HttpStatusCode.BadRequest
                            val problem = MiruJson.decodeFromString<ProblemDetails>(resp.bodyAsText())
                            problem.errors.shouldNotBeNull() shouldContainKey "name"
                        }

                        // 5. Env-managed server rejects rename with 409 Conflict.
                        val envConflict =
                            client.patch("/api/v1/admin/servers/$envPlexId") {
                                header("X-Api-Key", adminKey)
                                contentType(ContentType.Application.Json)
                                setBody("""{"name":"Custom Env Name"}""")
                            }
                        envConflict.status shouldBe HttpStatusCode.Conflict
                    }

                    val auditMessages = logAppender.list.map { it.formattedMessage }
                    auditMessages.any {
                        it.contains("action=update_name") &&
                            it.contains("serverId=srv-jf-rename") &&
                            it.contains("previousName=Studio Jellyfin") &&
                            it.contains("serverName=Living Room Jellyfin")
                    } shouldBe true
                    auditMessages.any {
                        it.contains("action=update_server") &&
                            it.contains("serverId=srv-jf-rename") &&
                            it.contains("previousName=Living Room Jellyfin") &&
                            it.contains("serverName=Cinema Jellyfin")
                    } shouldBe true
                } finally {
                    statusCollector.cancel()
                    mgmtLogger.detachAppender(logAppender)
                }
            }
        }

        test("GET /api/v1/admin/servers exposes tautulliBasePath for Plex servers only when ENABLE_TAUTULLI_COMPAT_API=true") {
            createServerRoutesHarness(
                plexConfig = PlexConfig(websocketEnabled = false),
                tautulliCompatEnabled = true,
            ).use { enabledHarness ->
                val (adminKey, _, _) = enabledHarness.seedAdminAndViewerKeys()
                val encryptedPlex =
                    CredentialCrypto
                        .encrypt("plex-token-t", SRV_ENC_KEY, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "plex-env-mid")
                        .shouldBeRight()
                enabledHarness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex-t",
                            slug = "plex-main",
                            name = "Main Plex",
                            serverType = "plex",
                            machineId = "plex-env-mid",
                            baseUrl = ENV_PLEX_URL,
                            encryptedToken = encryptedPlex,
                            clientIdentifier = "miru-plex",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                enabledHarness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex-disc",
                            slug = "plex-archive",
                            name = "Archive Plex",
                            serverType = "plex",
                            machineId = "plex-archive-mid",
                            baseUrl = "http://plex-archive:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                enabledHarness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-jf-t",
                            slug = "jellyfin-main",
                            name = "Main Jellyfin",
                            serverType = "jellyfin",
                            machineId = "jf-mid-1",
                            baseUrl = "http://jf:8096",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                enabledHarness.plexRuntime.reloadFromStoredCredentials().shouldBeRight()

                testApplication {
                    enabledHarness.setupInto(this)
                    val adminRes =
                        MiruJson.decodeFromString<AdminServersResponse>(
                            client.get("/api/v1/admin/servers") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    adminRes.servers.first { it.id == "srv-plex-t" }.tautulliBasePath shouldBe "/tautulli/plex-main"
                    adminRes.servers.first { it.id == "srv-plex-disc" }.tautulliBasePath shouldBe "/tautulli/plex-archive"
                    adminRes.servers.first { it.id == "srv-jf-t" }.tautulliBasePath.shouldBeNull()

                    val renamed =
                        client.patch("/api/v1/admin/servers/srv-plex-t") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"slug":"cinema-plex"}""")
                        }
                    renamed.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<AdminServerStatusDto>(renamed.bodyAsText()).tautulliBasePath shouldBe
                        "/tautulli/cinema-plex"
                }
            }

            createServerRoutesHarness(
                plexConfig = PlexConfig(websocketEnabled = false),
                tautulliCompatEnabled = false,
            ).use { disabledHarness ->
                val (adminKey, _, _) = disabledHarness.seedAdminAndViewerKeys()
                disabledHarness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex-off",
                            slug = "plex-off",
                            name = "Plex Off",
                            serverType = "plex",
                            machineId = "plex-off-mid",
                            baseUrl = ENV_PLEX_URL,
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                testApplication {
                    disabledHarness.setupInto(this)
                    val adminRes =
                        MiruJson.decodeFromString<AdminServersResponse>(
                            client.get("/api/v1/admin/servers") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    adminRes.servers.first { it.id == "srv-plex-off" }.tautulliBasePath.shouldBeNull()
                }
            }
        }

        test(
            "GET /api/v1/admin/servers/{id}/libraries and PUT /excluded-libraries enforce RBAC, " +
                "leaderOnly, validation, env-managed edits, fallback, and excludedLibraryCount",
        ) {
            createServerRoutesHarness().use { harness ->
                val (adminKey, viewerKey, _) = harness.seedAdminAndViewerKeys()
                harness.plexRuntime.initialize().shouldBeRight()
                val plexId = harness.plexRuntime.serverIdProvider().shouldBeRight()

                // Seed cached library section on env-managed Plex plus an offline disconnected Jellyfin server.
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = plexId,
                            sectionKey = "1",
                            title = "Movies",
                            sectionType = "movie",
                            itemCount = 42,
                            leafCount = 42,
                            totalSizeBytes = 123_456_789L,
                            lastSyncedAtMs = 1_700_000_000_000L,
                            updatedAtMs = 1_700_000_000_000L,
                        ),
                    ).shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-jf-offline",
                            slug = "jf-offline",
                            name = "Offline Jellyfin",
                            serverType = "jellyfin",
                            machineId = "jf-offline-mid",
                            baseUrl = "http://jf-offline:8096",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-jf-offline",
                            sectionKey = "jf-1",
                            title = "Cached Shows",
                            sectionType = "show",
                            itemCount = 5,
                            leafCount = 25,
                            totalSizeBytes = 55_000L,
                            lastSyncedAtMs = 1_700_000_000_000L,
                            updatedAtMs = 1_700_000_000_000L,
                        ),
                    ).shouldBeRight()

                testApplication {
                    harness.setupInto(this)

                    // 1. Auth & RBAC enforcement
                    client.get("/api/v1/admin/servers/$plexId/libraries").status shouldBe HttpStatusCode.Unauthorized
                    client
                        .get("/api/v1/admin/servers/$plexId/libraries") { header("X-Api-Key", viewerKey) }
                        .status shouldBe HttpStatusCode.Forbidden
                    client
                        .put("/api/v1/admin/servers/$plexId/excluded-libraries") {
                            header("X-Api-Key", viewerKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"excludedSectionKeys":["2"]}""")
                        }.status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/admin/servers/unknown-server/libraries") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.NotFound

                    // 2. Live + cached merge on env-managed Plex server
                    val listRes =
                        client.get("/api/v1/admin/servers/$plexId/libraries") { header("X-Api-Key", adminKey) }
                    listRes.status shouldBe HttpStatusCode.OK
                    val listed = MiruJson.decodeFromString<AdminServerLibrariesResponse>(listRes.bodyAsText())
                    listed.liveFetchUnavailable shouldBe false
                    listed.libraries.map { it.sectionKey to it.synced } shouldBe listOf("2" to false, "1" to true)

                    // 3. Offline server falls back gracefully to cached sections with liveFetchUnavailable=true
                    val offlineRes =
                        client.get("/api/v1/admin/servers/srv-jf-offline/libraries") { header("X-Api-Key", adminKey) }
                    offlineRes.status shouldBe HttpStatusCode.OK
                    val offline = MiruJson.decodeFromString<AdminServerLibrariesResponse>(offlineRes.bodyAsText())
                    offline.liveFetchUnavailable shouldBe true
                    offline.libraries.map { it.sectionKey } shouldBe listOf("jf-1")

                    // 4. Validation rejects blank or control-character section keys
                    client
                        .put("/api/v1/admin/servers/$plexId/excluded-libraries") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"excludedSectionKeys":["   "]}""")
                        }.status shouldBe HttpStatusCode.BadRequest

                    // 5. Updating exclusions works on env-managed server and updates excludedLibraryCount
                    val putRes =
                        client.put("/api/v1/admin/servers/$plexId/excluded-libraries") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"excludedSectionKeys":["2"]}""")
                        }
                    putRes.status shouldBe HttpStatusCode.OK
                    val updated = MiruJson.decodeFromString<UpdateExcludedLibrariesResponse>(putRes.bodyAsText())
                    updated.libraries.first { it.sectionKey == "2" }.excluded shouldBe true
                    updated.libraries.first { it.sectionKey == "1" }.excluded shouldBe false

                    val adminServers =
                        MiruJson.decodeFromString<AdminServersResponse>(
                            client.get("/api/v1/admin/servers") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    adminServers.servers.first { it.id == plexId }.excludedLibraryCount shouldBe 1

                    // 6. Re-enabling clears excludedLibraryCount and reports reEnabledSectionKeys
                    val reEnableRes =
                        client.put("/api/v1/admin/servers/$plexId/excluded-libraries") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"excludedSectionKeys":[]}""")
                        }
                    reEnableRes.status shouldBe HttpStatusCode.OK
                    val reEnabled = MiruJson.decodeFromString<UpdateExcludedLibrariesResponse>(reEnableRes.bodyAsText())
                    reEnabled.reEnabledSectionKeys shouldBe listOf("2")
                }

                // 7. Follower pod rejects PUT /excluded-libraries with 503 leaderOnly
                val followerState =
                    object : LeadershipState {
                        override val isLeader: Boolean = false
                        override val state: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
                    }
                testApplication {
                    harness.setupInto(this, leadershipState = followerState)
                    val followerRes =
                        client.put("/api/v1/admin/servers/$plexId/excluded-libraries") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"excludedSectionKeys":["2"]}""")
                        }
                    followerRes.status shouldBe HttpStatusCode.ServiceUnavailable
                }
            }
        }
    })
