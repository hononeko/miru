package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.ServerRuntimeOptions
import app.hononeko.miru.adapter.jellyfin.JellyfinConfig
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider
import app.hononeko.miru.adapter.jellyfin.toRuntimeOptions
import app.hononeko.miru.adapter.plex.PlexConfig
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.plex.toRuntimeOptions
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.silo.SiloMediaServerProvider
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.MediaUserLinkSource
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.auth.mediaServerSecretDecryptor
import app.hononeko.miru.auth.selflink.SelfLinkFlowType
import app.hononeko.miru.auth.selflink.SelfLinkProviderPollOutcome
import app.hononeko.miru.auth.selflink.SelfLinkProviderSession
import app.hononeko.miru.auth.selflink.SelfLinkProviderStartRequest
import app.hononeko.miru.auth.selflink.SelfLinkProviderStartResult
import app.hononeko.miru.auth.selflink.SelfLinkVerificationProvider
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthRateLimiter
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.AuthRateLimitConfig
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.SecurityConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.leadership.MutableLeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.MediaRouteDeps
import app.hononeko.miru.runtime.OperationsRouteDeps
import app.hononeko.miru.runtime.ServerInstanceRuntime
import app.hononeko.miru.service.MediaServerManagementService
import app.hononeko.miru.service.MediaServerStatusService
import app.hononeko.miru.service.SelfLinkAttemptStatus
import app.hononeko.miru.service.SelfServiceMediaLinkService
import app.hononeko.miru.webhook.RecordingWebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong

private data class RouteTestProviderSession(
    override val serverId: String,
    override val serverType: String,
) : SelfLinkProviderSession

private class StubRouteVerificationProvider(
    override val serverType: String,
    override val flowType: SelfLinkFlowType,
    private val verifiedExternalIds: List<String>,
    private val pinProtectedProfilesExcluded: Boolean = false,
    private val verificationUrl: String? = null,
    private val openedFirst: Boolean = false,
    var capabilityWarning: String? = null,
) : SelfLinkVerificationProvider {
    private var pollCount = 0

    override suspend fun checkCapabilityWarning(server: MediaServerRecord): String? = capabilityWarning

    override suspend fun start(request: SelfLinkProviderStartRequest): Either<MiruError, SelfLinkProviderStartResult> =
        Either.Right(
            SelfLinkProviderStartResult(
                session = RouteTestProviderSession(request.server.id, serverType),
                code =
                    when (flowType) {
                        SelfLinkFlowType.QUICK_CONNECT -> "482910"
                        SelfLinkFlowType.SILO_DEVICE_LOGIN -> "SILO-4829"
                        SelfLinkFlowType.PLEX_PIN_OAUTH -> null
                    },
                authUrl = if (flowType == SelfLinkFlowType.PLEX_PIN_OAUTH) "https://app.plex.tv/auth#?code=TEST" else null,
                verificationUrl = verificationUrl,
                pollIntervalSeconds = 2,
            ),
        )

    override suspend fun poll(session: SelfLinkProviderSession): Either<MiruError, SelfLinkProviderPollOutcome> =
        if (openedFirst && pollCount++ == 0) {
            Either.Right(SelfLinkProviderPollOutcome.Pending(opened = true, pollIntervalSeconds = 2))
        } else {
            Either.Right(
                SelfLinkProviderPollOutcome.Verified(
                    externalUserIds = verifiedExternalIds,
                    pinProtectedProfilesExcluded = pinProtectedProfilesExcluded,
                ),
            )
        }
}

