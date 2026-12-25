package app.hononeko.miru.auth

import app.hononeko.miru.MiruJson
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.IntegrationsConfig
import app.hononeko.miru.config.MetricsConfig
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.config.OidcConfig
import app.hononeko.miru.config.SeerrIntegrationConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.config.TautulliCompatConfig
import app.hononeko.miru.createAnalyticsServices
import app.hononeko.miru.createCoreServiceWiring
import app.hononeko.miru.createMediaServerManagementService
import app.hononeko.miru.createMetricsRuntime
import app.hononeko.miru.createTautulliImporterService
import app.hononeko.miru.http.ActivateUnclaimedProfileRequest
import app.hononeko.miru.http.ChangePasswordRequest
import app.hononeko.miru.http.CreateAccountRequest
import app.hononeko.miru.http.LoginRequest
import app.hononeko.miru.http.RouteLeadershipPolicy
import app.hononeko.miru.http.SetupAdminRequest
import app.hononeko.miru.http.followerSafe
import app.hononeko.miru.http.leaderOnly
import app.hononeko.miru.http.openApiRoutes
import app.hononeko.miru.http.respondError
import app.hononeko.miru.http.shouldBeProblem
import app.hononeko.miru.http.systemUpdateRoutes
import app.hononeko.miru.initOidcServices
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.persistence.repository.CachingMediaServerRepository
import app.hononeko.miru.service.http.ReleaseCheckService
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.sse.sse
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.nio.file.Path
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.http.auth.AuditedApiRoute
import app.hononeko.miru.http.auth.AuditedMutatingApiRoute
import app.hononeko.miru.http.auth.AuthAccess
import app.hononeko.miru.http.auth.AuthCapability
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.service.EmailMediaUserLinker
import app.hononeko.miru.http.auth.RouteAuthPolicy
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.http.auth.inspectApiRouteAuthPolicies
import app.hononeko.miru.http.auth.inspectApiRouteLeadershipPolicies
import app.hononeko.miru.http.auth.installMiruAuth
import app.hononeko.miru.http.auth.installMiruAuthForTests
import app.hononeko.miru.http.auth.miruPrincipalOrNull
import app.hononeko.miru.http.auth.publicApi
import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireApiKey
import app.hononeko.miru.http.auth.requireAuth
import app.hononeko.miru.http.auth.requireFeatureFlag
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.http.auth.verifyApiRouteAuthPolicies
import app.hononeko.miru.http.auth.verifyApiRouteLeadershipPolicies
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.MediaRouteDeps
import app.hononeko.miru.runtime.OperationsRouteDeps
import app.hononeko.miru.runtime.StreamingRouteDeps

private const val TEST_SESSION_SECRET = "route-auth-policy-test-secret-32-chars!!"

