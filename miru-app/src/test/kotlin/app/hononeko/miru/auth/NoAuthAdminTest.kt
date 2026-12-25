package app.hononeko.miru.auth

import app.hononeko.miru.MiruJson
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.cache.invalidatingStats
import app.hononeko.miru.analytics.http.PersonalHighlightsResponse
import app.hononeko.miru.analytics.http.WrappedStatsResponse
import app.hononeko.miru.persistence.exposed.ExposedPersonalHighlightsSnapshotRepository
import app.hononeko.miru.persistence.exposed.ExposedWrappedSnapshotRepository
import app.hononeko.miru.analytics.service.AnalyticsServices
import app.hononeko.miru.analytics.service.HistoryQueryService
import app.hononeko.miru.analytics.service.PersonalHighlightsService
import app.hononeko.miru.analytics.service.StatsOverviewService
import app.hononeko.miru.analytics.service.WrappedStatsService
import app.hononeko.miru.auth.oidc.OidcAuthService
import app.hononeko.miru.oidc.client.OidcClient
import app.hononeko.miru.auth.oidc.OidcDiscoveryDocument
import app.hononeko.miru.auth.oidc.OidcIdTokenClaims
import app.hononeko.miru.auth.oidc.OidcTokenResponse
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.AuthRateLimitConfig
import app.hononeko.miru.config.CookieSecureMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.OidcConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.AccountResponse
import app.hononeko.miru.http.ApiKeyListResponse
import app.hononeko.miru.http.AuthProvidersResponse
import app.hononeko.miru.http.ChangePasswordRequest
import app.hononeko.miru.http.CreateApiKeyRequest
import app.hononeko.miru.http.CreateApiKeyResponse
import app.hononeko.miru.http.LoginRequest
import app.hononeko.miru.http.PrincipalResponse
import app.hononeko.miru.http.SetLinkedMediaUsersRequest
import app.hononeko.miru.http.SetupAdminRequest
import app.hononeko.miru.http.UpdateAccountRequest
import app.hononeko.miru.http.UpdateProfileRequest
import app.hononeko.miru.http.UpdateUserPreferencesRequest
import app.hononeko.miru.http.UserPreferencesResponse
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PROVIDER_NONE
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_ID
import app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_USERNAME
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.isLoginAccount
import app.hononeko.miru.persistence.model.isNoAuth
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.service.UpdateOwnProfileCommand
import app.hononeko.miru.auth.service.UpdateUserPreferencesCommand
import app.hononeko.miru.auth.service.EmailMediaUserLinker
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.StreamingRouteDeps

private const val NOAUTH_TEST_SECRET = "noauth-test-session-secret-0123456789abcdef0123456789abcdef"

private val NOAUTH_VALID_PNG: ByteArray =
    byteArrayOf(
        0x89.toByte(),
        0x50,
        0x4E,
        0x47,
        0x0D,
        0x0A,
        0x1A,
        0x0A,
        0x00,
        0x00,
        0x00,
        0x0D,
        0x49,
        0x48,
        0x44,
        0x52,
        0x00,
        0x00,
        0x00,
        0x01,
        0x00,
        0x00,
        0x00,
        0x01,
        0x08,
        0x06,
        0x00,
        0x00,
        0x00,
        0x1F,
        0x15,
        0xC4.toByte(),
        0x89.toByte(),
        0x00,
        0x00,
        0x00,
        0x0A,
        0x49,
        0x44,
        0x41,
        0x54,
        0x78,
        0x9C.toByte(),
        0x63,
        0x00,
        0x01,
        0x00,
        0x00,
        0x05,
        0x00,
        0x01,
        0x0D,
        0x0A,
        0x2D,
        0xB4.toByte(),
        0x00,
        0x00,
        0x00,
        0x00,
        0x49,
        0x45,
        0x4E,
        0x44,
        0xAE.toByte(),
        0x42,
        0x60,
        0x82.toByte(),
    )