private class SelfLinkRoutesHarness(
    val dir: Path,
    val db: DatabaseHandle,
    val serverRepo: ExposedMediaServerRepository,
    val userRepo: ExposedUserRepository,
    val accountRepo: ExposedAuthAccountRepository,
    val authService: AuthService,
    val registry: MediaServerRegistry,
    val statusService: MediaServerStatusService,
    val managementService: MediaServerManagementService,
    val selfLinkService: SelfServiceMediaLinkService,
    val rateLimiter: AuthRateLimiter,
    val webhookEmitter: RecordingWebhookEmitter,
    val appConfig: AppConfig,
    val jfProvider: StubRouteVerificationProvider,
    val nowMs: AtomicLong,
) : AutoCloseable {
    fun setupInto(
        builder: ApplicationTestBuilder,
        leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
        configOverride: AppConfig = appConfig,
    ) {
        builder.application {
            miruModule(
                config = configOverride,
                serverOptions = HttpServerOptions(leadershipState = leadershipState),
                auth = AuthRouteDeps(authService = authService, authRateLimiter = rateLimiter),
                media =
                    MediaRouteDeps(
                        mediaServerRegistry = registry,
                        mediaServerStatusService = statusService,
                        mediaServerManagementService = managementService,
                        selfServiceMediaLinkService = selfLinkService,
                    ),
                operations = OperationsRouteDeps(webhookEmitter = webhookEmitter),
            )
        }
    }

    override fun close() {
        statusService.close()
        Either.catch { runBlocking { registry.stop() } }.fold({}, {})
        db.close()
        dir.toFile().deleteRecursively()
    }
}