private class PolicyTestHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val authService: AuthService,
    val appConfig: AppConfig,
) : AutoCloseable {
    override fun close() {
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createPolicyHarness(
    mode: AuthMode = AuthMode.LOCAL,
    allowLocalLogin: Boolean = mode == AuthMode.LOCAL,
    oidcEnabled: Boolean = mode == AuthMode.OIDC,
    tautulliCompatEnabled: Boolean = false,
): PolicyTestHarness {
    val dir = Files.createTempDirectory("miru-route-policy-test-")
    val dbPath = dir.resolve("miru.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val authConfig =
        AuthConfig(
            mode = mode,
            sessionSecret = if (mode == AuthMode.NONE) "" else TEST_SESSION_SECRET,
            allowLocalLogin = allowLocalLogin,
            oidc =
                OidcConfig(
                    enabled = oidcEnabled,
                    issuerUrl = if (oidcEnabled) "https://idp.miru.test" else "",
                    clientId = if (oidcEnabled) "miru-client" else "",
                    clientSecret = if (oidcEnabled) "miru-secret" else "",
                    redirectUri = if (oidcEnabled) "https://miru.local/api/v1/auth/oidc/callback" else "",
                    adminGroups = if (oidcEnabled) setOf("admins") else emptySet(),
                ),
        )
    val authService =
        AuthService(
            accountRepository = ExposedAuthAccountRepository(handle),
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = ExposedUserRepository(handle),
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
            authConfig = authConfig,
            preferencesRepository = ExposedUserPreferencesRepository(handle),
        )
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 8080),
            database = DatabaseConfig.Sqlite(dbPath),
            session = SessionConfig(),
            auth = authConfig,
            tautulliCompat = TautulliCompatConfig(enabled = tautulliCompatEnabled),
        )
    return PolicyTestHarness(dir, handle, authService, appConfig)
}

class RouteAuthPolicyTest :
    FunSpec({
        test("full miruModule passes fail-closed route-tree policy audit with all routes and SSE mounted") {
            val dir = Files.createTempDirectory("miru-full-audit-test-")
            val staticDir = Files.createDirectory(dir.resolve("static"))
            Files.writeString(staticDir.resolve("index.html"), "<!doctype html><html><body>Miru</body></html>")
            val dbPath = dir.resolve("miru.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val authConfig =
                    AuthConfig(
                        mode = AuthMode.LOCAL,
                        sessionSecret = TEST_SESSION_SECRET,
                        allowLocalLogin = true,
                        oidc =
                            OidcConfig(
                                enabled = true,
                                issuerUrl = "https://idp.miru.test",
                                clientId = "miru-client",
                                clientSecret = "miru-secret",
                                redirectUri = "https://miru.local/api/v1/auth/oidc/callback",
                                adminGroups = setOf("admins"),
                            ),
                    )
                val appConfig =
                    AppConfig(
                        server = ServerConfig(host = "127.0.0.1", port = 8080, staticWebDir = staticDir.toString()),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = authConfig,
                        tautulliCompat = TautulliCompatConfig(enabled = true),
                        metrics = MetricsConfig(enabled = true, host = "127.0.0.1", port = 8080),
                    )
                val statsCache = StatsResultCache(maxBytes = StatsResultCache.megabytes(1), ttlMs = 60_000L)
                val serverRepo = CachingMediaServerRepository(ExposedMediaServerRepository(handle))
                val userRepo = ExposedUserRepository(handle)
                val historyRepo = ExposedPlaybackHistoryRepository(handle)
                val accountRepo = ExposedAuthAccountRepository(handle)
                val sessionRepo = ExposedAuthSessionRepository(handle)
                val prefsRepo = ExposedUserPreferencesRepository(handle)
                val emailLinker = EmailMediaUserLinker(accountRepo, userRepo, authConfig)
                val authService =
                    AuthService(
                        accountRepository = accountRepo,
                        sessionRepository = sessionRepo,
                        apiKeyRepository = ExposedApiKeyRepository(handle),
                        userRepository = userRepo,
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = authConfig,
                        preferencesRepository = prefsRepo,
                        emailLinker = emailLinker,
                    )
                val wiring =
                    createCoreServiceWiring(
                        appConfig = appConfig,
                        appVersion = "test",
                        databaseHandle = handle,
                        mediaServerRepository = serverRepo,
                        userRepository = userRepo,
                        playbackHistoryRepository = historyRepo,
                        sessionRepository = sessionRepo,
                        emailLinker = emailLinker,
                        accountRepository = accountRepo,
                    )
                val (oidcClient, oidcAuthService) =
                    initOidcServices(appConfig, authService, accountRepo, emailLinker, wiring.webhookBundle.rail)
                val importerService = createTautulliImporterService(serverRepo, userRepo, historyRepo, appConfig, accountRepo) {}
                val analyticsServices =
                    createAnalyticsServices(
                        playbackHistoryRepository = historyRepo,
                        userRepository = userRepo,
                        mediaServerRepository = serverRepo,
                        accountRepository = accountRepo,
                        statsCache = statsCache,
                        libraryRepository = wiring.libraryRepository,
                        userPreferencesRepository = prefsRepo,
                    )
                val metricsRuntime =
                    createMetricsRuntime(
                        appConfig = appConfig,
                        libraryRepository = wiring.libraryRepository,
                        mediaServerRepository = serverRepo,
                        mediaServerRegistry = wiring.mediaServerRegistry,
                    )
                val serverManagement =
                    createMediaServerManagementService(appConfig, wiring, serverRepo, metricsRuntime, authService)

                try {
                    lateinit var audited: List<AuditedApiRoute>
                    lateinit var auditedLeadership: List<AuditedMutatingApiRoute>
                    testApplication {
                        application {
                            miruModule(
                                config = appConfig,
                                serverOptions = HttpServerOptions(appVersion = "test"),
                                auth =
                                    AuthRouteDeps(
                                    authService = authService,
                                    oidcAuthService = oidcAuthService,
                                    ),
                                media =
                                    MediaRouteDeps(
                                    artworkProxyService = wiring.artworkProxyService,
                                    libraryQueryService = wiring.libraryQueryService,
                                    librarySyncTrigger = wiring.syncServices.compositeLibrarySyncTrigger,
                                    mediaDetailsService = wiring.mediaDetailsService,
                                    plexOAuthService = wiring.plexOAuthService,
                                    jellyfinQuickConnectService = wiring.jellyfinQuickConnectService,
                                    mediaServerRegistry = wiring.mediaServerRegistry,
                                    mediaServerStatusService = wiring.mediaServerStatusService,
                                    mediaServerManagementService = serverManagement,
                                    mediaServerOnboardingService = wiring.mediaServerOnboardingService,
                                    ),
                                streaming =
                                    StreamingRouteDeps(
                                    streamsAndUsersService = wiring.streamsAndUsersService,
                                    streamControlService = wiring.streamControlService,
                                    sessionEvents = wiring.mediaServerRegistry.sessionEvents,
                                    analyticsServices = analyticsServices,
                                    tautulliCompatService = wiring.tautulliCompatService,
                                    ),
                                operations =
                                    OperationsRouteDeps(
                                    webhookService = wiring.webhookBundle.service,
                                    tautulliImporterService = importerService,
                                    metricsService = metricsRuntime?.service,
                                    releaseCheckService = wiring.releaseCheckService,
                                    scheduledJobService = wiring.syncServices.scheduledJobService,
                                    ),
                            )
                            audited = verifyApiRouteAuthPolicies(this)
                            auditedLeadership = verifyApiRouteLeadershipPolicies(this)
                        }
                        startApplication()
                    }

                    audited.shouldNotBeEmpty()
                    auditedLeadership.shouldNotBeEmpty()
                    val leadershipByKey = auditedLeadership.associateBy { "${it.method} ${it.path}" }
                    leadershipByKey["POST /api/v1/auth/login"]?.policy shouldBe RouteLeadershipPolicy.FOLLOWER_SAFE
                    leadershipByKey["POST /api/v1/auth/logout"]?.policy shouldBe RouteLeadershipPolicy.FOLLOWER_SAFE
                    leadershipByKey["POST /api/v1/auth/oidc/logout"]?.policy shouldBe RouteLeadershipPolicy.FOLLOWER_SAFE
                    leadershipByKey["POST /api/v1/admin/webhooks"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["POST /api/v1/admin/webhooks/test"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["PATCH /api/v1/admin/webhooks/{id}"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["DELETE /api/v1/admin/webhooks/{id}"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["POST /api/v1/admin/webhooks/{id}/test"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["PUT /api/v1/admin/guardrails/{ruleType}"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["PATCH /api/v1/users/{id}"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["PATCH /api/v1/auth/me/profile"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["PUT /api/v1/auth/me/avatar"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["DELETE /api/v1/auth/me/avatar"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["PUT /api/v1/auth/me/preferences"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["POST /api/v1/auth/me/password"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["POST /api/v1/admin/accounts"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["PATCH /api/v1/admin/accounts/{id}"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["PUT /api/v1/admin/accounts/{id}/avatar"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["DELETE /api/v1/admin/accounts/{id}/avatar"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["DELETE /api/v1/admin/accounts/{id}"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["PUT /api/v1/admin/accounts/{id}/media-users"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["PUT /api/v1/admin/accounts/{id}/media-user-link-mode"]?.policy shouldBe
                        RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["POST /api/v1/admin/api-keys"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["POST /api/v1/admin/api-keys/{id}/rotate"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    leadershipByKey["DELETE /api/v1/admin/api-keys/{id}"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    val byKey = audited.associateBy { "${it.method} ${it.path}" }

                    // Public routes (no capabilities)
                    byKey["GET /api/v1/openapi.yaml"]?.policy shouldBe RouteAuthPolicy(AuthAccess.PUBLIC)
                    byKey["GET /api/v1/auth/providers"]?.policy shouldBe RouteAuthPolicy(AuthAccess.PUBLIC)
                    byKey["POST /api/v1/auth/logout"]?.policy shouldBe RouteAuthPolicy(AuthAccess.PUBLIC)

                    // Capability-gated public routes
                    byKey["POST /api/v1/auth/setup"]?.policy shouldBe
                        RouteAuthPolicy(AuthAccess.PUBLIC, setOf(AuthCapability.LOCAL_LOGIN))
                    byKey["POST /api/v1/auth/login"]?.policy shouldBe
                        RouteAuthPolicy(AuthAccess.PUBLIC, setOf(AuthCapability.LOCAL_LOGIN))
                    byKey["GET /api/v1/auth/oidc/login"]?.policy shouldBe
                        RouteAuthPolicy(AuthAccess.PUBLIC, setOf(AuthCapability.OIDC))
                    byKey["GET /api/v1/auth/oidc/callback"]?.policy shouldBe
                        RouteAuthPolicy(AuthAccess.PUBLIC, setOf(AuthCapability.OIDC))
                    byKey["POST /api/v1/auth/oidc/logout"]?.policy shouldBe
                        RouteAuthPolicy(AuthAccess.PUBLIC, setOf(AuthCapability.OIDC))

                    // Authenticated routes (including SSE and LOCAL_LOGIN-gated password route)
                    byKey["GET /api/v1/system/capabilities"]?.policy shouldBe RouteAuthPolicy(AuthAccess.AUTHENTICATED)
                    byKey["GET /api/v1/auth/me"]?.policy shouldBe RouteAuthPolicy(AuthAccess.AUTHENTICATED)
                    byKey["POST /api/v1/auth/me/password"]?.policy shouldBe
                        RouteAuthPolicy(AuthAccess.AUTHENTICATED, setOf(AuthCapability.LOCAL_LOGIN))
                    byKey["GET /api/v1/streams"]?.policy shouldBe RouteAuthPolicy(AuthAccess.AUTHENTICATED)
                    byKey["GET /api/v1/streams/events"]?.policy shouldBe RouteAuthPolicy(AuthAccess.AUTHENTICATED)
                    byKey["GET /api/v1/servers"]?.policy shouldBe RouteAuthPolicy(AuthAccess.AUTHENTICATED)
                    byKey["GET /api/v1/history"]?.policy shouldBe RouteAuthPolicy(AuthAccess.AUTHENTICATED)
                    byKey["GET /api/v1/libraries"]?.policy shouldBe RouteAuthPolicy(AuthAccess.AUTHENTICATED)
                    byKey["GET /api/v1/media/{ratingKey}"]?.policy shouldBe RouteAuthPolicy(AuthAccess.AUTHENTICATED)
                    byKey["GET /api/v1/media/{ratingKey}/thumb"]?.policy shouldBe RouteAuthPolicy(AuthAccess.AUTHENTICATED)

                    // Admin routes (including LOCAL_LOGIN-gated account creation & activation)
                    byKey["GET /api/v1/admin/accounts"]?.policy shouldBe RouteAuthPolicy(AuthAccess.ADMIN)
                    byKey["POST /api/v1/admin/accounts"]?.policy shouldBe
                        RouteAuthPolicy(AuthAccess.ADMIN, setOf(AuthCapability.LOCAL_LOGIN))
                    byKey["POST /api/v1/admin/accounts/{id}/activate"]?.policy shouldBe
                        RouteAuthPolicy(AuthAccess.ADMIN, setOf(AuthCapability.LOCAL_LOGIN))
                    byKey["POST /api/v1/admin/accounts/unclaimed"]?.policy shouldBe RouteAuthPolicy(AuthAccess.ADMIN)
                    byKey["GET /api/v1/admin/system/update"]?.policy shouldBe RouteAuthPolicy(AuthAccess.ADMIN)
                    byKey["GET /api/v1/admin/jobs"]?.policy shouldBe RouteAuthPolicy(AuthAccess.ADMIN)
                    byKey["GET /api/v1/admin/webhooks"]?.policy shouldBe RouteAuthPolicy(AuthAccess.ADMIN)
                    byKey["POST /api/v1/admin/servers/connect"]?.policy shouldBe RouteAuthPolicy(AuthAccess.ADMIN)
                    byKey["POST /api/v1/streams/{sessionId}/terminate"]?.policy shouldBe RouteAuthPolicy(AuthAccess.ADMIN)
                    byKey["POST /api/v1/libraries/sync"]?.policy shouldBe RouteAuthPolicy(AuthAccess.ADMIN)
                    byKey["POST /api/v1/admin/imports/tautulli/uploads"]?.policy shouldBe RouteAuthPolicy(AuthAccess.ADMIN)
                    byKey["GET /api/v1/admin/integrations/seerr"]?.policy shouldBe
                        RouteAuthPolicy(AuthAccess.ADMIN, features = setOf(MiruFeature.SEERR_INTEGRATION))
                    byKey["PUT /api/v1/admin/integrations/seerr"]?.policy shouldBe
                        RouteAuthPolicy(AuthAccess.ADMIN, features = setOf(MiruFeature.SEERR_INTEGRATION))
                    byKey["DELETE /api/v1/admin/integrations/seerr"]?.policy shouldBe
                        RouteAuthPolicy(AuthAccess.ADMIN, features = setOf(MiruFeature.SEERR_INTEGRATION))
                    byKey["POST /api/v1/admin/integrations/seerr/test"]?.policy shouldBe
                        RouteAuthPolicy(AuthAccess.ADMIN, features = setOf(MiruFeature.SEERR_INTEGRATION))
                    byKey["GET /api/v1/libraries/zombie-requests"]?.policy shouldBe
                        RouteAuthPolicy(AuthAccess.ADMIN, features = setOf(MiruFeature.SEERR_INTEGRATION))
                    byKey["GET /api/v1/stats/request-funnel"]?.policy shouldBe
                        RouteAuthPolicy(AuthAccess.ADMIN, features = setOf(MiruFeature.SEERR_INTEGRATION))
                    byKey["GET /api/v1/stats/request-funnel/requesters"]?.policy shouldBe
                        RouteAuthPolicy(AuthAccess.ADMIN, features = setOf(MiruFeature.SEERR_INTEGRATION))
                    byKey["GET /api/v1/stats/request-funnel/me"]?.policy shouldBe
                        RouteAuthPolicy(AuthAccess.AUTHENTICATED, features = setOf(MiruFeature.SEERR_INTEGRATION))

                    // Per-server Tautulli routes (API-key-only v2 endpoint + public Seerr deep-link redirect, gated by TAUTULLI_COMPAT)
                    byKey["GET /tautulli/{serverRef}/api/v2"]?.policy shouldBe
                        RouteAuthPolicy(AuthAccess.API_KEY_ADMIN, features = setOf(MiruFeature.TAUTULLI_COMPAT))
                    byKey["GET /tautulli/{serverRef}/info"]?.policy shouldBe
                        RouteAuthPolicy(AuthAccess.PUBLIC, features = setOf(MiruFeature.TAUTULLI_COMPAT))

                    // Non-/api routes are not in the API audit list
                    audited.map { it.path }.none { it == "/healthz" || it == "/readyz" || it == "/metrics" } shouldBe true
                } finally {
                    oidcClient?.close()
                    wiring.plexOAuthHttpClient.close()
                    wiring.jellyfinQuickConnectHttpClient.close()
                    wiring.releaseCheckHttpClient.close()
                }
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("fail-closed route-tree audit rejects unguarded HTTP and SSE /api routes and conflicting nested policies") {
            createPolicyHarness().use { h ->
                // 1. Unguarded HTTP /api and /tautulli routes fail audit
                testApplication {
                    application {
                        installMiruAuthForTests(h.authService)
                        routing {
                            get("/healthz") { call.respondText("ok") }
                            get("/api/v1/unguarded") { call.respondText("oops") }
                            get("/tautulli/{serverRef}/unguarded") { call.respondText("oops") }
                        }
                        val ex = shouldThrow<IllegalStateException> { verifyApiRouteAuthPolicies(this) }
                        ex.message shouldContain "GET /api/v1/unguarded"
                        ex.message shouldContain "GET /tautulli/{serverRef}/unguarded"
                        ex.message shouldContain "missing explicit RouteAuthPolicy"
                    }
                    startApplication()
                }

                // 2. Unguarded SSE /api route fails audit
                testApplication {
                    application {
                        install(SSE)
                        installMiruAuthForTests(h.authService)
                        routing {
                            sse("/api/v1/unguarded/events") {}
                        }
                        val ex = shouldThrow<IllegalStateException> { verifyApiRouteAuthPolicies(this) }
                        ex.message shouldContain "/api/v1/unguarded/events"
                        ex.message shouldContain "missing explicit RouteAuthPolicy"
                    }
                    startApplication()
                }

                // 3. Conflicting/nested policies fail audit
                testApplication {
                    application {
                        installMiruAuthForTests(h.authService)
                        routing {
                            requireAdmin {
                                route("/api/v1/nested") {
                                    publicApi {
                                        get("/conflict") { call.respondText("bad") }
                                    }
                                }
                            }
                            requireAuth {
                                requireAdmin {
                                    get("/api/v1/double-wrapped") { call.respondText("bad") }
                                }
                            }
                        }
                        val report = inspectApiRouteAuthPolicies(this)
                        report.auditedRoutes.shouldBeEmpty()
                        report.violations.map { "${it.method} ${it.path}" } shouldContain "GET /api/v1/nested/conflict"
                        report.violations.map { "${it.method} ${it.path}" } shouldContain "GET /api/v1/double-wrapped"
                        val ex = shouldThrow<IllegalStateException> { verifyApiRouteAuthPolicies(this) }
                        ex.message shouldContain "conflicting/nested RouteAuthPolicy"
                        ex.message shouldContain "ADMIN -> PUBLIC"
                        ex.message shouldContain "AUTHENTICATED -> ADMIN"
                    }
                    startApplication()
                }

                // 4. App with no RoutingRoot returns empty audit report cleanly
                testApplication {
                    application {
                        inspectApiRouteAuthPolicies(this).let { report ->
                            report.auditedRoutes.shouldBeEmpty()
                            report.violations.shouldBeEmpty()
                        }
                    }
                    startApplication()
                }
            }
        }

        test("fails fast when protected routes are registered without installMiruAuth, while plain publicApi needs no auth context") {
            testApplication {
                application {
                    install(ContentNegotiation) { json(MiruJson) }
                    routing {
                        openApiRoutes()
                    }
                    verifyApiRouteAuthPolicies(this).map { it.path } shouldContain "/api/v1/openapi.yaml"
                }
                client.get("/api/v1/openapi.yaml").status shouldBe HttpStatusCode.OK
            }

            testApplication {
                application {
                    routing {
                        shouldThrow<IllegalStateException> {
                            requireAuth {
                                get("/api/v1/missing-context") { call.respondText("never") }
                            }
                        }.message shouldContain "installMiruAuth"

                        shouldThrow<IllegalStateException> {
                            publicApi(AuthCapability.OIDC) {
                                get("/api/v1/missing-context-cap") { call.respondText("never") }
                            }
                        }.message shouldContain "installMiruAuth"
                    }
                }
                startApplication()
            }
        }

        test("installMiruAuthForTests supports isolated route modules and enforces all policy tiers and requireApiKey modes") {
            createPolicyHarness(mode = AuthMode.LOCAL).use { h ->
                val adminLogin = h.authService.setupInitialAdmin("admin", "Admin-strong-password-1").shouldBeRight()
                val viewer = h.authService.createAccount("viewer", "Viewer-strong-password-1", role = MiruRole.USER).shouldBeRight()
                val adminKey =
                    h.authService
                        .createApiKey(adminLogin.principal.accountId, "admin-key", role = MiruRole.ADMIN)
                        .shouldBeRight()
                        .rawKey
                val userKey =
                    h.authService
                        .createApiKey(viewer.account.id, "viewer-key", role = MiruRole.USER)
                        .shouldBeRight()
                        .rawKey

                testApplication {
                    application {
                        install(ContentNegotiation) { json(MiruJson) }
                        installMiruAuthForTests(h.authService, authMode = AuthMode.LOCAL)
                        routing {
                            systemUpdateRoutes(
                                ReleaseCheckService(
                                    currentVersion = "1.0.0",
                                    enabled = false,
                                    httpClientProvider = { error("not used") },
                                ),
                            )
                            publicApi {
                                get("/api/v1/test/public") {
                                    call.miruPrincipalOrNull().shouldBeNull()
                                    call.respondText("public-ok")
                                }
                            }
                            requireAuth {
                                get("/api/v1/test/auth") {
                                    call.respondText(call.requireMiruPrincipal().shouldBeRight().username)
                                }
                            }
                            requireApiKey(role = MiruRole.ADMIN) {
                                get("/api/v1/test/key-admin") {
                                    call.respondText(call.requireMiruPrincipal().shouldBeRight().username)
                                }
                            }
                            requireApiKey(role = MiruRole.USER) {
                                get("/api/v1/test/key-user") {
                                    call.respondText(call.requireMiruPrincipal().shouldBeRight().username)
                                }
                            }
                            requireApiKey(
                                role = MiruRole.ADMIN,
                                queryParam = "apikey",
                                invalidKeyMessage = "Custom invalid key",
                                forbiddenMessage = "Custom forbidden",
                                onError = { call, error ->
                                    call.respondError(error)
                                },
                            ) {
                                get("/api/v1/test/key-custom") {
                                    call.respondText("custom-ok")
                                }
                            }
                        }
                        verifyApiRouteAuthPolicies(this)
                    }

                    // Public
                    client.get("/api/v1/test/public").status shouldBe HttpStatusCode.OK

                    // requireAuth: Bearer, X-Api-Key, cookie, invalid Bearer
                    client.get("/api/v1/test/auth").status shouldBe HttpStatusCode.Unauthorized
                    client
                        .get("/api/v1/test/auth") { header(HttpHeaders.Authorization, "Basic abc") }
                        .shouldBeProblem(HttpStatusCode.Unauthorized)
                        .detail shouldContain "Invalid Authorization header"
                    client
                        .get("/api/v1/test/auth") { header(HttpHeaders.Authorization, "Bearer $userKey") }
                        .also { it.status shouldBe HttpStatusCode.OK }
                        .bodyAsText() shouldBe "viewer"
                    client
                        .get("/api/v1/test/auth") { cookie(SESSION_COOKIE_NAME, adminLogin.signedToken) }
                        .also { it.status shouldBe HttpStatusCode.OK }
                        .bodyAsText() shouldBe "admin"

                    // requireAdmin on isolated systemUpdateRoutes
                    client.get("/api/v1/admin/system/update").status shouldBe HttpStatusCode.Unauthorized
                    client
                        .get("/api/v1/admin/system/update") { header("X-Api-Key", userKey) }
                        .status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/admin/system/update") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.OK

                    // requireApiKey (header-only ADMIN)
                    client
                        .get("/api/v1/test/key-admin")
                        .shouldBeProblem(HttpStatusCode.Unauthorized)
                        .detail shouldBe "X-Api-Key header is required"
                    client
                        .get("/api/v1/test/key-admin") { cookie(SESSION_COOKIE_NAME, adminLogin.signedToken) }
                        .status shouldBe HttpStatusCode.Unauthorized
                    client
                        .get("/api/v1/test/key-admin") { header(HttpHeaders.Authorization, "Bearer $adminKey") }
                        .status shouldBe HttpStatusCode.Unauthorized
                    client
                        .get("/api/v1/test/key-admin") { header("X-Api-Key", userKey) }
                        .shouldBeProblem(HttpStatusCode.Forbidden)
                        .detail shouldBe "Administrator role is required"
                    client
                        .get("/api/v1/test/key-admin") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.OK

                    // requireApiKey (USER role)
                    client
                        .get("/api/v1/test/key-user") { header("X-Api-Key", userKey) }
                        .also { it.status shouldBe HttpStatusCode.OK }
                        .bodyAsText() shouldBe "viewer"
                    client
                        .get("/api/v1/test/key-user") { cookie(SESSION_COOKIE_NAME, adminLogin.signedToken) }
                        .status shouldBe HttpStatusCode.Unauthorized

                    // requireApiKey (queryParam + custom messages)
                    client
                        .get("/api/v1/test/key-custom")
                        .shouldBeProblem(HttpStatusCode.Unauthorized)
                        .detail shouldBe "Parameter apikey is required or X-Api-Key header is required"
                    client
                        .get("/api/v1/test/key-custom?apikey=bad")
                        .shouldBeProblem(HttpStatusCode.Unauthorized)
                        .detail shouldBe "Custom invalid key"
                    client
                        .get("/api/v1/test/key-custom?apikey=$userKey")
                        .shouldBeProblem(HttpStatusCode.Forbidden)
                        .detail shouldBe "Custom forbidden"
                    client
                        .get("/api/v1/test/key-custom?apikey=$adminKey")
                        .status shouldBe HttpStatusCode.OK
                }
            }
        }

        test("enforces AUTH_ENABLED, LOCAL_LOGIN, and OIDC capabilities centrally with 401/403 precedence and OIDC HTML redirect") {
            // 1. AUTH_MODE=NONE: AUTH_ENABLED, LOCAL_LOGIN, OIDC all rejected with 409; OIDC callback HTML redirects
            createPolicyHarness(mode = AuthMode.NONE, allowLocalLogin = false, oidcEnabled = false).use { h ->
                testApplication {
                    application {
                        miruModule(config = h.appConfig, auth = AuthRouteDeps(authService = h.authService))
                        routing {
                            requireAuth(AuthCapability.AUTH_ENABLED) {
                                get("/api/v1/test/auth-enabled-only") { call.respondText("ok") }
                            }
                        }
                        verifyApiRouteAuthPolicies(this)
                    }
                    val noRedirectClient = createClient { followRedirects = false }

                    noRedirectClient
                        .get("/api/v1/test/auth-enabled-only")
                        .shouldBeProblem(HttpStatusCode.Conflict)
                        .detail shouldContain "Authentication is disabled"

                    noRedirectClient
                        .post("/api/v1/auth/setup") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(SetupAdminRequest("admin", "Strong-password-123")))
                        }.shouldBeProblem(HttpStatusCode.Conflict)
                        .detail shouldBe "Local authentication is disabled"

                    noRedirectClient
                        .post("/api/v1/auth/login") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("admin", "Strong-password-123")))
                        }.shouldBeProblem(HttpStatusCode.Conflict)
                        .detail shouldBe "Local authentication is disabled"

                    noRedirectClient
                        .post("/api/v1/auth/me/password") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ChangePasswordRequest("old", "New-strong-password-1")))
                        }.shouldBeProblem(HttpStatusCode.Conflict)
                        .detail shouldBe "Local authentication is disabled"

                    noRedirectClient
                        .post("/api/v1/admin/accounts") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(CreateAccountRequest("bob", "Strong-password-123")))
                        }.shouldBeProblem(HttpStatusCode.Conflict)
                        .detail shouldBe "Local authentication is disabled"

                    noRedirectClient
                        .post("/api/v1/admin/accounts/some-id/activate") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ActivateUnclaimedProfileRequest("bob", "Strong-password-123")))
                        }.shouldBeProblem(HttpStatusCode.Conflict)
                        .detail shouldBe "Local authentication is disabled"

                    noRedirectClient
                        .get("/api/v1/auth/oidc/login")
                        .shouldBeProblem(HttpStatusCode.Conflict)
                        .detail shouldBe "OIDC authentication is disabled"

                    // API client calling /oidc/callback gets RFC 7807 409 Conflict
                    noRedirectClient
                        .get("/api/v1/auth/oidc/callback")
                        .shouldBeProblem(HttpStatusCode.Conflict)
                        .detail shouldBe "OIDC authentication is disabled"

                    // Browser calling /oidc/callback with Accept: text/html gets 302 redirect to /login?error=oidc_error
                    val htmlCallback =
                        noRedirectClient.get("/api/v1/auth/oidc/callback") {
                            header(HttpHeaders.Accept, "text/html,application/xhtml+xml")
                        }
                    htmlCallback.status shouldBe HttpStatusCode.Found
                    htmlCallback.headers[HttpHeaders.Location] shouldBe "/login?error=oidc_error"
                }
            }

            // 2. AUTH_MODE=OIDC (local login disabled): 401/403 run before 409 on protected routes, AUTH_ENABLED passes
            createPolicyHarness(mode = AuthMode.OIDC, allowLocalLogin = false, oidcEnabled = true).use { h ->
                val adminRecord =
                    h.authService
                        .createAccount("tempadmin", "Admin-strong-password-1", role = MiruRole.ADMIN)
                        .shouldBeRight()
                        .account
                val userRecord =
                    h.authService
                        .createAccount("tempuser", "User-strong-password-1", role = MiruRole.USER)
                        .shouldBeRight()
                        .account
                val adminKey =
                    h.authService.createApiKey(adminRecord.id, "admin-key", role = MiruRole.ADMIN).shouldBeRight().rawKey
                val userKey =
                    h.authService.createApiKey(userRecord.id, "user-key", role = MiruRole.USER).shouldBeRight().rawKey

                testApplication {
                    application {
                        miruModule(config = h.appConfig, auth = AuthRouteDeps(authService = h.authService))
                        routing {
                            requireAuth(AuthCapability.AUTH_ENABLED) {
                                get("/api/v1/test/auth-enabled-only") { call.respondText("ok") }
                            }
                        }
                        verifyApiRouteAuthPolicies(this)
                    }

                    // AUTH_ENABLED passes for authenticated caller in OIDC mode
                    client
                        .get("/api/v1/test/auth-enabled-only") { header("X-Api-Key", userKey) }
                        .status shouldBe HttpStatusCode.OK

                    // Unauthenticated caller gets 401 (not 409) on LOCAL_LOGIN-gated protected routes
                    client
                        .post("/api/v1/auth/me/password") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ChangePasswordRequest("old", "New-strong-password-1")))
                        }.status shouldBe HttpStatusCode.Unauthorized
                    client
                        .post("/api/v1/admin/accounts") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(CreateAccountRequest("bob", "Strong-password-123")))
                        }.status shouldBe HttpStatusCode.Unauthorized

                    // USER caller gets 403 (not 409) on LOCAL_LOGIN-gated admin route
                    client
                        .post("/api/v1/admin/accounts") {
                            header("X-Api-Key", userKey)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(CreateAccountRequest("bob", "Strong-password-123")))
                        }.status shouldBe HttpStatusCode.Forbidden

                    // ADMIN caller gets 409 Conflict from LOCAL_LOGIN capability gate
                    client
                        .post("/api/v1/admin/accounts") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(CreateAccountRequest("bob", "Strong-password-123")))
                        }.shouldBeProblem(HttpStatusCode.Conflict)
                        .detail shouldBe "Local authentication is disabled"

                    client
                        .post("/api/v1/auth/me/password") {
                            header("X-Api-Key", userKey)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ChangePasswordRequest("old", "New-strong-password-1")))
                        }.shouldBeProblem(HttpStatusCode.Conflict)
                        .detail shouldBe "Local authentication is disabled"
                }
            }
        }

        test("declarative RouteAuthPolicy feature gates enforce auth before 409 Conflict and audit cleanly") {
            RouteAuthPolicy(AuthAccess.ADMIN, features = setOf(MiruFeature.SEERR_INTEGRATION)).describe() shouldBe
                "ADMIN[feature:SEERR_INTEGRATION]"
            RouteAuthPolicy(
                AuthAccess.ADMIN,
                capabilities = setOf(AuthCapability.LOCAL_LOGIN),
                features = setOf(MiruFeature.SEERR_INTEGRATION),
            ).describe() shouldBe "ADMIN[LOCAL_LOGIN,feature:SEERR_INTEGRATION]"

            createPolicyHarness().use { h ->
                val adminRecord =
                    h.authService
                        .createAccount("featureadmin", "Admin-strong-password-1", role = MiruRole.ADMIN)
                        .shouldBeRight()
                        .account
                val userRecord =
                    h.authService
                        .createAccount("featureuser", "User-strong-password-1", role = MiruRole.USER)
                        .shouldBeRight()
                        .account
                val adminKey =
                    h.authService.createApiKey(adminRecord.id, "admin-key", role = MiruRole.ADMIN).shouldBeRight().rawKey
                val userKey =
                    h.authService.createApiKey(userRecord.id, "user-key", role = MiruRole.USER).shouldBeRight().rawKey

                // 1. Features disabled by default: 401/403 run before 409 Conflict
                testApplication {
                    application {
                        miruModule(config = h.appConfig, auth = AuthRouteDeps(authService = h.authService))
                        routing {
                            publicApi(features = setOf(MiruFeature.TAUTULLI_COMPAT)) {
                                get("/api/v1/test/public-feature") { call.respondText("public-ok") }
                            }
                            requireAuth(features = setOf(MiruFeature.SEERR_INTEGRATION)) {
                                get("/api/v1/test/auth-feature") { call.respondText("auth-ok") }
                            }
                            requireAdmin(features = setOf(MiruFeature.SEERR_INTEGRATION)) {
                                get("/api/v1/test/admin-feature") { call.respondText("admin-ok") }
                            }
                            requireApiKey(features = setOf(MiruFeature.SEERR_INTEGRATION)) {
                                get("/api/v1/test/apikey-feature") { call.respondText("apikey-ok") }
                            }
                        }
                        val audited = verifyApiRouteAuthPolicies(this).associateBy { "${it.method} ${it.path}" }
                        audited["GET /api/v1/test/public-feature"]?.policy shouldBe
                            RouteAuthPolicy(AuthAccess.PUBLIC, features = setOf(MiruFeature.TAUTULLI_COMPAT))
                        audited["GET /api/v1/test/auth-feature"]?.policy shouldBe
                            RouteAuthPolicy(AuthAccess.AUTHENTICATED, features = setOf(MiruFeature.SEERR_INTEGRATION))
                        audited["GET /api/v1/test/admin-feature"]?.policy shouldBe
                            RouteAuthPolicy(AuthAccess.ADMIN, features = setOf(MiruFeature.SEERR_INTEGRATION))
                        audited["GET /api/v1/test/apikey-feature"]?.policy shouldBe
                            RouteAuthPolicy(AuthAccess.API_KEY_ADMIN, features = setOf(MiruFeature.SEERR_INTEGRATION))
                    }

                    // Public feature-gated route fails closed with 409 Conflict
                    val publicDisabled = client.get("/api/v1/test/public-feature").shouldBeProblem(HttpStatusCode.Conflict)
                    publicDisabled.type shouldBe "https://miru.hononeko.app/errors/conflict"
                    publicDisabled.detail shouldBe "Tautulli compatibility API is disabled"

                    // Unauthenticated callers get 401 (not 409)
                    client.get("/api/v1/test/auth-feature").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/test/admin-feature").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/test/apikey-feature").status shouldBe HttpStatusCode.Unauthorized

                    // USER caller gets 403 (not 409) on ADMIN feature-gated route, and 409 on AUTHENTICATED route
                    client
                        .get("/api/v1/test/admin-feature") { header("X-Api-Key", userKey) }
                        .status shouldBe HttpStatusCode.Forbidden
                    val authDisabled =
                        client
                            .get("/api/v1/test/auth-feature") { header("X-Api-Key", userKey) }
                            .shouldBeProblem(HttpStatusCode.Conflict)
                    authDisabled.type shouldBe "https://miru.hononeko.app/errors/conflict"
                    authDisabled.detail shouldBe "Seerr integration is disabled"

                    // ADMIN caller gets 409 Conflict on ADMIN and API_KEY_ADMIN feature-gated routes
                    client
                        .get("/api/v1/test/admin-feature") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.Conflict)
                        .detail shouldBe "Seerr integration is disabled"
                    client
                        .get("/api/v1/test/apikey-feature") { header("X-Api-Key", adminKey) }
                        .shouldBeProblem(HttpStatusCode.Conflict)
                        .detail shouldBe "Seerr integration is disabled"
                }

                // 2. Features enabled via AppConfig: authorized callers reach handlers
                val enabledConfig =
                    h.appConfig.copy(
                        tautulliCompat = TautulliCompatConfig(enabled = true),
                        integrations = IntegrationsConfig(seerr = SeerrIntegrationConfig(enabled = true)),
                    )
                testApplication {
                    application {
                        miruModule(config = enabledConfig, auth = AuthRouteDeps(authService = h.authService))
                        routing {
                            publicApi(features = setOf(MiruFeature.TAUTULLI_COMPAT)) {
                                get("/api/v1/test/public-feature") { call.respondText("public-ok") }
                            }
                            requireAuth(features = setOf(MiruFeature.SEERR_INTEGRATION)) {
                                get("/api/v1/test/auth-feature") { call.respondText("auth-ok") }
                            }
                            requireAdmin(features = setOf(MiruFeature.SEERR_INTEGRATION)) {
                                get("/api/v1/test/admin-feature") { call.respondText("admin-ok") }
                            }
                            requireApiKey(features = setOf(MiruFeature.SEERR_INTEGRATION)) {
                                get("/api/v1/test/apikey-feature") { call.respondText("apikey-ok") }
                            }
                        }
                        verifyApiRouteAuthPolicies(this)
                    }

                    client.get("/api/v1/test/public-feature").apply {
                        status shouldBe HttpStatusCode.OK
                        bodyAsText() shouldBe "public-ok"
                    }
                    client.get("/api/v1/test/auth-feature") { header("X-Api-Key", userKey) }.apply {
                        status shouldBe HttpStatusCode.OK
                        bodyAsText() shouldBe "auth-ok"
                    }
                    client.get("/api/v1/test/admin-feature") { header("X-Api-Key", adminKey) }.apply {
                        status shouldBe HttpStatusCode.OK
                        bodyAsText() shouldBe "admin-ok"
                    }
                    client.get("/api/v1/test/apikey-feature") { header("X-Api-Key", adminKey) }.apply {
                        status shouldBe HttpStatusCode.OK
                        bodyAsText() shouldBe "apikey-ok"
                    }
                }
            }
        }

        test("fail-closed leadership policy audit rejects unmarked non-GET /api routes and conflicting nested policies") {
            createPolicyHarness().use { h ->
                // 1. Unmarked POST/PATCH under /api fails audit while unmarked GET passes
                testApplication {
                    application {
                        installMiruAuthForTests(h.authService)
                        routing {
                            requireAdmin {
                                get("/api/v1/test/read") { call.respondText("ok") }
                                post("/api/v1/test/unmarked-mutation") { call.respondText("bad") }
                                patch("/api/v1/test/unmarked-patch") { call.respondText("bad") }
                            }
                        }
                        val report = inspectApiRouteLeadershipPolicies(this)
                        report.auditedRoutes.shouldBeEmpty()
                        report.violations.map { "${it.method} ${it.path}" } shouldContain "POST /api/v1/test/unmarked-mutation"
                        report.violations.map { "${it.method} ${it.path}" } shouldContain "PATCH /api/v1/test/unmarked-patch"
                        val ex = shouldThrow<IllegalStateException> { verifyApiRouteLeadershipPolicies(this) }
                        ex.message shouldContain "POST /api/v1/test/unmarked-mutation"
                        ex.message shouldContain "missing explicit RouteLeadershipPolicy"
                    }
                    startApplication()
                }

                // 2. Conflicting/nested leaderOnly + followerSafe fails audit
                testApplication {
                    application {
                        installMiruAuthForTests(h.authService)
                        routing {
                            requireAdmin {
                                leaderOnly(LeadershipState.ALWAYS_LEADER, detail = "leader only") {
                                    followerSafe {
                                        post("/api/v1/test/conflicting") { call.respondText("bad") }
                                    }
                                }
                            }
                        }
                        val ex = shouldThrow<IllegalStateException> { verifyApiRouteLeadershipPolicies(this) }
                        ex.message shouldContain "POST /api/v1/test/conflicting"
                        ex.message shouldContain "conflicting/nested RouteLeadershipPolicy"
                        ex.message shouldContain "LEADER_ONLY -> FOLLOWER_SAFE"
                    }
                    startApplication()
                }

                // 3. Properly marked leaderOnly and followerSafe non-GET routes pass cleanly
                testApplication {
                    application {
                        installMiruAuthForTests(h.authService)
                        routing {
                            publicApi {
                                followerSafe {
                                    post("/api/v1/test/safe-post") { call.respondText("ok") }
                                }
                            }
                            requireAdmin {
                                leaderOnly(LeadershipState.ALWAYS_LEADER, detail = "leader only") {
                                    post("/api/v1/test/leader-post") { call.respondText("ok") }
                                }
                            }
                        }
                        val audited = verifyApiRouteLeadershipPolicies(this).associateBy { "${it.method} ${it.path}" }
                        audited["POST /api/v1/test/safe-post"]?.policy shouldBe RouteLeadershipPolicy.FOLLOWER_SAFE
                        audited["POST /api/v1/test/leader-post"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                    }
                    startApplication()
                }
            }
        }

        test("requireFeatureFlag enforces auth before RFC 7807 409 Conflict and fails audit if placed outside auth policy") {
            createPolicyHarness().use { h ->
                val adminRecord =
                    h.authService
                        .createAccount("flagadmin", TestCredentials.password(), role = MiruRole.ADMIN)
                        .shouldBeRight()
                        .account
                val userRecord =
                    h.authService
                        .createAccount("flaguser", TestCredentials.password(), role = MiruRole.USER)
                        .shouldBeRight()
                        .account
                val adminKey =
                    h.authService.createApiKey(adminRecord.id, "flag-admin-key", role = MiruRole.ADMIN).shouldBeRight().rawKey
                val userKey =
                    h.authService.createApiKey(userRecord.id, "flag-user-key", role = MiruRole.USER).shouldBeRight().rawKey

                // 1. Misplaced requireFeatureFlag outside requireAdmin fails startup route-tree audit
                testApplication {
                    application {
                        installMiruAuthForTests(h.authService)
                        routing {
                            requireFeatureFlag(MiruFeature.SEERR_INTEGRATION) {
                                requireAdmin {
                                    get("/api/v1/test/misordered-flag") { call.respondText("bad") }
                                }
                            }
                        }
                        val ex = shouldThrow<IllegalStateException> { verifyApiRouteAuthPolicies(this) }
                        ex.message shouldContain "GET /api/v1/test/misordered-flag"
                        ex.message shouldContain "requireFeatureFlag must be nested inside"
                    }
                    startApplication()
                }

                // 2. Properly nested requireFeatureFlag inside auth enforces 401/403 before 409 RFC 7807 Problem Details
                testApplication {
                    application {
                        miruModule(config = h.appConfig, auth = AuthRouteDeps(authService = h.authService))
                        routing {
                            requireAdmin {
                                requireFeatureFlag(MiruFeature.TAUTULLI_COMPAT) {
                                    get("/api/v1/test/nested-flag") { call.respondText("ok") }
                                }
                            }
                        }
                        val audited = verifyApiRouteAuthPolicies(this).associateBy { "${it.method} ${it.path}" }
                        audited["GET /api/v1/test/nested-flag"]?.policy shouldBe
                            RouteAuthPolicy(AuthAccess.ADMIN, features = setOf(MiruFeature.TAUTULLI_COMPAT))
                    }

                    client.get("/api/v1/test/nested-flag").status shouldBe HttpStatusCode.Unauthorized
                    client
                        .get("/api/v1/test/nested-flag") { header("X-Api-Key", userKey) }
                        .status shouldBe HttpStatusCode.Forbidden
                    val problem =
                        client
                            .get("/api/v1/test/nested-flag") { header("X-Api-Key", adminKey) }
                            .shouldBeProblem(HttpStatusCode.Conflict)
                    problem.type shouldBe "https://miru.hononeko.app/errors/conflict"
                    problem.detail shouldBe "Tautulli compatibility API is disabled"
                }
            }
        }
    })