private class NoAuthTestHarness(
    val tempDir: Path,
    val dbPath: String,
    val dbHandle: DatabaseHandle,
    val nowMs: AtomicLong,
) : AutoCloseable {
    val statsCache = StatsResultCache()
    val rawAccountRepo = ExposedAuthAccountRepository(dbHandle)
    val accountRepo = rawAccountRepo.invalidatingStats(statsCache)
    val sessionRepo = ExposedAuthSessionRepository(dbHandle)
    val apiKeyRepo = ExposedApiKeyRepository(dbHandle)
    val prefsRepo = ExposedUserPreferencesRepository(dbHandle)
    val serverRepo = ExposedMediaServerRepository(dbHandle)
    val userRepo = ExposedUserRepository(dbHandle)
    val historyRepo = ExposedPlaybackHistoryRepository(dbHandle)
    val wrappedSnapshots = ExposedWrappedSnapshotRepository(dbHandle)
    val highlightsSnapshots = ExposedPersonalHighlightsSnapshotRepository(dbHandle)
    val hasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1))

    fun authConfig(
        mode: AuthMode,
        adminUsername: String? = null,
        adminPassword: String? = null,
        allowLocalLogin: Boolean = mode == AuthMode.LOCAL,
        oidcEnabled: Boolean = mode == AuthMode.OIDC,
    ): AuthConfig =
        AuthConfig(
            mode = mode,
            sessionSecret = if (mode == AuthMode.NONE) "" else NOAUTH_TEST_SECRET,
            cookieSecure = CookieSecureMode.NEVER,
            adminUsername = adminUsername,
            adminPassword = adminPassword,
            allowLocalLogin = allowLocalLogin,
            rateLimit = AuthRateLimitConfig(enabled = false),
            oidc =
                OidcConfig(
                    enabled = oidcEnabled,
                    issuerUrl = if (oidcEnabled) "https://idp.miru.test/o/miru" else "",
                    clientId = if (oidcEnabled) "miru-app" else "",
                    clientSecret = if (oidcEnabled) "super-secret-oidc-client-secret-value" else "",
                    redirectUri = if (oidcEnabled) "http://localhost/api/v1/auth/oidc/callback" else "",
                    scopes = listOf("openid", "profile", "email", "groups"),
                    groupsClaim = "groups",
                    adminGroups = setOf("miru-admins"),
                    userGroups = setOf("miru-users"),
                    autoLinkByEmail = false,
                ),
        )

    fun appConfig(authConfig: AuthConfig): AppConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 0),
            database = DatabaseConfig.Sqlite(dbPath),
            session = SessionConfig(),
            auth = authConfig,
        )

    fun authService(
        authConfig: AuthConfig,
        principalCacheActive: () -> Boolean = { true },
    ): AuthService =
        AuthService(
            accountRepository = accountRepo,
            sessionRepository = sessionRepo,
            apiKeyRepository = apiKeyRepo,
            userRepository = userRepo,
            preferencesRepository = prefsRepo,
            passwordHasher = hasher,
            authConfig = authConfig,
            clock = { nowMs.get() },
            principalCacheActive = principalCacheActive,
        )

    fun analyticsServices(): AnalyticsServices =
        AnalyticsServices(
            history =
                HistoryQueryService(
                    historyReadRepository = historyRepo,
                    analyticsQueryRepository = historyRepo,
                    userRepository = userRepo,
                    mediaServerRepository = serverRepo,
                    authAccountRepository = rawAccountRepo,
                ),
            statsOverview =
                StatsOverviewService(
                    analyticsQueryRepository = historyRepo,
                    userRepository = userRepo,
                    clock = { nowMs.get() },
                    authAccountRepository = rawAccountRepo,
                    statsCache = statsCache,
                    userPreferencesRepository = prefsRepo,
                ),
            wrapped =
                WrappedStatsService(
                    analyticsQueryRepository = historyRepo,
                    userRepository = userRepo,
                    clock = { nowMs.get() },
                    authAccountRepository = rawAccountRepo,
                    statsCache = statsCache,
                    userPreferencesRepository = prefsRepo,
                    wrappedSnapshotRepository = wrappedSnapshots,
                ),
            personalHighlights =
                PersonalHighlightsService(
                    analyticsQueryRepository = historyRepo,
                    snapshotRepository = highlightsSnapshots,
                    authAccountRepository = rawAccountRepo,
                    userPreferencesRepository = prefsRepo,
                    clock = { nowMs.get() },
                ),
        )

    fun mockOidcClient(
        subject: String,
        preferredUsername: String,
        email: String,
    ): OidcClient {
        val oidcClient = mockk<OidcClient>()
        coEvery { oidcClient.getDiscovery() } returns
            OidcDiscoveryDocument(
                issuer = "https://idp.miru.test/o/miru",
                authorizationEndpoint = "https://idp.miru.test/o/miru/authorize",
                tokenEndpoint = "https://idp.miru.test/o/miru/token",
                jwksUri = "https://idp.miru.test/o/miru/jwks",
            ).right()
        coEvery { oidcClient.exchangeCode(any(), any()) } returns
            OidcTokenResponse(accessToken = "at-1", idToken = "idt-1").right()
        coEvery { oidcClient.verifyIdToken("idt-1", any()) } returns
            OidcIdTokenClaims(
                subject = subject,
                issuer = "https://idp.miru.test/o/miru",
                audiences = listOf("miru-app"),
                preferredUsername = preferredUsername,
                email = email,
                emailVerified = true,
                groups = setOf("miru-admins"),
                expiresAtEpochSec = 2_000_000L,
            ).right()
        coEvery { oidcClient.fetchUserInfo(any()) } returns null.right()
        return oidcClient
    }

    suspend fun seedMediaAndHistory() {
        serverRepo
            .upsert(
                MediaServerRecord(
                    id = "srv-1",
                    name = "Home Plex",
                    serverType = "PLEX",
                    machineId = "mach-1",
                    baseUrl = "http://plex.local:32400",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
        userRepo
            .upsert(
                UserRecord(
                    id = "mu-owner",
                    serverId = "srv-1",
                    externalUserId = "plex-1",
                    username = "owner",
                    displayName = "Owner Plex",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
        userRepo
            .upsert(
                UserRecord(
                    id = "mu-guest",
                    serverId = "srv-1",
                    externalUserId = "plex-2",
                    username = "guest",
                    displayName = "Guest Plex",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()

        val playStop = Instant.parse("2026-01-15T22:05:00Z").toEpochMilli()
        val playStart = playStop - 7_200_000L
        historyRepo
            .insert(
                PlaybackHistoryRecord(
                    id = "play-owner-1",
                    serverId = "srv-1",
                    userId = "mu-owner",
                    media =
                        MediaMetadataRecord(
                            ratingKey = "rk-1",
                            mediaType = "movie",
                            title = "Spirited Away",
                            year = 2001,
                            thumbPath = "/thumb/rk-1",
                            durationMs = 7_500_000L,
                        ),
                    viewOffsetMs = 7_200_000L,
                    watchedDurationSec = 7_200,
                    pausedDurationSec = 0,
                    completionPercent = 96.0,
                    isWatched = true,
                    streamTech = StreamTechRecord(streamDecision = "direct_play", bandwidthKbps = 20_000),
                    player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS", playerProduct = "Plex"),
                    startedAtMs = playStart,
                    stoppedAtMs = playStop,
                ),
            ).shouldBeRight()
        historyRepo
            .insert(
                PlaybackHistoryRecord(
                    id = "play-guest-1",
                    serverId = "srv-1",
                    userId = "mu-guest",
                    media =
                        MediaMetadataRecord(
                            ratingKey = "rk-1",
                            mediaType = "movie",
                            title = "Spirited Away",
                            year = 2001,
                            thumbPath = "/thumb/rk-1",
                            durationMs = 7_500_000L,
                        ),
                    viewOffsetMs = 7_200_000L,
                    watchedDurationSec = 7_200,
                    pausedDurationSec = 0,
                    completionPercent = 96.0,
                    isWatched = true,
                    streamTech = StreamTechRecord(streamDecision = "direct_play", bandwidthKbps = 20_000),
                    player = PlayerRecord(playerName = "Web", playerPlatform = "Chrome", playerProduct = "Plex"),
                    startedAtMs = playStart + 10_000L,
                    stoppedAtMs = playStop + 10_000L,
                ),
            ).shouldBeRight()
    }

    override fun close() {
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createNoAuthHarness(
    initialNowMs: Long = Instant.parse("2026-03-10T12:00:00Z").toEpochMilli(),
): NoAuthTestHarness {
    val dir = Files.createTempDirectory("miru-noauth-test-")
    val dbPath = dir.resolve("miru-noauth.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    return NoAuthTestHarness(dir, dbPath, handle, AtomicLong(initialNowMs))
}

class NoAuthAdminTest :
    FunSpec({
        test("AUTH_MODE=none persists admin account, supports keys/prefs/profile/links/highlights, and guards mutations") {
            createNoAuthHarness().use { h ->
                h.seedMediaAndHistory()
                val noneConfig = h.authConfig(AuthMode.NONE)
                val noneService = h.authService(noneConfig)
                val analytics = h.analyticsServices()

                testApplication {
                    application {
                        miruModule(
                            config = h.appConfig(noneConfig),
                            auth = AuthRouteDeps(authService = noneService),
                            streaming = StreamingRouteDeps(analyticsServices = analytics),
                        )
                    }

                    // Reverse-proxy Authorization header is tolerated in AUTH_MODE=none and resolves the persisted no-auth admin.
                    val meResp =
                        client.get("/api/v1/auth/me") {
                            header(HttpHeaders.Authorization, "Bearer upstream-proxy-jwt")
                        }
                    meResp.status shouldBe HttpStatusCode.OK
                    val initialPrincipal = MiruJson.decodeFromString<PrincipalResponse>(meResp.bodyAsText())
                    initialPrincipal.accountId shouldBe SYSTEM_NOAUTH_ADMIN_ID
                    initialPrincipal.username shouldBe SYSTEM_NOAUTH_ADMIN_USERNAME
                    initialPrincipal.role shouldBe MiruRole.ADMIN
                    initialPrincipal.authSource shouldBe AuthSource.NO_AUTH
                    initialPrincipal.authProvider shouldBe PROVIDER_NONE
                    initialPrincipal.displayName.shouldBeNull()
                    initialPrincipal.linkedMediaUserIds.shouldBeEmpty()

                    val persistedRow = h.rawAccountRepo.findById(SYSTEM_NOAUTH_ADMIN_ID).shouldBeRight().shouldNotBeNull()
                    persistedRow.isNoAuth() shouldBe true
                    persistedRow.isLoginAccount() shouldBe false

                    // API keys can be created, listed, and revoked in AUTH_MODE=none.
                    val createKeyResp =
                        client.post("/api/v1/admin/api-keys") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(CreateApiKeyRequest(name = "Home Automation", role = MiruRole.ADMIN)))
                        }
                    createKeyResp.status shouldBe HttpStatusCode.Created
                    val createdKey = MiruJson.decodeFromString<CreateApiKeyResponse>(createKeyResp.bodyAsText())
                    createdKey.rawKey shouldStartWith "miru_"
                    createdKey.apiKey.accountId shouldBe SYSTEM_NOAUTH_ADMIN_ID

                    val keysBeforeRevoke =
                        MiruJson.decodeFromString<ApiKeyListResponse>(client.get("/api/v1/admin/api-keys").bodyAsText())
                    keysBeforeRevoke.apiKeys.map { it.id } shouldContain createdKey.apiKey.id

                    // Preferences & timezone persist across requests.
                    val prefResp =
                        client.put("/api/v1/auth/me/preferences") {
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    UpdateUserPreferencesRequest(
                                        theme = "dark",
                                        timeFormat = "24h",
                                        dateFormat = "iso",
                                        defaultStatsRange = "90d",
                                        relativeTimestamps = false,
                                        timeZone = "Europe/Helsinki",
                                    ),
                                ),
                            )
                        }
                    prefResp.status shouldBe HttpStatusCode.OK
                    val prefsAfter =
                        MiruJson.decodeFromString<UserPreferencesResponse>(
                            client.get("/api/v1/auth/me/preferences").bodyAsText(),
                        )
                    prefsAfter.theme shouldBe "dark"
                    prefsAfter.timeZone shouldBe "Europe/Helsinki"

                    // Profile displayName and avatar persist.
                    val profileResp =
                        client.patch("/api/v1/auth/me/profile") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateProfileRequest(displayName = "Alex Home")))
                        }
                    profileResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<PrincipalResponse>(profileResp.bodyAsText()).displayName shouldBe "Alex Home"

                    val avatarResp =
                        client.put("/api/v1/auth/me/avatar") {
                            contentType(ContentType.Image.PNG)
                            setBody(NOAUTH_VALID_PNG)
                        }
                    avatarResp.status shouldBe HttpStatusCode.OK

                    // Linking a media user updates the cached principal and unlocks personal Wrapped + Highlights.
                    val linkResp =
                        client.put("/api/v1/admin/accounts/$SYSTEM_NOAUTH_ADMIN_ID/media-users") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(SetLinkedMediaUsersRequest(setOf("mu-owner"))))
                        }
                    linkResp.status shouldBe HttpStatusCode.OK

                    val linkedPrincipal =
                        MiruJson.decodeFromString<PrincipalResponse>(client.get("/api/v1/auth/me").bodyAsText())
                    linkedPrincipal.linkedMediaUserIds shouldBe listOf("mu-owner")
                    linkedPrincipal.displayName shouldBe "Alex Home"
                    linkedPrincipal.hasCustomAvatar shouldBe true

                    val personalWrapped =
                        MiruJson.decodeFromString<WrappedStatsResponse>(
                            client.get("/api/v1/stats/wrapped/2026?userId=mu-owner").bodyAsText(),
                        )
                    personalWrapped.totalPlays shouldBe 1L
                    personalWrapped.accountId shouldBe SYSTEM_NOAUTH_ADMIN_ID
                    personalWrapped.displayName shouldBe "Alex Home"

                    val serverWrapped =
                        MiruJson.decodeFromString<WrappedStatsResponse>(
                            client.get("/api/v1/stats/wrapped/2026").bodyAsText(),
                        )
                    serverWrapped.totalPlays shouldBe 2L

                    val highlightsResp = client.get("/api/v1/stats/highlights/current")
                    highlightsResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<PersonalHighlightsResponse>(highlightsResp.bodyAsText()).window shouldBe "evergreen"

                    // Account core mutations (role, roleMode, disabled, password) are rejected for PROVIDER_NONE,
                    // while displayName edits succeed.
                    client
                        .patch("/api/v1/admin/accounts/$SYSTEM_NOAUTH_ADMIN_ID") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateAccountRequest(role = "USER")))
                        }.status shouldBe HttpStatusCode.Conflict
                    client
                        .patch("/api/v1/admin/accounts/$SYSTEM_NOAUTH_ADMIN_ID") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateAccountRequest(disabled = true)))
                        }.status shouldBe HttpStatusCode.Conflict
                    client
                        .patch("/api/v1/admin/accounts/$SYSTEM_NOAUTH_ADMIN_ID") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateAccountRequest(password = "Strong-password-123")))
                        }.status shouldBe HttpStatusCode.Conflict
                    client
                        .patch("/api/v1/admin/accounts/$SYSTEM_NOAUTH_ADMIN_ID") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateAccountRequest(roleMode = RoleMode.AUTO)))
                        }.status shouldBe HttpStatusCode.Conflict

                    val adminRename =
                        client.patch("/api/v1/admin/accounts/$SYSTEM_NOAUTH_ADMIN_ID") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateAccountRequest(displayName = "Alex Updated")))
                        }
                    adminRename.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<AccountResponse>(adminRename.bodyAsText()).displayName shouldBe "Alex Updated"

                    // Password & login endpoints stay rejected with 409 in AUTH_MODE=none.
                    client
                        .post("/api/v1/auth/me/password") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ChangePasswordRequest("old", "New-strong-password-1")))
                        }.status shouldBe HttpStatusCode.Conflict
                    client
                        .post("/api/v1/auth/login") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest(SYSTEM_NOAUTH_ADMIN_USERNAME, "anything")))
                        }.status shouldBe HttpStatusCode.Conflict

                    // Revoking the API key marks it revoked and rejects future authentication.
                    client.delete("/api/v1/admin/api-keys/${createdKey.apiKey.id}").status shouldBe HttpStatusCode.NoContent
                    val keysAfterRevoke =
                        MiruJson.decodeFromString<ApiKeyListResponse>(client.get("/api/v1/admin/api-keys").bodyAsText())
                    keysAfterRevoke.apiKeys
                        .single { it.id == createdKey.apiKey.id }
                        .revokedAtMs
                        .shouldNotBeNull()
                    noneService
                        .authenticateApiKey(createdKey.rawKey)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.Unauthorized>()
                }

                // Direct AuthService login rejects PROVIDER_NONE even if authMode changes to LOCAL.
                val localCheckService = h.authService(h.authConfig(AuthMode.LOCAL))
                localCheckService
                    .login(SYSTEM_NOAUTH_ADMIN_USERNAME, "anything")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Unauthorized>()
            }
        }

        test("concurrent resolveNoAuthAdmin calls converge cleanly and follower mode bypasses principal cache") {
            createNoAuthHarness().use { h ->
                val cacheActive = AtomicBoolean(true)
                val service = h.authService(h.authConfig(AuthMode.NONE), principalCacheActive = { cacheActive.get() })

                val results =
                    coroutineScope {
                        (1..8).map { async { service.resolveNoAuthAdmin().shouldBeRight() } }.awaitAll()
                    }
                results.map { it.accountId }.toSet() shouldBe setOf(SYSTEM_NOAUTH_ADMIN_ID)
                results.map { it.authSource }.toSet() shouldBe setOf(AuthSource.NO_AUTH)

                // Standby follower mode skips cache and still resolves the live persisted row.
                cacheActive.set(false)
                val followerResolved = service.resolveNoAuthAdmin().shouldBeRight()
                followerResolved.accountId shouldBe SYSTEM_NOAUTH_ADMIN_ID
            }
        }

        test("transition NONE -> LOCAL via /api/v1/auth/setup promotes system-noauth-admin in place and preserves all data") {
            createNoAuthHarness().use { h ->
                h.seedMediaAndHistory()
                val noneService = h.authService(h.authConfig(AuthMode.NONE))

                // Customize everything in AUTH_MODE=none.
                val noAuthPrincipal = noneService.resolveNoAuthAdmin().shouldBeRight()
                noneService.accountProfiles
                    .updateOwnProfile(noAuthPrincipal, UpdateOwnProfileCommand(displayName = "Home Admin"))
                    .shouldBeRight()
                noneService.accountProfiles.uploadOwnAvatar(noAuthPrincipal, NOAUTH_VALID_PNG, "image/png").shouldBeRight()
                noneService.setLinkedMediaUsers(SYSTEM_NOAUTH_ADMIN_ID, setOf("mu-owner")).shouldBeRight()
                noneService.preferences
                    .updatePreferences(
                        noAuthPrincipal,
                        UpdateUserPreferencesCommand(
                            theme = "dark",
                            timeFormat = "12h",
                            dateFormat = "mdy",
                            defaultStatsRange = "7d",
                            relativeTimestamps = false,
                            timeZone = "America/New_York",
                        ),
                    ).shouldBeRight()
                val createdKey =
                    noneService
                        .createApiKey(accountId = SYSTEM_NOAUTH_ADMIN_ID, name = "Carryover Key", role = MiruRole.ADMIN)
                        .shouldBeRight()

                // Switch the same database to AUTH_MODE=local.
                val localConfig = h.authConfig(AuthMode.LOCAL)
                val localService = h.authService(localConfig)

                testApplication {
                    application { miruModule(config = h.appConfig(localConfig), auth = AuthRouteDeps(authService = localService)) }

                    // Reserved internal usernames are rejected.
                    client
                        .post("/api/v1/auth/setup") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(SetupAdminRequest(SYSTEM_NOAUTH_ADMIN_USERNAME, "Strong-password-123")))
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .post("/api/v1/auth/setup") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(SetupAdminRequest("__miru_reserved", "Strong-password-123")))
                        }.status shouldBe HttpStatusCode.BadRequest

                    // Providers endpoint still reports setupRequired because PROVIDER_NONE does not count as a login account.
                    val providersBefore =
                        MiruJson.decodeFromString<AuthProvidersResponse>(client.get("/api/v1/auth/providers").bodyAsText())
                    providersBefore.setupRequired shouldBe true

                    // Username "admin" is free and promotes system-noauth-admin in place.
                    val setupResp =
                        client.post("/api/v1/auth/setup") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(SetupAdminRequest("admin", "Admin-strong-password-123")))
                        }
                    setupResp.status shouldBe HttpStatusCode.Created
                    val promoted = MiruJson.decodeFromString<PrincipalResponse>(setupResp.bodyAsText())
                    promoted.accountId shouldBe SYSTEM_NOAUTH_ADMIN_ID
                    promoted.username shouldBe "admin"
                    promoted.role shouldBe MiruRole.ADMIN
                    promoted.authProvider shouldBe "LOCAL"
                    promoted.displayName shouldBe "Home Admin"
                    promoted.hasCustomAvatar shouldBe true
                    promoted.linkedMediaUserIds shouldBe listOf("mu-owner")

                    // Existing API key created in AUTH_MODE=none continues to authenticate after promotion.
                    val keyMeResp =
                        client.get("/api/v1/auth/me") {
                            header("X-Api-Key", createdKey.rawKey)
                        }
                    keyMeResp.status shouldBe HttpStatusCode.OK
                    val keyPrincipal = MiruJson.decodeFromString<PrincipalResponse>(keyMeResp.bodyAsText())
                    keyPrincipal.accountId shouldBe SYSTEM_NOAUTH_ADMIN_ID
                    keyPrincipal.username shouldBe "admin"
                    keyPrincipal.authSource shouldBe AuthSource.API_KEY

                    val prefsAfter =
                        MiruJson.decodeFromString<UserPreferencesResponse>(
                            client
                                .get("/api/v1/auth/me/preferences") { header("X-Api-Key", createdKey.rawKey) }
                                .bodyAsText(),
                        )
                    prefsAfter.timeZone shouldBe "America/New_York"
                    prefsAfter.theme shouldBe "dark"
                }
            }
        }

        test("transition NONE -> LOCAL via MIRU_ADMIN_USERNAME/PASSWORD bootstrap promotes in place") {
            createNoAuthHarness().use { h ->
                h.seedMediaAndHistory()
                val noneService = h.authService(h.authConfig(AuthMode.NONE))
                val noAuthPrincipal = noneService.resolveNoAuthAdmin().shouldBeRight()
                noneService.accountProfiles
                    .updateOwnProfile(noAuthPrincipal, UpdateOwnProfileCommand(displayName = "Bootstrapped Owner"))
                    .shouldBeRight()
                noneService.setLinkedMediaUsers(SYSTEM_NOAUTH_ADMIN_ID, setOf("mu-owner")).shouldBeRight()
                val apiKey =
                    noneService
                        .createApiKey(accountId = SYSTEM_NOAUTH_ADMIN_ID, name = "Bootstrap Key", role = MiruRole.ADMIN)
                        .shouldBeRight()

                val localService =
                    h.authService(
                        h.authConfig(
                            mode = AuthMode.LOCAL,
                            adminUsername = "admin",
                            adminPassword = "Bootstrap-strong-password-123",
                        ),
                    )
                localService.bootstrapAdminIfConfigured().shouldBeRight() shouldBe true
                // Second bootstrap run is a no-op because a login admin now exists.
                localService.bootstrapAdminIfConfigured().shouldBeRight() shouldBe false

                val login = localService.login("admin", "Bootstrap-strong-password-123").shouldBeRight()
                login.principal.accountId shouldBe SYSTEM_NOAUTH_ADMIN_ID
                login.principal.displayName shouldBe "Bootstrapped Owner"
                login.principal.linkedMediaUserIds shouldBe setOf("mu-owner")

                val keyPrincipal = localService.authenticateApiKey(apiKey.rawKey).shouldBeRight()
                keyPrincipal.accountId shouldBe SYSTEM_NOAUTH_ADMIN_ID
                keyPrincipal.username shouldBe "admin"
            }
        }

        test("transition NONE -> OIDC promotes first OIDC admin in place and preserves manual links or keeps AUTO when unlinked") {
            // Case 1: Linked in AUTH_MODE=none -> promoted with MANUAL link mode preserving existing links.
            createNoAuthHarness().use { h ->
                h.seedMediaAndHistory()
                val noneService = h.authService(h.authConfig(AuthMode.NONE))
                val noAuthPrincipal = noneService.resolveNoAuthAdmin().shouldBeRight()
                noneService.accountProfiles
                    .updateOwnProfile(noAuthPrincipal, UpdateOwnProfileCommand(displayName = "SSO Home Admin"))
                    .shouldBeRight()
                noneService.setLinkedMediaUsers(SYSTEM_NOAUTH_ADMIN_ID, setOf("mu-owner")).shouldBeRight()
                val apiKey =
                    noneService
                        .createApiKey(accountId = SYSTEM_NOAUTH_ADMIN_ID, name = "SSO Key", role = MiruRole.ADMIN)
                        .shouldBeRight()

                val oidcConfig = h.authConfig(AuthMode.OIDC)
                val oidcAuthService = h.authService(oidcConfig)
                val oidcClient = h.mockOidcClient("oidc-sub-owner", "owner_sso", "owner@miru.local")
                val emailLinker = EmailMediaUserLinker(h.accountRepo, h.userRepo, oidcConfig, clock = { h.nowMs.get() })
                val oidcService =
                    OidcAuthService(
                        oidcClient = oidcClient,
                        authService = oidcAuthService,
                        accountRepository = h.accountRepo,
                        emailLinker = emailLinker,
                        authConfig = oidcConfig,
                        clock = { h.nowMs.get() },
                    )
                val started = oidcService.startAuthorization().shouldBeRight()
                val callback =
                    oidcService
                        .handleCallback(
                            code = "code-1",
                            state = started.state,
                            txCookie = started.txCookieValue,
                            errorParam = null,
                            errorDescription = null,
                        ).shouldBeRight()
                val principal = callback.loginResult.principal
                principal.accountId shouldBe SYSTEM_NOAUTH_ADMIN_ID
                principal.username shouldBe "owner_sso"
                principal.role shouldBe MiruRole.ADMIN
                principal.authProvider shouldBe "OIDC"
                principal.displayName shouldBe "SSO Home Admin"
                principal.linkedMediaUserIds shouldBe setOf("mu-owner")

                val promotedRow = h.rawAccountRepo.findById(SYSTEM_NOAUTH_ADMIN_ID).shouldBeRight().shouldNotBeNull()
                promotedRow.mediaUserLinkMode shouldBe "MANUAL"
                oidcAuthService.authenticateApiKey(apiKey.rawKey).shouldBeRight().accountId shouldBe SYSTEM_NOAUTH_ADMIN_ID
            }

            // Case 2: Unlinked in AUTH_MODE=none -> promoted to OIDC with AUTO link mode.
            createNoAuthHarness().use { h ->
                val noneService = h.authService(h.authConfig(AuthMode.NONE))
                noneService.resolveNoAuthAdmin().shouldBeRight()

                val oidcConfig = h.authConfig(AuthMode.OIDC)
                val oidcAuthService = h.authService(oidcConfig)
                val oidcClient = h.mockOidcClient("oidc-sub-unlinked", "fresh_sso", "fresh@miru.local")
                val emailLinker = EmailMediaUserLinker(h.accountRepo, h.userRepo, oidcConfig, clock = { h.nowMs.get() })
                val oidcService =
                    OidcAuthService(
                        oidcClient = oidcClient,
                        authService = oidcAuthService,
                        accountRepository = h.accountRepo,
                        emailLinker = emailLinker,
                        authConfig = oidcConfig,
                        clock = { h.nowMs.get() },
                    )
                val started = oidcService.startAuthorization().shouldBeRight()
                val callback =
                    oidcService
                        .handleCallback(
                            code = "code-2",
                            state = started.state,
                            txCookie = started.txCookieValue,
                            errorParam = null,
                            errorDescription = null,
                        ).shouldBeRight()
                callback.loginResult.principal.accountId shouldBe SYSTEM_NOAUTH_ADMIN_ID
                val promotedRow = h.rawAccountRepo.findById(SYSTEM_NOAUTH_ADMIN_ID).shouldBeRight().shouldNotBeNull()
                promotedRow.mediaUserLinkMode shouldBe "AUTO"
            }
        }

        test("transition LOCAL -> NONE -> LOCAL reuses existing admin account and hides unpromoted PROVIDER_NONE in LOCAL") {
            createNoAuthHarness().use { h ->
                h.seedMediaAndHistory()
                val localConfig = h.authConfig(AuthMode.LOCAL)
                val localService = h.authService(localConfig)

                // Create primary admin "alice" and second admin "bob".
                val aliceSetup = localService.setupInitialAdmin("alice", "Alice-strong-password-123").shouldBeRight()
                h.nowMs.addAndGet(5_000L)
                val bobCreated =
                    localService
                        .createAccount(username = "bob", password = "Bob-strong-password-123", role = MiruRole.ADMIN)
                        .shouldBeRight()
                localService.setLinkedMediaUsers(aliceSetup.principal.accountId, setOf("mu-owner")).shouldBeRight()

                // Switch to AUTH_MODE=none: resolves earliest active login admin ("alice") without creating system-noauth-admin.
                val noneConfig = h.authConfig(AuthMode.NONE)
                val noneService = h.authService(noneConfig)
                val resolvedAlice = noneService.resolveNoAuthAdmin().shouldBeRight()
                resolvedAlice.accountId shouldBe aliceSetup.principal.accountId
                resolvedAlice.username shouldBe "alice"
                resolvedAlice.authSource shouldBe AuthSource.NO_AUTH
                resolvedAlice.linkedMediaUserIds shouldBe setOf("mu-owner")
                h.rawAccountRepo.findById(SYSTEM_NOAUTH_ADMIN_ID).shouldBeRight().shouldBeNull()

                // Preferred adminUsername selects "bob" when configured.
                val bobPreferredService = h.authService(h.authConfig(AuthMode.NONE, adminUsername = "bob"))
                bobPreferredService.resolveNoAuthAdmin().shouldBeRight().accountId shouldBe bobCreated.account.id

                // Edits made in AUTH_MODE=none persist when switching back to AUTH_MODE=local, and /me/password stays 409 in NONE.
                testApplication {
                    application { miruModule(config = h.appConfig(noneConfig), auth = AuthRouteDeps(authService = noneService)) }
                    client
                        .patch("/api/v1/auth/me/profile") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateProfileRequest(displayName = "Alice In NoAuth")))
                        }.status shouldBe HttpStatusCode.OK
                    client
                        .post("/api/v1/auth/me/password") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ChangePasswordRequest("Alice-strong-password-123", "New-password-123")))
                        }.status shouldBe HttpStatusCode.Conflict
                }

                // Switch back to LOCAL: alice still logs in with her original password and keeps her displayName.
                val backToLocal = h.authService(localConfig)
                val aliceLogin = backToLocal.login("alice", "Alice-strong-password-123").shouldBeRight()
                aliceLogin.principal.displayName shouldBe "Alice In NoAuth"
                aliceLogin.principal.linkedMediaUserIds shouldBe setOf("mu-owner")

                // If an unpromoted PROVIDER_NONE row also exists in LOCAL mode, listAccounts hides it while its API key stays visible.
                h.rawAccountRepo
                    .insertIfAbsent(
                        AuthAccountRecord(
                            id = SYSTEM_NOAUTH_ADMIN_ID,
                            username = SYSTEM_NOAUTH_ADMIN_USERNAME,
                            usernameNormalized = SYSTEM_NOAUTH_ADMIN_USERNAME,
                            passwordHash = "",
                            role = "ADMIN",
                            disabled = false,
                            authProvider = PROVIDER_NONE,
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                val leftoverKey =
                    backToLocal
                        .createApiKey(accountId = SYSTEM_NOAUTH_ADMIN_ID, name = "Leftover Key", role = MiruRole.ADMIN)
                        .shouldBeRight()

                val listedInLocal = backToLocal.listAccounts().shouldBeRight()
                listedInLocal.map { it.account.id } shouldNotContain SYSTEM_NOAUTH_ADMIN_ID
                val allKeysInLocal = backToLocal.listApiKeys(accountId = null).shouldBeRight()
                allKeysInLocal.map { it.id } shouldContain leftoverKey.record.id
                backToLocal.revokeApiKey(leftoverKey.record.id).shouldBeRight()
            }
        }
    })