@Suppress("LongMethod")
private fun createSelfLinkRoutesHarness(
    authMode: AuthMode = AuthMode.LOCAL,
    loginMaxPerIp: Int = 20,
    loginMaxPerAccount: Int = 10,
): SelfLinkRoutesHarness {
    val dir = Files.createTempDirectory("miru-self-link-routes-")
    val dbPath = dir.resolve("miru.db").toString()
    val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val serverRepo = ExposedMediaServerRepository(db)
    val userRepo = ExposedUserRepository(db)
    val accountRepo = ExposedAuthAccountRepository(db)
    val sessionRepo = ExposedAuthSessionRepository(db)
    val apiKeyRepo = ExposedApiKeyRepository(db)
    val nowMs = AtomicLong(1_700_000_000_000L)

    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 0),
            database = DatabaseConfig.Sqlite(dbPath),
            session = SessionConfig(),
            security = SecurityConfig(encryptionKey = TestCredentials.encryptionKey(seed = "sl-routes")),
            auth =
                AuthConfig(
                    mode = authMode,
                    sessionSecret = TestCredentials.sessionSecret(seed = "sl-routes"),
                    rateLimit =
                        AuthRateLimitConfig(
                            enabled = true,
                            windowSeconds = 60,
                            loginMaxPerIp = loginMaxPerIp,
                            loginMaxFailuresPerAccount = loginMaxPerAccount,
                        ),
                ),
        )
    val authService =
        AuthService(
            accountRepository = accountRepo,
            sessionRepository = sessionRepo,
            apiKeyRepository = apiKeyRepo,
            userRepository = userRepo,
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
            authConfig = appConfig.auth,
            transactionRunner = ExposedTransactionRunner(db),
        )

    val encryptionKey = appConfig.security.encryptionKey!!
    val plexRuntime =
        ServerInstanceRuntime(
            provider = PlexMediaServerProvider(),
            options = PlexConfig(websocketEnabled = false).toRuntimeOptions(),
            databaseHandle = db,
            sessionConfig = appConfig.session,
            mediaServerRepository = serverRepo,
            secretDecryptor = mediaServerSecretDecryptor(encryptionKey),
        )
    val jfRuntime =
        ServerInstanceRuntime(
            provider = JellyfinMediaServerProvider(),
            options = JellyfinConfig(websocketEnabled = false).toRuntimeOptions(),
            databaseHandle = db,
            sessionConfig = appConfig.session,
            mediaServerRepository = serverRepo,
            secretDecryptor = mediaServerSecretDecryptor(encryptionKey),
        )
    val siloRuntime =
        ServerInstanceRuntime(
            provider = SiloMediaServerProvider(),
            options = ServerRuntimeOptions(websocketEnabled = false),
            databaseHandle = db,
            sessionConfig = appConfig.session,
            mediaServerRepository = serverRepo,
            secretDecryptor = mediaServerSecretDecryptor(encryptionKey),
        )
    val registry =
        MediaServerRegistry(
            runtimes = listOf(plexRuntime, jfRuntime, siloRuntime),
            mediaServerRepository = serverRepo,
        )

    runBlocking {
        val encJf =
            CredentialCrypto
                .encrypt(TestCredentials.jellyfinApiKey("sl-r"), encryptionKey, CredentialPurpose.MEDIA_SERVER_TOKEN, "mach-jf")
                .shouldBeRight()
        val encPlex =
            CredentialCrypto
                .encrypt(TestCredentials.plexToken("sl-r"), encryptionKey, CredentialPurpose.MEDIA_SERVER_TOKEN, "mach-plex")
                .shouldBeRight()
        val encSilo =
            CredentialCrypto
                .encrypt(TestCredentials.siloApiKey("sl-r"), encryptionKey, CredentialPurpose.MEDIA_SERVER_TOKEN, "mach-silo")
                .shouldBeRight()
        serverRepo
            .upsert(
                MediaServerRecord(
                    id = "srv-jf",
                    slug = "jellyfin",
                    name = "Studio Jellyfin",
                    serverType = MediaServerProviderCatalog.JELLYFIN,
                    machineId = "mach-jf",
                    baseUrl = "http://jf.local:8096",
                    encryptedToken = encJf,
                    allowSelfLinking = true,
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
        serverRepo
            .upsert(
                MediaServerRecord(
                    id = "srv-plex",
                    slug = "plex",
                    name = "Home Plex",
                    serverType = MediaServerProviderCatalog.PLEX,
                    machineId = "mach-plex",
                    baseUrl = "http://plex.local:32400",
                    encryptedToken = encPlex,
                    allowSelfLinking = false,
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
        serverRepo
            .upsert(
                MediaServerRecord(
                    id = "srv-silo",
                    slug = "silo",
                    name = "Vault Silo",
                    serverType = MediaServerProviderCatalog.SILO,
                    machineId = "mach-silo",
                    baseUrl = "http://silo.local:8080",
                    externalUrl = "https://silo.example.com",
                    encryptedToken = encSilo,
                    allowSelfLinking = false,
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
        jfRuntime.reloadFromStoredCredentials().shouldBeRight()
        plexRuntime.reloadFromStoredCredentials().shouldBeRight()
        siloRuntime.reloadFromStoredCredentials().shouldBeRight()
        serverRepo
            .upsert(
                MediaServerRecord(
                    id = "srv-navidrome",
                    slug = "navidrome",
                    name = "Music Navidrome",
                    serverType = MediaServerProviderCatalog.NAVIDROME,
                    machineId = "mach-navi",
                    baseUrl = "http://navi.local:4533",
                    allowSelfLinking = false,
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
        userRepo
            .upsert(
                UserRecord(
                    id = "u-jf-alice",
                    serverId = "srv-jf",
                    externalUserId = "aabbccdd11223344556677889900aabb",
                    username = "alice_jf",
                    displayName = "Alice JF",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
        userRepo
            .upsert(
                UserRecord(
                    id = "u-plex-alice",
                    serverId = "srv-plex",
                    externalUserId = "5551234",
                    username = "alice_plex",
                    displayName = "Alice Plex",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
        userRepo
            .upsert(
                UserRecord(
                    id = "u-silo-alice",
                    serverId = "srv-silo",
                    externalUserId = "silo-prof-alice",
                    username = "alice_silo",
                    displayName = "Alice Silo",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
        userRepo
            .upsert(
                UserRecord(
                    id = "u-silo-kids",
                    serverId = "srv-silo",
                    externalUserId = "silo-prof-kids",
                    username = "kids_silo",
                    displayName = "Kids Silo",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
    }

    val jfProvider =
        StubRouteVerificationProvider(
            serverType = MediaServerProviderCatalog.JELLYFIN,
            flowType = SelfLinkFlowType.QUICK_CONNECT,
            verifiedExternalIds = listOf("aabbccdd-1122-3344-5566-77889900aabb"),
            capabilityWarning = "Quick Connect is currently disabled on this Jellyfin server.",
        )
    val plexProvider =
        StubRouteVerificationProvider(
            serverType = MediaServerProviderCatalog.PLEX,
            flowType = SelfLinkFlowType.PLEX_PIN_OAUTH,
            verifiedExternalIds = listOf("5551234"),
        )
    val siloProvider =
        StubRouteVerificationProvider(
            serverType = MediaServerProviderCatalog.SILO,
            flowType = SelfLinkFlowType.SILO_DEVICE_LOGIN,
            verifiedExternalIds = listOf("silo-prof-alice", "silo-prof-kids"),
            pinProtectedProfilesExcluded = true,
            verificationUrl = "https://silo.example.com/activate?user_code=SILO-4829",
            openedFirst = true,
        )
    val selfLinkService =
        SelfServiceMediaLinkService(
            mediaServerRepository = serverRepo,
            mediaServerRegistry = registry,
            userRepository = userRepo,
            accountRepository = accountRepo,
            providers = listOf(jfProvider, plexProvider, siloProvider),
            onAccountLinksChanged = { authService.invalidateAccount(it) },
            clock = { nowMs.get() },
        )
    val statusService =
        MediaServerStatusService(
            mediaServerRegistry = registry,
            mediaServerRepository = serverRepo,
            userRepository = userRepo,
        )
    val managementService =
        MediaServerManagementService(
            mediaServerRegistry = registry,
            mediaServerRepository = serverRepo,
            mediaServerStatusService = statusService,
            encryptionKey = appConfig.security.encryptionKey,
            selfLinkCapabilityChecker = selfLinkService::checkCapabilityWarning,
            onSelfLinkingDisabled = selfLinkService::cancelAttemptsForServer,
        )

    return SelfLinkRoutesHarness(
        dir = dir,
        db = db,
        serverRepo = serverRepo,
        userRepo = userRepo,
        accountRepo = accountRepo,
        authService = authService,
        registry = registry,
        statusService = statusService,
        managementService = managementService,
        selfLinkService = selfLinkService,
        rateLimiter = AuthRateLimiter(appConfig.auth.rateLimit, clock = { nowMs.get() }),
        webhookEmitter = RecordingWebhookEmitter(),
        appConfig = appConfig,
        jfProvider = jfProvider,
        nowMs = nowMs,
    )
}

class SelfServiceMediaLinkRoutesTest :
    FunSpec({
        test("viewer completes Jellyfin and Plex self-link flows via HTTP cookie session with linkSource exposure") {
            createSelfLinkRoutesHarness().use { harness ->
                val adminPass = TestCredentials.password(seed = "sl-admin")
                val viewerPass = TestCredentials.password(seed = "sl-viewer")
                val adminLogin =
                    runBlocking {
                        harness.authService.setupInitialAdmin("admin", adminPass).shouldBeRight()
                    }
                val viewerAccount =
                    runBlocking {
                        harness.authService.createAccount("alice", viewerPass, role = MiruRole.USER).shouldBeRight()
                    }
                val viewerLogin =
                    runBlocking {
                        harness.authService.login("alice", viewerPass).shouldBeRight()
                    }
                val viewerApiKey =
                    runBlocking {
                        harness.authService
                            .createApiKey(viewerAccount.account.id, "viewer-key", MiruRole.USER)
                            .shouldBeRight()
                            .rawKey
                    }

                testApplication {
                    harness.setupInto(this)

                    // Admin enables allowSelfLinking on Plex (no warning), rejects Navidrome (400), rejects bad boolean (400)
                    val badType =
                        client.patch("/api/v1/admin/servers/srv-navidrome") {
                            cookie("miru_session", adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"allowSelfLinking":true}""")
                        }
                    badType.status shouldBe HttpStatusCode.BadRequest

                    val badBool =
                        client.patch("/api/v1/admin/servers/srv-plex") {
                            cookie("miru_session", adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"allowSelfLinking":"yes"}""")
                        }
                    badBool.status shouldBe HttpStatusCode.BadRequest

                    val enablePlex =
                        client.patch("/api/v1/admin/servers/srv-plex") {
                            cookie("miru_session", adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"allowSelfLinking":true}""")
                        }
                    enablePlex.status shouldBe HttpStatusCode.OK
                    val plexDto = MiruJson.decodeFromString<AdminServerStatusDto>(enablePlex.bodyAsText())
                    plexDto.allowSelfLinking shouldBe true
                    plexDto.supportsSelfLinking shouldBe true
                    plexDto.selfLinkingWarning shouldBe null

                    // Toggling Jellyfin false -> true returns provider's non-blocking selfLinkingWarning
                    client.patch("/api/v1/admin/servers/srv-jf") {
                        cookie("miru_session", adminLogin.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody("""{"allowSelfLinking":false}""")
                    }.status shouldBe HttpStatusCode.OK
                    val reEnableJf =
                        client.patch("/api/v1/admin/servers/srv-jf") {
                            cookie("miru_session", adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"allowSelfLinking":true}""")
                        }
                    reEnableJf.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<AdminServerStatusDto>(reEnableJf.bodyAsText()).selfLinkingWarning shouldContain
                        "Quick Connect is currently disabled"

                    // API key gets empty options and 403 on start
                    val keyOpts =
                        client.get("/api/v1/auth/me/media-links/options") {
                            header("X-Api-Key", viewerApiKey)
                        }
                    keyOpts.status shouldBe HttpStatusCode.OK
                    keyOpts.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                    MiruJson.decodeFromString<SelfLinkOptionsResponse>(keyOpts.bodyAsText()).servers.shouldBeEmpty()

                    client.post("/api/v1/auth/me/media-links/start") {
                        header("X-Api-Key", viewerApiKey)
                        contentType(ContentType.Application.Json)
                        setBody("""{"serverId":"srv-jf"}""")
                    }.status shouldBe HttpStatusCode.Forbidden

                    // Cookie viewer sees both Jellyfin and Plex options
                    val optsResp =
                        client.get("/api/v1/auth/me/media-links/options") {
                            cookie("miru_session", viewerLogin.signedToken)
                        }
                    optsResp.status shouldBe HttpStatusCode.OK
                    val opts = MiruJson.decodeFromString<SelfLinkOptionsResponse>(optsResp.bodyAsText())
                    opts.selfLinkLocked shouldBe false
                    opts.servers.map { it.serverId }.toSet() shouldBe setOf("srv-jf", "srv-plex")

                    // Jellyfin flow: start -> poll -> confirm (omitted body!)
                    val jfStartResp =
                        client.post("/api/v1/auth/me/media-links/start") {
                            cookie("miru_session", viewerLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"serverId":"jellyfin"}""")
                        }
                    jfStartResp.status shouldBe HttpStatusCode.OK
                    jfStartResp.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                    val jfStart = MiruJson.decodeFromString<StartSelfLinkResponse>(jfStartResp.bodyAsText())
                    jfStart.flowType shouldBe SelfLinkFlowType.QUICK_CONNECT
                    jfStart.code shouldBe "482910"

                    val jfPollResp =
                        client.post("/api/v1/auth/me/media-links/attempts/${jfStart.attemptId}/poll") {
                            cookie("miru_session", viewerLogin.signedToken)
                        }
                    jfPollResp.status shouldBe HttpStatusCode.OK
                    val jfPoll = MiruJson.decodeFromString<PollSelfLinkResponse>(jfPollResp.bodyAsText())
                    jfPoll.status shouldBe SelfLinkAttemptStatus.CONFIRM_REQUIRED
                    jfPoll.candidate.shouldNotBeNull().mediaUserId shouldBe "u-jf-alice"

                    // Non-JSON non-empty confirm body returns 415; invalid JSON returns 400
                    client.post("/api/v1/auth/me/media-links/attempts/${jfStart.attemptId}/confirm") {
                        cookie("miru_session", viewerLogin.signedToken)
                        contentType(ContentType.Text.Plain)
                        setBody("not-json")
                    }.status shouldBe HttpStatusCode.UnsupportedMediaType
                    client.post("/api/v1/auth/me/media-links/attempts/${jfStart.attemptId}/confirm") {
                        cookie("miru_session", viewerLogin.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody("{bad")
                    }.status shouldBe HttpStatusCode.BadRequest

                    // Omitted body confirm succeeds
                    val jfConfirmResp =
                        client.post("/api/v1/auth/me/media-links/attempts/${jfStart.attemptId}/confirm") {
                            cookie("miru_session", viewerLogin.signedToken)
                        }
                    jfConfirmResp.status shouldBe HttpStatusCode.OK
                    val jfConfirm = MiruJson.decodeFromString<ConfirmSelfLinkResponse>(jfConfirmResp.bodyAsText())
                    jfConfirm.status shouldBe SelfLinkAttemptStatus.LINKED
                    jfConfirm.mediaUserId shouldBe "u-jf-alice"
                    jfConfirm.linkSource shouldBe MediaUserLinkSource.SELF_VERIFIED

                    // /api/v1/auth/me reflects SELF_VERIFIED provenance and admin accounts list exposes linkedMediaUserSources
                    val meResp =
                        client.get("/api/v1/auth/me") {
                            cookie("miru_session", viewerLogin.signedToken)
                        }
                    val me = MiruJson.decodeFromString<PrincipalResponse>(meResp.bodyAsText())
                    me.linkedMediaUsers.single().linkSource shouldBe MediaUserLinkSource.SELF_VERIFIED

                    // Admin locks account -> /options shows selfLinkLocked=true, /start returns 403, admin list reflects flag
                    val lockResp =
                        client.patch("/api/v1/admin/accounts/${viewerAccount.account.id}") {
                            cookie("miru_session", adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"selfLinkLocked":true}""")
                        }
                    lockResp.status shouldBe HttpStatusCode.OK
                    val lockedAccount = MiruJson.decodeFromString<AccountResponse>(lockResp.bodyAsText())
                    lockedAccount.selfLinkLocked shouldBe true
                    lockedAccount.linkedMediaUserSources shouldBe mapOf("u-jf-alice" to MediaUserLinkSource.SELF_VERIFIED)

                    val lockedStart =
                        client.post("/api/v1/auth/me/media-links/start") {
                            cookie("miru_session", viewerLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"serverId":"srv-plex"}""")
                        }
                    lockedStart.status shouldBe HttpStatusCode.Forbidden

                    // Unlock and cancel a Plex attempt via DELETE -> 204
                    client.patch("/api/v1/admin/accounts/${viewerAccount.account.id}") {
                        cookie("miru_session", adminLogin.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody("""{"selfLinkLocked":false}""")
                    }.status shouldBe HttpStatusCode.OK

                    val plexStart =
                        MiruJson.decodeFromString<StartSelfLinkResponse>(
                            client.post("/api/v1/auth/me/media-links/start") {
                                cookie("miru_session", viewerLogin.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody("""{"serverId":"srv-plex"}""")
                            }.bodyAsText(),
                        )
                    plexStart.flowType shouldBe SelfLinkFlowType.PLEX_PIN_OAUTH
                    client.delete("/api/v1/auth/me/media-links/attempts/${plexStart.attemptId}") {
                        cookie("miru_session", viewerLogin.signedToken)
                    }.status shouldBe HttpStatusCode.NoContent
                }
            }
        }

        test("enforces rate limits with webhook event, follower 503 guard, and AUTH_MODE=NONE semantics") {
            createSelfLinkRoutesHarness(loginMaxPerIp = 1, loginMaxPerAccount = 10).use { harness ->
                val adminPass = TestCredentials.password(seed = "sl-rl-admin")
                val adminLogin =
                    runBlocking {
                        harness.authService.setupInitialAdmin("admin", adminPass).shouldBeRight()
                    }
                testApplication {
                    harness.setupInto(this)

                    client.post("/api/v1/auth/me/media-links/start") {
                        cookie("miru_session", adminLogin.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody("""{"serverId":"srv-jf"}""")
                    }.status shouldBe HttpStatusCode.OK

                    val blocked =
                        client.post("/api/v1/auth/me/media-links/start") {
                            cookie("miru_session", adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"serverId":"srv-jf"}""")
                        }
                    blocked.status shouldBe HttpStatusCode.TooManyRequests
                    MiruJson.decodeFromString<ProblemDetails>(blocked.bodyAsText()).status shouldBe 429
                    harness.webhookEmitter.events.filterIsInstance<WebhookEvent.AuthRateLimited>().single().endpoint shouldBe
                        "self_link_start"
                }

                // Standby follower returns 503 on mutating self-link endpoints while /options stays 200
                testApplication {
                    harness.setupInto(this, leadershipState = MutableLeadershipState(initialLeader = false))
                    client.get("/api/v1/auth/me/media-links/options") {
                        cookie("miru_session", adminLogin.signedToken)
                    }.status shouldBe HttpStatusCode.OK
                    client.post("/api/v1/auth/me/media-links/start") {
                        cookie("miru_session", adminLogin.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody("""{"serverId":"srv-jf"}""")
                    }.status shouldBe HttpStatusCode.ServiceUnavailable
                }
            }

            // AUTH_MODE=NONE returns empty options and 409 Conflict on start
            createSelfLinkRoutesHarness(authMode = AuthMode.NONE).use { harness ->
                testApplication {
                    harness.setupInto(this)
                    val opts = client.get("/api/v1/auth/me/media-links/options")
                    opts.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<SelfLinkOptionsResponse>(opts.bodyAsText()) shouldBe
                        SelfLinkOptionsResponse(selfLinkLocked = false, servers = emptyList())

                    client.post("/api/v1/auth/me/media-links/start") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"serverId":"srv-jf"}""")
                    }.status shouldBe HttpStatusCode.Conflict
                }
            }
        }

        test("disabling allowSelfLinking cancels active attempts and deactivated media user fails closed on confirm") {
            createSelfLinkRoutesHarness().use { harness ->
                val adminPass = TestCredentials.password(seed = "sl-toctou-admin")
                val viewerPass = TestCredentials.password(seed = "sl-toctou-viewer")
                val adminLogin = runBlocking { harness.authService.setupInitialAdmin("admin", adminPass).shouldBeRight() }
                runBlocking { harness.authService.createAccount("alice", viewerPass, role = MiruRole.USER).shouldBeRight() }
                val viewerLogin = runBlocking { harness.authService.login("alice", viewerPass).shouldBeRight() }

                testApplication {
                    harness.setupInto(this)

                    // Start an attempt on Jellyfin, then admin disables allowSelfLinking -> attempt canceled & 404 on poll
                    val firstStart =
                        MiruJson.decodeFromString<StartSelfLinkResponse>(
                            client.post("/api/v1/auth/me/media-links/start") {
                                cookie("miru_session", viewerLogin.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody("""{"serverId":"srv-jf"}""")
                            }.bodyAsText(),
                        )
                    client.patch("/api/v1/admin/servers/srv-jf") {
                        cookie("miru_session", adminLogin.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody("""{"allowSelfLinking":false}""")
                    }.status shouldBe HttpStatusCode.OK

                    client.post("/api/v1/auth/me/media-links/attempts/${firstStart.attemptId}/poll") {
                        cookie("miru_session", viewerLogin.signedToken)
                    }.status shouldBe HttpStatusCode.NotFound

                    // Re-enable allowSelfLinking, start + poll -> CONFIRM_REQUIRED, deactivate user before confirm -> 409 Conflict
                    client.patch("/api/v1/admin/servers/srv-jf") {
                        cookie("miru_session", adminLogin.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody("""{"allowSelfLinking":true}""")
                    }.status shouldBe HttpStatusCode.OK

                    val secondStart =
                        MiruJson.decodeFromString<StartSelfLinkResponse>(
                            client.post("/api/v1/auth/me/media-links/start") {
                                cookie("miru_session", viewerLogin.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody("""{"serverId":"srv-jf"}""")
                            }.bodyAsText(),
                        )
                    val secondPoll =
                        MiruJson.decodeFromString<PollSelfLinkResponse>(
                            client.post("/api/v1/auth/me/media-links/attempts/${secondStart.attemptId}/poll") {
                                cookie("miru_session", viewerLogin.signedToken)
                            }.bodyAsText(),
                        )
                    secondPoll.status shouldBe SelfLinkAttemptStatus.CONFIRM_REQUIRED

                    runBlocking {
                        val existing = harness.userRepo.findById("u-jf-alice").shouldBeRight().shouldNotBeNull()
                        harness.userRepo.upsert(existing.copy(deactivatedAtMs = 2_000L, updatedAtMs = 2_000L)).shouldBeRight()
                    }

                    val confirmResp =
                        client.post("/api/v1/auth/me/media-links/attempts/${secondStart.attemptId}/confirm") {
                            cookie("miru_session", viewerLogin.signedToken)
                        }
                    confirmResp.status shouldBe HttpStatusCode.Conflict
                    MiruJson.decodeFromString<ProblemDetails>(confirmResp.bodyAsText()).detail shouldContain "no longer active"

                    // Attempt was consumed on failure
                    client.post("/api/v1/auth/me/media-links/attempts/${secondStart.attemptId}/confirm") {
                        cookie("miru_session", viewerLogin.signedToken)
                    }.status shouldBe HttpStatusCode.NotFound
                }
            }
        }

        test("viewer completes Silo device login multi-profile flow with OPENED state and explicit candidate selection") {
            createSelfLinkRoutesHarness().use { harness ->
                val adminPass = TestCredentials.password(seed = "sl-silo-admin")
                val viewerPass = TestCredentials.password(seed = "sl-silo-viewer")
                val adminLogin = runBlocking { harness.authService.setupInitialAdmin("admin", adminPass).shouldBeRight() }
                runBlocking { harness.authService.createAccount("alice", viewerPass, role = MiruRole.USER).shouldBeRight() }
                val viewerLogin = runBlocking { harness.authService.login("alice", viewerPass).shouldBeRight() }

                testApplication {
                    harness.setupInto(this)

                    // Admin enables allowSelfLinking on Silo
                    val enableSilo =
                        client.patch("/api/v1/admin/servers/srv-silo") {
                            cookie("miru_session", adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"allowSelfLinking":true}""")
                        }
                    enableSilo.status shouldBe HttpStatusCode.OK
                    val siloDto = MiruJson.decodeFromString<AdminServerStatusDto>(enableSilo.bodyAsText())
                    siloDto.allowSelfLinking shouldBe true
                    siloDto.supportsSelfLinking shouldBe true

                    // Viewer starts Silo device login flow
                    val startResp =
                        client.post("/api/v1/auth/me/media-links/start") {
                            cookie("miru_session", viewerLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"serverId":"silo"}""")
                        }
                    startResp.status shouldBe HttpStatusCode.OK
                    val started = MiruJson.decodeFromString<StartSelfLinkResponse>(startResp.bodyAsText())
                    started.flowType shouldBe SelfLinkFlowType.SILO_DEVICE_LOGIN
                    started.code shouldBe "SILO-4829"
                    started.verificationUrl shouldBe "https://silo.example.com/activate?user_code=SILO-4829"

                    // First poll returns OPENED
                    val openedPoll =
                        MiruJson.decodeFromString<PollSelfLinkResponse>(
                            client.post("/api/v1/auth/me/media-links/attempts/${started.attemptId}/poll") {
                                cookie("miru_session", viewerLogin.signedToken)
                            }.bodyAsText(),
                        )
                    openedPoll.status shouldBe SelfLinkAttemptStatus.OPENED

                    // Next non-throttled poll returns CONFIRM_REQUIRED with 2 household candidates and pinProtectedProfilesExcluded=true
                    harness.nowMs.addAndGet(3_000L)
                    val verifiedPoll =
                        MiruJson.decodeFromString<PollSelfLinkResponse>(
                            client.post("/api/v1/auth/me/media-links/attempts/${started.attemptId}/poll") {
                                cookie("miru_session", viewerLogin.signedToken)
                            }.bodyAsText(),
                        )
                    verifiedPoll.status shouldBe SelfLinkAttemptStatus.CONFIRM_REQUIRED
                    verifiedPoll.candidate shouldBe null
                    verifiedPoll.candidates.map { it.mediaUserId } shouldBe listOf("u-silo-alice", "u-silo-kids")
                    verifiedPoll.pinProtectedProfilesExcluded shouldBe true

                    // Omitting mediaUserId when multiple candidates exist -> 400; non-allowlisted ID -> 403
                    client.post("/api/v1/auth/me/media-links/attempts/${started.attemptId}/confirm") {
                        cookie("miru_session", viewerLogin.signedToken)
                    }.status shouldBe HttpStatusCode.BadRequest
                    client.post("/api/v1/auth/me/media-links/attempts/${started.attemptId}/confirm") {
                        cookie("miru_session", viewerLogin.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody("""{"mediaUserId":"u-jf-alice"}""")
                    }.status shouldBe HttpStatusCode.Forbidden

                    // Confirming chosen household profile succeeds with SELF_VERIFIED provenance
                    val confirmResp =
                        client.post("/api/v1/auth/me/media-links/attempts/${started.attemptId}/confirm") {
                            cookie("miru_session", viewerLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"mediaUserId":"u-silo-alice"}""")
                        }
                    confirmResp.status shouldBe HttpStatusCode.OK
                    val confirmed = MiruJson.decodeFromString<ConfirmSelfLinkResponse>(confirmResp.bodyAsText())
                    confirmed.status shouldBe SelfLinkAttemptStatus.LINKED
                    confirmed.mediaUserId shouldBe "u-silo-alice"
                    confirmed.linkSource shouldBe MediaUserLinkSource.SELF_VERIFIED
                }
            }
        }
    })
