package app.hononeko.miru.leadership

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.jellyfin.JellyfinQuickConnectClient
import app.hononeko.miru.adapter.plex.PlexOAuthClient
import app.hononeko.miru.cleanupOnStartupFailure
import app.hononeko.miru.service.JellyfinQuickConnectService
import app.hononeko.miru.service.PlexOAuthService
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.service.BoundedPrincipalCache
import app.hononeko.miru.auth.service.CachedAuthEntry
import app.hononeko.miru.auth.service.CachedCredentialKind
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.service.PrincipalCacheLookup
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.config.TautulliImportConfig
import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsCacheKey
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.service.AnalyticsMetric
import app.hononeko.miru.analytics.service.DecisionBreakdown
import app.hononeko.miru.analytics.service.OverviewStats
import app.hononeko.miru.http.ConnectMediaServerRequest
import app.hononeko.miru.http.JellyfinQuickConnectStartRequest
import app.hononeko.miru.http.PlexSelectServerRequest
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.importer.port.CreateTautulliUploadRequest
import app.hononeko.miru.importer.port.CreateTautulliUploadResponse
import app.hononeko.miru.importer.port.RunTautulliImportRequest
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.GuardrailMode
import app.hononeko.miru.persistence.model.GuardrailRuleRecord
import app.hononeko.miru.persistence.model.GuardrailRuleType
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.persistence.repository.CachingGuardrailRuleRepository
import app.hononeko.miru.persistence.repository.CachingMediaServerRepository
import app.hononeko.miru.persistence.repository.CachingWebhookTargetRepository
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedGuardrailRuleRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.exposed.ExposedWebhookTargetRepository
import app.hononeko.miru.runtime.createAnalyticsRuntime
import app.hononeko.miru.runtime.createAuthRuntime
import app.hononeko.miru.runtime.createCoreRuntime
import app.hononeko.miru.runtime.createImportRuntime
import app.hononeko.miru.runtime.createMediaServerInfrastructure
import app.hononeko.miru.runtime.createPersistenceRuntime
import app.hononeko.miru.runtime.createPlatformRuntime
import app.hononeko.miru.session.LiveActiveSessionRepository
import app.hononeko.miru.session.SessionStateEngine
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readLine
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.MediaRouteDeps
import app.hononeko.miru.runtime.OperationsRouteDeps
import app.hononeko.miru.runtime.StreamingRouteDeps

private suspend fun HttpResponse.shouldBeStandby503() {
    status shouldBe HttpStatusCode.ServiceUnavailable
    headers[HttpHeaders.RetryAfter] shouldBe "2"
    contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson
    val problem = MiruJson.decodeFromString<ProblemDetails>(bodyAsText())
    problem.type shouldBe "https://miru.hononeko.app/errors/service-unavailable"
    problem.title shouldBe "Service Unavailable"
    problem.status shouldBe 503
}

class FollowerModeRoutesTest :
    FunSpec({
        val testSessionSecret = "0123456789abcdef0123456789abcdef"

        test("bypasses all 5 per-pod caches when follower and restores caching when promoted") {
            val dir = Files.createTempDirectory("miru-follower-caches-")
            val dbPath = dir.resolve("caches.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val leadership = MutableLeadershipState(initialLeader = false)
                val isCacheActive: () -> Boolean = { leadership.isLeader }

                // 1. BoundedPrincipalCache + AuthService
                val rawAccountRepo = ExposedAuthAccountRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                val rawServerRepo = ExposedMediaServerRepository(handle)
                val now = System.currentTimeMillis()
                rawServerRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            name = "Plex Home",
                            serverType = "plex",
                            machineId = "mach-1",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = now,
                            updatedAtMs = now,
                        ),
                    ).shouldBeRight()
                userRepo
                    .upsert(
                        UserRecord(
                            id = "mu-1",
                            serverId = "srv-1",
                            externalUserId = "ext-1",
                            username = "viewer1",
                            createdAtMs = now,
                            updatedAtMs = now,
                        ),
                    ).shouldBeRight()
                userRepo
                    .upsert(
                        UserRecord(
                            id = "mu-2",
                            serverId = "srv-1",
                            externalUserId = "ext-2",
                            username = "viewer2",
                            createdAtMs = now,
                            updatedAtMs = now,
                        ),
                    ).shouldBeRight()

                val authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = testSessionSecret)
                val authService =
                    AuthService(
                        accountRepository = rawAccountRepo,
                        sessionRepository = ExposedAuthSessionRepository(handle),
                        apiKeyRepository = ExposedApiKeyRepository(handle),
                        userRepository = userRepo,
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = authConfig,
                        principalCacheActive = isCacheActive,
                    )
                authService.setupInitialAdmin("admin", "Very-strong-password-123").shouldBeRight()
                val viewerAccount =
                    authService
                        .createAccount("viewer", "Very-strong-password-123", role = MiruRole.USER, linkedMediaUserIds = setOf("mu-1"))
                        .shouldBeRight()
                val viewerLogin = authService.login("viewer", "Very-strong-password-123").shouldBeRight()

                val standalonePrincipalCache =
                    BoundedPrincipalCache(ttlMs = 60_000L, maxEntries = 10, isCacheActive = isCacheActive)
                standalonePrincipalCache.enabled shouldBe false
                val entry =
                    CachedAuthEntry(
                        kind = CachedCredentialKind.SESSION,
                        credentialHash = "hash-1",
                        credentialId = "sess-1",
                        accountId = viewerAccount.account.id,
                        principal = viewerLogin.principal,
                        credentialExpiresAtMs = now + 60_000L,
                        cachedAtMs = now,
                        cacheExpiresAtMs = now + 60_000L,
                        lastActivityAtMs = now,
                    )
                standalonePrincipalCache.putIfGeneration(entry, standalonePrincipalCache.currentGeneration())
                standalonePrincipalCache.size() shouldBe 0
                standalonePrincipalCache.getAndClaimActivityUpdate(CachedCredentialKind.SESSION, "hash-1", now, 1_000L) shouldBe
                    PrincipalCacheLookup.Miss

                // Authenticate on follower -> direct DB read, no caching; direct DB link change takes effect immediately!
                authService.authenticateCookie(viewerLogin.signedToken).shouldBeRight().linkedMediaUserIds shouldBe setOf("mu-1")
                authService.principalCacheSize() shouldBe 0
                rawAccountRepo.replaceLinkedMediaUserIds(viewerAccount.account.id, setOf("mu-2"), now + 1).shouldBeRight()
                authService.authenticateCookie(viewerLogin.signedToken).shouldBeRight().linkedMediaUserIds shouldBe setOf("mu-2")
                rawAccountRepo
                    .updateAccount(
                        id = viewerAccount.account.id,
                        role = MiruRole.USER.name,
                        disabled = true,
                        updatedAtMs = now + 2,
                    ).shouldBeRight()
                authService.authenticateCookie(viewerLogin.signedToken).shouldBeLeft()

                // 2. StatsResultCache
                val statsCache = StatsResultCache(maxBytes = StatsResultCache.megabytes(1), ttlMs = 60_000L, isCacheActive = isCacheActive)
                val computations = AtomicInteger(0)
                val statsKey =
                    StatsCacheKey(
                        generation = statsCache.currentGeneration(),
                        endpoint = StatsCacheEndpoint.Overview,
                        serverId = null,
                        scopedUserIds = null,
                        viewerId = null,
                        period = "7d",
                        metric = AnalyticsMetric.PLAYS,
                        utcDay = 1L,
                    )
                val computeStats: suspend () -> arrow.core.Either<app.hononeko.miru.domain.error.MiruError, OverviewStats> = {
                    val count = computations.incrementAndGet()
                    arrow.core.Either.Right(
                        OverviewStats(
                            range = "7d",
                            fromMs = null,
                            totalPlays = count.toLong(),
                            totalWatchDurationSec = 0L,
                            activeUsers = 1,
                            playsPerDay = emptyList(),
                            topMovies = emptyList(),
                            topShows = emptyList(),
                            decisionBreakdown =
                                DecisionBreakdown(
                                    directPlay = count.toLong(),
                                    directStream = 0L,
                                    transcode = 0L,
                                    hwTranscode = 0L,
                                    total = count.toLong(),
                                    directPlayPercent = 100.0,
                                    directStreamPercent = 0.0,
                                    transcodePercent = 0.0,
                                    hwTranscodePercent = 0.0,
                                ),
                        ),
                    )
                }
                statsCache.enabled shouldBe false
                statsCache.getOrCompute(statsKey, now, computeStats).shouldBeRight().totalPlays shouldBe 1L
                statsCache.getOrCompute(statsKey, now, computeStats).shouldBeRight().totalPlays shouldBe 2L
                statsCache.entryCount() shouldBe 0

                // 3. CachingMediaServerRepository
                val cachingServers = CachingMediaServerRepository(rawServerRepo, isCacheActive = isCacheActive)
                cachingServers.findById("srv-1").shouldBeRight()?.externalUrl shouldBe null
                rawServerRepo.updateExternalUrl("srv-1", "https://plex.example.com", now + 3).shouldBeRight()
                cachingServers.findById("srv-1").shouldBeRight()?.externalUrl shouldBe "https://plex.example.com"
                cachingServers.findByMachineId("mach-1").shouldBeRight()?.externalUrl shouldBe "https://plex.example.com"

                // 4. CachingWebhookTargetRepository
                val rawTargetRepo = ExposedWebhookTargetRepository(handle)
                val cachingTargets = CachingWebhookTargetRepository(rawTargetRepo, isCacheActive = isCacheActive)
                val target =
                    WebhookTargetRecord(
                        id = "wh-1",
                        name = "Original",
                        url = "https://hooks.example.com/1",
                        enabled = true,
                        subscribedEvents = listOf(WebhookEventType.PLAYBACK_WATCHED),
                        createdAtMs = now,
                        updatedAtMs = now,
                    )
                rawTargetRepo.insert(target).shouldBeRight()
                cachingTargets.findEnabled().shouldBeRight().single().name shouldBe "Original"
                rawTargetRepo.update(target.copy(name = "Updated", updatedAtMs = now + 4)).shouldBeRight()
                cachingTargets.findById("wh-1").shouldBeRight()?.name shouldBe "Updated"
                cachingTargets.findAll().shouldBeRight().single().name shouldBe "Updated"

                // 5. CachingGuardrailRuleRepository
                val rawGuardrailRepo = ExposedGuardrailRuleRepository(handle)
                val cachingGuardrails = CachingGuardrailRuleRepository(rawGuardrailRepo, isCacheActive = isCacheActive)
                val initialRule =
                    GuardrailRuleRecord(
                        ruleType = GuardrailRuleType.TRANSCODE_4K,
                        mode = GuardrailMode.WARN,
                        thresholdInt = null,
                        message = "Initial",
                        updatedAtMs = now,
                        updatedBy = "admin",
                    )
                rawGuardrailRepo.upsert(initialRule).shouldBeRight()
                cachingGuardrails.findByRuleType(GuardrailRuleType.TRANSCODE_4K).shouldBeRight()?.mode shouldBe GuardrailMode.WARN
                rawGuardrailRepo.upsert(initialRule.copy(mode = GuardrailMode.ENFORCE, updatedAtMs = now + 5)).shouldBeRight()
                cachingGuardrails.findByRuleType(GuardrailRuleType.TRANSCODE_4K).shouldBeRight()?.mode shouldBe GuardrailMode.ENFORCE

                // 6. LiveActiveSessionRepository
                val rawSessionRepo = ExposedActiveSessionRepository(handle)
                val emptyEngine =
                    SessionStateEngine(
                        serverIdProvider = { arrow.core.Either.Right("srv-1") },
                        userRepository = userRepo,
                        activeSessionRepository = rawSessionRepo,
                        playbackHistoryRepository = ExposedPlaybackHistoryRepository(handle),
                    )
                val liveSessionRepo =
                    LiveActiveSessionRepository(
                        delegate = rawSessionRepo,
                        engines = listOf(emptyEngine),
                        mediaServerRepository = cachingServers,
                        useLiveEngines = isCacheActive,
                    )
                rawSessionRepo
                    .upsert(
                        ActiveSessionRecord(
                            serverId = "srv-1",
                            sessionKey = "sk-1",
                            sessionId = "sid-1",
                            userId = "mu-1",
                            media = MediaMetadataRecord("rk-1", "movie", "Movie", durationMs = 100_000L),
                            viewOffsetMs = 1_000L,
                            state = "playing",
                            streamTech = StreamTechRecord("direct_play"),
                            player = PlayerRecord("Plex Web"),
                            startedAtMs = now,
                            lastSeenAtMs = now,
                        ),
                    ).shouldBeRight()
                // Follower sees DB row directly
                liveSessionRepo.findAll().shouldBeRight() shouldHaveSize 1

                // Promote to leader -> caches activate cleanly
                leadership.setLeader(true)
                statsCache.enabled shouldBe true
                statsCache.getOrCompute(statsKey, now, computeStats).shouldBeRight().totalPlays shouldBe 3L
                statsCache.getOrCompute(statsKey, now, computeStats).shouldBeRight().totalPlays shouldBe 3L
                statsCache.entryCount() shouldBe 1
                liveSessionRepo.invalidateCache()
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("enforces 401/403 before 503 on follower, rejects leader-only routes with 503 + Retry-After, and unlocks on promotion") {
            val dir = Files.createTempDirectory("miru-follower-routes-")
            val dbPath = dir.resolve("routes.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val leadership = MutableLeadershipState(initialLeader = false)
                val authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = testSessionSecret)
                val appConfig =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 8080),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = authConfig,
                        tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("imports").toString()),
                    )
                val statsCache =
                    StatsResultCache(
                        maxBytes = StatsResultCache.megabytes(1),
                        ttlMs = 60_000L,
                        isCacheActive = { leadership.isLeader },
                    )
                val persistenceRuntime =
                    createPersistenceRuntime(
                        databaseHandle = handle,
                        statsCache = statsCache,
                        isLeader = { leadership.isLeader },
                        singleReplicaCacheActive = { leadership.isLeader },
                    )
                val mediaInfra =
                    createMediaServerInfrastructure(
                        appConfig = appConfig,
                        appVersion = "test",
                        persistenceRuntime = persistenceRuntime,
                        mediaServerHttpEngine = SharedMediaServerHttpEngine(),
                        isCacheActive = { leadership.isLeader },
                    )
                val platformRuntime =
                    createPlatformRuntime(
                        appConfig = appConfig,
                        appVersion = "test",
                        persistenceRuntime = persistenceRuntime,
                        mediaInfrastructure = mediaInfra,
                    )
                val analyticsRuntime =
                    createAnalyticsRuntime(
                        appConfig = appConfig,
                        persistenceRuntime = persistenceRuntime,
                        statsCache = statsCache,
                        adapterResolver = mediaInfra.mediaServerRegistry,
                    )
                val authRuntime =
                    createAuthRuntime(
                        appConfig = appConfig,
                        persistenceRuntime = persistenceRuntime,
                        principalCacheActive = { leadership.isLeader },
                        adapterResolver = mediaInfra.mediaServerRegistry,
                        artworkProxyService = platformRuntime.artworkProxyService,
                        webhookEmitter = platformRuntime.webhookBundle.rail,
                    ).shouldBeRight()
                val authService = authRuntime.authService
                authService.setupInitialAdmin("admin", "Very-strong-password-123").shouldBeRight()
                val adminCookie = authService.login("admin", "Very-strong-password-123").shouldBeRight().signedToken
                authService.createAccount("viewer", "Very-strong-password-123", role = MiruRole.USER).shouldBeRight()
                val userCookie = authService.login("viewer", "Very-strong-password-123").shouldBeRight().signedToken

                val coreRuntime =
                    createCoreRuntime(
                        appConfig = appConfig,
                        appVersion = "test",
                        persistenceRuntime = persistenceRuntime,
                        authRuntime = authRuntime,
                        analyticsRuntime = analyticsRuntime,
                        mediaInfrastructure = mediaInfra,
                        platformRuntime = platformRuntime,
                    )
                val importRuntime =
                    createImportRuntime(
                        appConfig = appConfig,
                        persistenceRuntime = persistenceRuntime,
                        mediaServerHttpEngine = mediaInfra.mediaServerHttpEngine,
                        webhookEmitter = platformRuntime.webhookBundle.rail,
                        onAccountProfileChanged = { authService.invalidateAccount(it) },
                        adapterResolver = mediaInfra.mediaServerRegistry,
                    )
                val bundles =
                    listOf(
                        importRuntime,
                        coreRuntime,
                        authRuntime,
                        analyticsRuntime,
                        platformRuntime,
                        mediaInfra,
                        persistenceRuntime,
                    )
                val mockHttp =
                    HttpClient(
                        MockEngine {
                            respond(
                                content = """{"error":"mock"}""",
                                status = HttpStatusCode.BadGateway,
                                headers = headersOf(HttpHeaders.ContentType, "application/json"),
                            )
                        },
                    )
                val plexOAuthService =
                    PlexOAuthService(
                        oauthClient = PlexOAuthClient({ mockHttp }, "http://plex.mock", "test"),
                        onboarding = coreRuntime.mediaServerOnboardingService,
                    )
                val jfQuickConnectService =
                    JellyfinQuickConnectService(
                        encryptionKey = null,
                        quickConnectClient = JellyfinQuickConnectClient({ mockHttp }, "test"),
                        mediaServerRepository = persistenceRuntime.mediaServerRepository,
                        onboarding = coreRuntime.mediaServerOnboardingService,
                    )

                try {
                testApplication {
                    application {
                        miruModule(
                            config = appConfig,
                            serverOptions = HttpServerOptions(leadershipState = leadership),
                            auth = AuthRouteDeps(authService = authService),
                            media =
                                MediaRouteDeps(
                                    libraryQueryService = coreRuntime.libraryQueryService,
                                    librarySyncTrigger = coreRuntime.syncServices.compositeLibrarySyncTrigger,
                                    plexOAuthService = plexOAuthService,
                                    jellyfinQuickConnectService = jfQuickConnectService,
                                    mediaServerRegistry = mediaInfra.mediaServerRegistry,
                                    mediaServerStatusService = coreRuntime.mediaServerStatusService,
                                    mediaServerManagementService = coreRuntime.mediaServerManagementService,
                                    mediaServerOnboardingService = coreRuntime.mediaServerOnboardingService,
                                ),
                            streaming =
                                StreamingRouteDeps(
                                    streamsAndUsersService = coreRuntime.streamsAndUsersService,
                                    streamControlService = coreRuntime.streamControlService,
                                    sessionEvents = mediaInfra.mediaServerRegistry.sessionEvents,
                                    analyticsServices = analyticsRuntime.services,
                                ),
                            operations =
                                OperationsRouteDeps(
                                    webhookService = coreRuntime.webhookBundle.service,
                                    importRuntime = importRuntime.adminImportRuntime,
                                ),
                        )
                    }
                    startApplication()

                    // 1. Auth checks MUST execute before leaderOnly (401 unauthenticated, 403 USER on ADMIN route)
                    client.get("/api/v1/streams/events").status shouldBe HttpStatusCode.Unauthorized
                    client.post("/api/v1/admin/imports/tautulli/uploads") {
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody(MiruJson.encodeToString(CreateTautulliUploadRequest("t.db")))
                    }.status shouldBe HttpStatusCode.Unauthorized

                    val userAdminChecks =
                        listOf(
                            client.post("/api/v1/libraries/sync") { cookie(SESSION_COOKIE_NAME, userCookie) },
                            client.post("/api/v1/admin/servers/srv-1/disconnect") { cookie(SESSION_COOKIE_NAME, userCookie) },
                            client.post("/api/v1/admin/servers/connect") {
                                cookie(SESSION_COOKIE_NAME, userCookie)
                                header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                                setBody(MiruJson.encodeToString(ConnectMediaServerRequest("plex", "http://plex.local:32400", "tok")))
                            },
                            client.post("/api/v1/streams/s1/terminate") { cookie(SESSION_COOKIE_NAME, userCookie) },
                            client.post("/api/v1/admin/plex/oauth/start") { cookie(SESSION_COOKIE_NAME, userCookie) },
                            client.post("/api/v1/admin/jellyfin/quick-connect") {
                                cookie(SESSION_COOKIE_NAME, userCookie)
                                header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                                setBody(MiruJson.encodeToString(JellyfinQuickConnectStartRequest("http://jf.local:8096")))
                            },
                            client.post("/api/v1/admin/imports/tautulli/uploads") {
                                cookie(SESSION_COOKIE_NAME, userCookie)
                                header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                                setBody(MiruJson.encodeToString(CreateTautulliUploadRequest("t.db")))
                            },
                        )
                    userAdminChecks.forEach { it.status shouldBe HttpStatusCode.Forbidden }

                    // 2. Follower returns 503 + Retry-After + ProblemDetails on ALL 16 leader-only endpoints
                    client.get("/api/v1/streams/events") { cookie(SESSION_COOKIE_NAME, userCookie) }.shouldBeStandby503()
                    client.get("/api/v1/streams/events") { cookie(SESSION_COOKIE_NAME, adminCookie) }.shouldBeStandby503()

                    client.post("/api/v1/admin/imports/tautulli/uploads") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody(MiruJson.encodeToString(CreateTautulliUploadRequest("t.db")))
                    }.shouldBeStandby503()
                    client.put("/api/v1/admin/imports/tautulli/uploads/u1/chunks/0") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        setBody(byteArrayOf(1, 2, 3))
                    }.shouldBeStandby503()
                    client.post("/api/v1/admin/imports/tautulli/uploads/u1/finalize") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                    }.shouldBeStandby503()
                    client.delete("/api/v1/admin/imports/tautulli/uploads/u1") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                    }.shouldBeStandby503()
                    client.post("/api/v1/admin/imports/tautulli/uploads/u1/run") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody(MiruJson.encodeToString(RunTautulliImportRequest()))
                    }.shouldBeStandby503()
                    client.get("/api/v1/admin/imports/tautulli/jobs/j1") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                    }.shouldBeStandby503()

                    client.post("/api/v1/libraries/sync") { cookie(SESSION_COOKIE_NAME, adminCookie) }.shouldBeStandby503()
                    client.post("/api/v1/admin/servers/srv-1/disconnect") { cookie(SESSION_COOKIE_NAME, adminCookie) }.shouldBeStandby503()
                    client.delete("/api/v1/admin/servers/srv-1") { cookie(SESSION_COOKIE_NAME, adminCookie) }.shouldBeStandby503()
                    client.patch("/api/v1/admin/servers/srv-1") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody("""{"name":"Renamed"}""")
                    }.shouldBeStandby503()
                    client.post("/api/v1/admin/servers/connect") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody(MiruJson.encodeToString(ConnectMediaServerRequest("plex", "http://plex.local:32400", "tok")))
                    }.shouldBeStandby503()
                    client.post("/api/v1/streams/s1/terminate") { cookie(SESSION_COOKIE_NAME, adminCookie) }.shouldBeStandby503()

                    client.post("/api/v1/admin/plex/oauth/start") { cookie(SESSION_COOKIE_NAME, adminCookie) }.shouldBeStandby503()
                    client.get("/api/v1/admin/plex/oauth/poll/123") { cookie(SESSION_COOKIE_NAME, adminCookie) }.shouldBeStandby503()
                    client.get("/api/v1/admin/plex/oauth/servers") { cookie(SESSION_COOKIE_NAME, adminCookie) }.shouldBeStandby503()
                    client.post("/api/v1/admin/plex/oauth/select") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody(MiruJson.encodeToString(PlexSelectServerRequest(123L, "m1", "http://plex:32400")))
                    }.shouldBeStandby503()

                    client.post("/api/v1/admin/jellyfin/quick-connect") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody(MiruJson.encodeToString(JellyfinQuickConnectStartRequest("http://jf:8096")))
                    }.shouldBeStandby503()
                    client.get("/api/v1/admin/jellyfin/quick-connect/att-1") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                    }.shouldBeStandby503()
                    client.post("/api/v1/admin/imports/tautulli") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                    }.shouldBeStandby503()

                    // Webhook mutations & test probes return 503 on follower, while reads stay open
                    client.get("/api/v1/admin/webhooks") { cookie(SESSION_COOKIE_NAME, adminCookie) }.status shouldBe HttpStatusCode.OK
                    client.get("/api/v1/admin/webhooks/deliveries") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                    }.status shouldBe HttpStatusCode.OK
                    client.post("/api/v1/admin/webhooks") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody("""{"name":"test","url":"https://hooks.example.com","subscribedEvents":["playback.watched"]}""")
                    }.shouldBeStandby503()
                    client.post("/api/v1/admin/webhooks/test") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody("""{"url":"https://hooks.example.com"}""")
                    }.shouldBeStandby503()
                    client.patch("/api/v1/admin/webhooks/wh-1") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody("""{"name":"renamed"}""")
                    }.shouldBeStandby503()
                    client.delete("/api/v1/admin/webhooks/wh-1") { cookie(SESSION_COOKIE_NAME, adminCookie) }.shouldBeStandby503()
                    client.post("/api/v1/admin/webhooks/wh-1/test") { cookie(SESSION_COOKIE_NAME, adminCookie) }.shouldBeStandby503()

                    // Guardrail updates and user display-name patches return 503 on follower
                    client.put("/api/v1/admin/guardrails/TRANSCODE_4K") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody("""{"mode":"WARN"}""")
                    }.shouldBeStandby503()
                    client.patch("/api/v1/users/u-1") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody("""{"displayName":"Alias"}""")
                    }.shouldBeStandby503()

                    // Auth account, profile, avatar, preferences, password, and API-key mutations return 503 on follower
                    client.patch("/api/v1/auth/me/profile") {
                        cookie(SESSION_COOKIE_NAME, userCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody("""{"displayName":"New Name"}""")
                    }.shouldBeStandby503()
                    client.put("/api/v1/auth/me/avatar") {
                        cookie(SESSION_COOKIE_NAME, userCookie)
                        setBody(byteArrayOf(1, 2, 3))
                    }.shouldBeStandby503()
                    client.delete("/api/v1/auth/me/avatar") { cookie(SESSION_COOKIE_NAME, userCookie) }.shouldBeStandby503()
                    client.put("/api/v1/auth/me/preferences") {
                        cookie(SESSION_COOKIE_NAME, userCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody("""{"theme":"dark"}""")
                    }.shouldBeStandby503()
                    client.post("/api/v1/auth/me/password") {
                        cookie(SESSION_COOKIE_NAME, userCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody("""{"currentPassword":"old","newPassword":"New-strong-password-1"}""")
                    }.shouldBeStandby503()
                    client.post("/api/v1/admin/accounts") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody("""{"username":"bob","password":"Very-strong-password-123","role":"USER"}""")
                    }.shouldBeStandby503()
                    client.patch("/api/v1/admin/accounts/acc-1") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody("""{"disabled":true}""")
                    }.shouldBeStandby503()
                    client.put("/api/v1/admin/accounts/acc-1/avatar") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        setBody(byteArrayOf(1, 2, 3))
                    }.shouldBeStandby503()
                    client.delete("/api/v1/admin/accounts/acc-1/avatar") { cookie(SESSION_COOKIE_NAME, adminCookie) }.shouldBeStandby503()
                    client.delete("/api/v1/admin/accounts/acc-1") { cookie(SESSION_COOKIE_NAME, adminCookie) }.shouldBeStandby503()
                    client.put("/api/v1/admin/accounts/acc-1/media-users") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody("""{"linkedMediaUserIds":[]}""")
                    }.shouldBeStandby503()
                    client.put("/api/v1/admin/accounts/acc-1/media-user-link-mode") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody("""{"mode":"MANUAL"}""")
                    }.shouldBeStandby503()
                    client.post("/api/v1/admin/api-keys") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody("""{"name":"cli","role":"USER"}""")
                    }.shouldBeStandby503()
                    client.post("/api/v1/admin/api-keys/key-1/rotate") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                    }.shouldBeStandby503()
                    client.delete("/api/v1/admin/api-keys/key-1") { cookie(SESSION_COOKIE_NAME, adminCookie) }.shouldBeStandby503()

                    // Follower-safe auth routes (login/logout) still operate on follower without returning 503
                    val followerLogin =
                        client.post("/api/v1/auth/login") {
                            header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                            setBody("""{"username":"viewer","password":"Very-strong-password-123"}""")
                        }
                    followerLogin.status shouldBe HttpStatusCode.OK
                    client.post("/api/v1/auth/logout").status shouldBe HttpStatusCode.NoContent

                    // 3. Non-leader-only endpoints remain open on follower
                    client.get("/healthz").status shouldBe HttpStatusCode.OK
                    client.get("/readyz").status shouldBe HttpStatusCode.OK
                    client.get("/api/v1/servers") { cookie(SESSION_COOKIE_NAME, adminCookie) }.status shouldBe HttpStatusCode.OK
                    client.get("/api/v1/admin/servers") { cookie(SESSION_COOKIE_NAME, adminCookie) }.status shouldBe HttpStatusCode.OK
                    client.get("/api/v1/admin/guardrails") { cookie(SESSION_COOKIE_NAME, adminCookie) }.status shouldBe HttpStatusCode.OK
                    client
                        .get("/api/v1/admin/guardrails/audit") { cookie(SESSION_COOKIE_NAME, adminCookie) }
                        .status shouldBe HttpStatusCode.OK
                    client.get("/api/v1/streams") { cookie(SESSION_COOKIE_NAME, adminCookie) }.status shouldBe HttpStatusCode.OK
                    client.get("/api/v1/stats/overview") { cookie(SESSION_COOKIE_NAME, adminCookie) }.status shouldBe HttpStatusCode.OK

                    // 4. Promote to leader -> every previously-503 route now executes its normal handler
                    leadership.setLeader(true)

                    client.post("/api/v1/admin/imports/tautulli") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                    }.status shouldBe HttpStatusCode.BadRequest

                    client.prepareGet("/api/v1/streams/events") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                    }.execute { sseResp ->
                        sseResp.status shouldBe HttpStatusCode.OK
                        val firstLine = sseResp.bodyAsChannel().readLine()
                        firstLine shouldContain "event: snapshot"
                    }

                    val createUploadResp =
                        client.post("/api/v1/admin/imports/tautulli/uploads") {
                            cookie(SESSION_COOKIE_NAME, adminCookie)
                            header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                            setBody(MiruJson.encodeToString(CreateTautulliUploadRequest("t.db")))
                        }
                    createUploadResp.status shouldBe HttpStatusCode.Created
                    val uploadId = MiruJson.decodeFromString<CreateTautulliUploadResponse>(createUploadResp.bodyAsText()).uploadId

                    client.put("/api/v1/admin/imports/tautulli/uploads/$uploadId/chunks/0") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        setBody(byteArrayOf(1, 2, 3, 4))
                    }.status shouldBe HttpStatusCode.OK

                    client.post("/api/v1/admin/imports/tautulli/uploads/$uploadId/finalize") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                    }.status shouldNotBe HttpStatusCode.ServiceUnavailable

                    client.post("/api/v1/admin/imports/tautulli/uploads/$uploadId/run") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody(MiruJson.encodeToString(RunTautulliImportRequest()))
                    }.status shouldNotBe HttpStatusCode.ServiceUnavailable

                    val deleteTargetResp =
                        client.post("/api/v1/admin/imports/tautulli/uploads") {
                            cookie(SESSION_COOKIE_NAME, adminCookie)
                            header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                            setBody(MiruJson.encodeToString(CreateTautulliUploadRequest("delete-me.db")))
                        }
                    deleteTargetResp.status shouldBe HttpStatusCode.Created
                    val deleteUploadId = MiruJson.decodeFromString<CreateTautulliUploadResponse>(deleteTargetResp.bodyAsText()).uploadId
                    client.delete("/api/v1/admin/imports/tautulli/uploads/$deleteUploadId") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                    }.status shouldBe HttpStatusCode.NoContent

                    client.get("/api/v1/admin/imports/tautulli/jobs/missing-job") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                    }.status shouldBe HttpStatusCode.NotFound

                    val unlocked =
                        listOf(
                            "sync" to client.post("/api/v1/libraries/sync") { cookie(SESSION_COOKIE_NAME, adminCookie) }.status,
                            "disconnect" to
                                client.post("/api/v1/admin/servers/missing/disconnect") {
                                    cookie(SESSION_COOKIE_NAME, adminCookie)
                                }.status,
                            "delete-server" to
                                client.delete("/api/v1/admin/servers/missing") {
                                    cookie(SESSION_COOKIE_NAME, adminCookie)
                                }.status,
                            "patch-server" to
                                client.patch("/api/v1/admin/servers/missing") {
                                    cookie(SESSION_COOKIE_NAME, adminCookie)
                                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                                    setBody("""{"name":"Renamed"}""")
                                }.status,
                            "terminate" to
                                client.post("/api/v1/streams/missing/terminate") {
                                    cookie(SESSION_COOKIE_NAME, adminCookie)
                                }.status,
                            "oauth-start" to
                                client.post("/api/v1/admin/plex/oauth/start") {
                                    cookie(SESSION_COOKIE_NAME, adminCookie)
                                }.status,
                            "oauth-poll" to
                                client.get("/api/v1/admin/plex/oauth/poll/123") {
                                    cookie(SESSION_COOKIE_NAME, adminCookie)
                                }.status,
                            "oauth-servers" to
                                client.get("/api/v1/admin/plex/oauth/servers") {
                                    cookie(SESSION_COOKIE_NAME, adminCookie)
                                }.status,
                            "oauth-select" to
                                client.post("/api/v1/admin/plex/oauth/select") {
                                    cookie(SESSION_COOKIE_NAME, adminCookie)
                                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                                    setBody(MiruJson.encodeToString(PlexSelectServerRequest(123L, "m1", "http://plex:32400")))
                                }.status,
                            "jf-qc-start" to
                                client.post("/api/v1/admin/jellyfin/quick-connect") {
                                    cookie(SESSION_COOKIE_NAME, adminCookie)
                                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                                    setBody(MiruJson.encodeToString(JellyfinQuickConnectStartRequest("http://jf:8096")))
                                }.status,
                            "jf-qc-poll" to
                                client.get("/api/v1/admin/jellyfin/quick-connect/att-1") {
                                    cookie(SESSION_COOKIE_NAME, adminCookie)
                                }.status,
                        )
                    unlocked.forEach { (name, status) ->
                        withClue("route=$name") {
                            status shouldNotBe HttpStatusCode.ServiceUnavailable
                        }
                    }
                }
                } finally {
                    mockHttp.close()
                    cleanupOnStartupFailure(bundles = bundles)
                }
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
