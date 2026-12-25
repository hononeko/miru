package app.hononeko.miru.auth

import app.hononeko.miru.MiruJson
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.cache.invalidatingStats
import app.hononeko.miru.persistence.exposed.ExposedPersonalHighlightsSnapshotRepository
import app.hononeko.miru.persistence.exposed.ExposedWrappedSnapshotRepository
import app.hononeko.miru.analytics.persistence.PersonalHighlightsSnapshotRecord
import app.hononeko.miru.analytics.persistence.WrappedSnapshotRecord
import app.hononeko.miru.analytics.service.PersonalHighlightsService
import app.hononeko.miru.analytics.service.WrappedPatternsService
import app.hononeko.miru.analytics.service.accountViewerScopeKey
import app.hononeko.miru.auth.oidc.OidcAuthService.Companion.PROVIDER_OIDC
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.AuthRateLimitConfig
import app.hononeko.miru.config.CookieSecureMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.OidcConfig
import app.hononeko.miru.config.SecurityConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.AccountListResponse
import app.hononeko.miru.http.AccountResponse
import app.hononeko.miru.http.ActivateUnclaimedProfileRequest
import app.hononeko.miru.http.CreateAccountRequest
import app.hononeko.miru.http.CreateUnclaimedProfileRequest
import app.hononeko.miru.http.LoginRequest
import app.hononeko.miru.http.MergeUnclaimedProfileRequest
import app.hononeko.miru.http.SetLinkedMediaUsersRequest
import app.hononeko.miru.http.UpdateAccountRequest
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_ID
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.model.ApiKeyRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.AuthSessionRecord
import app.hononeko.miru.persistence.model.AvatarMutation
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.isUnclaimed
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.service.EmailMediaUserLinker
import app.hononeko.miru.auth.service.PasswordHasher
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions

private val MINIMAL_PNG_BYTES =
    byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
        0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(),
        0x89.toByte(), 0x00, 0x00, 0x00, 0x0A, 0x49, 0x44, 0x41,
        0x54, 0x78, 0x9C.toByte(), 0x63, 0x00, 0x01, 0x00, 0x00,
        0x05, 0x00, 0x01, 0x0D, 0x0A, 0x2D, 0xB4.toByte(), 0x00,
        0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(),
        0x42, 0x60, 0x82.toByte(),
    )

@Suppress("LongParameterList")
private class UnclaimedTestHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val nowMs: AtomicLong,
    val statsCache: StatsResultCache,
    val wrappedSnapshots: ExposedWrappedSnapshotRepository,
    val highlightsSnapshots: ExposedPersonalHighlightsSnapshotRepository,
    val accountRepo: AuthAccountRepository,
    val sessionRepo: ExposedAuthSessionRepository,
    val apiKeyRepo: ExposedApiKeyRepository,
    val serverRepo: ExposedMediaServerRepository,
    val userRepo: ExposedUserRepository,
    val historyRepo: ExposedPlaybackHistoryRepository,
    val preferencesRepo: ExposedUserPreferencesRepository,
    val emailLinker: EmailMediaUserLinker,
    val verifyCount: AtomicInteger,
    val authService: AuthService,
    val appConfig: AppConfig,
) : AutoCloseable {
    override fun close() {
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createUnclaimedHarness(
    mode: AuthMode = AuthMode.LOCAL,
    allowLocalLogin: Boolean = mode == AuthMode.LOCAL,
    oidcEnabled: Boolean = mode == AuthMode.OIDC,
    autoLinkByEmail: Boolean = oidcEnabled,
): UnclaimedTestHarness {
    val dir = Files.createTempDirectory("miru-unclaimed-test-")
    val dbPath = dir.resolve("miru-unclaimed.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val nowMs = AtomicLong(1_700_000_000_000L)
    val statsCache = StatsResultCache(ttlMs = 60_000L, maxEntries = 100)
    val wrappedSnapshots = ExposedWrappedSnapshotRepository(handle)
    val highlightsSnapshots = ExposedPersonalHighlightsSnapshotRepository(handle)
    val accountRepo =
        ExposedAuthAccountRepository(handle).invalidatingStats(
            cache = statsCache,
            onAccountLinksChanged = { accountId ->
                val key = accountViewerScopeKey(accountId)
                wrappedSnapshots.deleteByViewerScopeKey(key)
                highlightsSnapshots.deleteByViewerScopeKey(key)
            },
        )
    val sessionRepo = ExposedAuthSessionRepository(handle)
    val apiKeyRepo = ExposedApiKeyRepository(handle)
    val serverRepo = ExposedMediaServerRepository(handle)
    val userRepo = ExposedUserRepository(handle)
    val historyRepo = ExposedPlaybackHistoryRepository(handle)
    val preferencesRepo = ExposedUserPreferencesRepository(handle)

    val oidcConfig =
        OidcConfig(
            enabled = oidcEnabled,
            issuerUrl = if (oidcEnabled) "https://idp.example.com" else "",
            clientId = if (oidcEnabled) "miru-client" else "",
            clientSecret = if (oidcEnabled) "miru-secret" else "",
            redirectUri = if (oidcEnabled) "https://miru.local/api/v1/auth/oidc/callback" else "",
            adminGroups = if (oidcEnabled) setOf("admins") else emptySet(),
            userGroups = if (oidcEnabled) setOf("users") else emptySet(),
            autoLinkByEmail = autoLinkByEmail,
        )
    val authConfig =
        AuthConfig(
            mode = mode,
            sessionSecret = "super-secret-session-signing-key-32-chars",
            cookieSecure = CookieSecureMode.NEVER,
            rateLimit = AuthRateLimitConfig(enabled = false),
            oidc = oidcConfig,
            allowLocalLogin = allowLocalLogin,
        )
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 0),
            database = DatabaseConfig.Sqlite(dbPath),
            session = SessionConfig(),
            auth = authConfig,
            security = SecurityConfig(encryptionKey = "test-encryption-key-at-least-32-bytes"),
        )
    val verifyCount = AtomicInteger(0)
    val fastHasher =
        object : PasswordHasher {
            override fun hash(password: String): String = "fake-hash:$password"

            override fun verify(
                password: String,
                encodedHash: String,
            ): Boolean {
                verifyCount.incrementAndGet()
                return encodedHash == "fake-hash:$password"
            }
        }
    val emailLinker =
        EmailMediaUserLinker(
            accountRepository = accountRepo,
            userRepository = userRepo,
            authConfig = authConfig,
            clock = { nowMs.get() },
        )
    val authService =
        AuthService(
            accountRepository = accountRepo,
            sessionRepository = sessionRepo,
            apiKeyRepository = apiKeyRepo,
            userRepository = userRepo,
            passwordHasher = fastHasher,
            authConfig = authConfig,
            clock = { nowMs.get() },
            preferencesRepository = preferencesRepo,
            emailLinker = emailLinker,
            transactionRunner = ExposedTransactionRunner(handle),
        )
    return UnclaimedTestHarness(
        tempDir = dir,
        dbHandle = handle,
        nowMs = nowMs,
        statsCache = statsCache,
        wrappedSnapshots = wrappedSnapshots,
        highlightsSnapshots = highlightsSnapshots,
        accountRepo = accountRepo,
        sessionRepo = sessionRepo,
        apiKeyRepo = apiKeyRepo,
        serverRepo = serverRepo,
        userRepo = userRepo,
        historyRepo = historyRepo,
        preferencesRepo = preferencesRepo,
        emailLinker = emailLinker,
        verifyCount = verifyCount,
        authService = authService,
        appConfig = appConfig,
    )
}

private suspend fun seedServersAndUsers(harness: UnclaimedTestHarness) {
    harness.serverRepo
        .upsert(
            MediaServerRecord(
                id = "srv-plex",
                serverType = "PLEX",
                name = "Home Plex",
                machineId = "mach-plex",
                baseUrl = "http://plex.local:32400",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    harness.serverRepo
        .upsert(
            MediaServerRecord(
                id = "srv-jf",
                serverType = "JELLYFIN",
                name = "Home Jellyfin",
                machineId = "mach-jf",
                baseUrl = "http://jellyfin.local:8096",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    harness.userRepo
        .upsert(
            UserRecord(
                id = "mu-alex-plex",
                serverId = "srv-plex",
                externalUserId = "p-1",
                username = "alex_plex",
                displayName = "Alex P",
                email = "alex@example.com",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    harness.userRepo
        .upsert(
            UserRecord(
                id = "mu-alex-jf",
                serverId = "srv-jf",
                externalUserId = "j-1",
                username = "alex_jf",
                displayName = "Alex J",
                email = "alex@example.com",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    harness.userRepo
        .upsert(
            UserRecord(
                id = "mu-sam-plex",
                serverId = "srv-plex",
                externalUserId = "p-2",
                username = "sam_plex",
                displayName = "Sam P",
                email = "sam@example.com",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
}

private val FOLLOWER_STATE =
    object : LeadershipState {
        private val flow = MutableStateFlow(false).asStateFlow()
        override val isLeader: Boolean = false
        override val state: StateFlow<Boolean> = flow
    }

class UnclaimedProfilesTest :
    FunSpec({
        test("fail-closed security invariants: cannot login, hold session/API key, escalate via PATCH, or block setup") {
            createUnclaimedHarness(mode = AuthMode.LOCAL).use { h ->
                seedServersAndUsers(h)

                // Creating an unclaimed profile before any login account must NOT block first-run setup.
                val unclaimed =
                    h.authService
                        .createUnclaimedProfile(
                            displayName = "Alex",
                            linkedMediaUserIds = listOf("mu-alex-plex", "mu-alex-jf"),
                        ).shouldBeRight()
                unclaimed.account.isUnclaimed() shouldBe true
                unclaimed.account.disabled shouldBe true
                unclaimed.account.role shouldBe "USER"
                unclaimed.account.username shouldStartWith "unclaimed-"
                unclaimed.account.passwordHash shouldBe ""

                h.authService.isSetupRequired().shouldBeRight() shouldBe true
                // No username squatting: a real admin or local user can still take username "alex".
                val setupAdmin =
                    h.authService
                        .setupInitialAdmin("alex", "StrongAdminPass123!")
                        .shouldBeRight()
                setupAdmin.principal.username shouldBe "alex"
                h.authService.isSetupRequired().shouldBeRight() shouldBe false

                // 1. Login attempt against synthetic unclaimed username runs dummy verify (constant-time) and fails.
                val beforeVerify = h.verifyCount.get()
                val loginErr = h.authService.login(unclaimed.account.username, "").shouldBeLeft()
                loginErr.shouldBeInstanceOf<MiruError.Unauthorized>()
                h.verifyCount.get() shouldBe beforeVerify + 1

                // 2. issueSessionForAccount rejects UNCLAIMED.
                h.authService
                    .issueSessionForAccount(unclaimed.account, unclaimed.linkedMediaUserIds)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Unauthorized>()

                // 3. Even if a session row existed in DB for an UNCLAIMED account, authenticateCookie rejects it.
                val rawToken = TokenCrypto.generateToken()
                val signedCookie = TokenCrypto.signSessionToken(rawToken, h.appConfig.auth.sessionSecret)
                h.sessionRepo
                    .insert(
                        AuthSessionRecord(
                            id = "sess-forged",
                            accountId = unclaimed.account.id,
                            tokenHash = TokenCrypto.sha256Hex(rawToken),
                            createdAtMs = h.nowMs.get(),
                            expiresAtMs = h.nowMs.get() + 60_000L,
                            lastSeenAtMs = h.nowMs.get(),
                        ),
                    ).shouldBeRight()
                h.authService
                    .authenticateCookie(signedCookie)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Unauthorized>()

                // 4. Cannot create API key for UNCLAIMED; even if forged in DB, authenticateApiKey rejects it.
                h.authService
                    .createApiKey(unclaimed.account.id, "forged", MiruRole.ADMIN)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Conflict>()
                val (rawKey, prefix) = TokenCrypto.generateApiKey()
                h.apiKeyRepo
                    .insert(
                        ApiKeyRecord(
                            id = "key-forged",
                            accountId = unclaimed.account.id,
                            name = "forged",
                            keyPrefix = prefix,
                            keyHash = TokenCrypto.sha256Hex(rawKey),
                            role = MiruRole.ADMIN.name,
                            createdAtMs = h.nowMs.get(),
                        ),
                    ).shouldBeRight()
                h.authService
                    .authenticateApiKey(rawKey)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Unauthorized>()

                // 5. PATCH cannot promote to ADMIN, enable, set password, or change roleMode on UNCLAIMED.
                h.authService
                    .updateAccount(id = unclaimed.account.id, actingAccountId = setupAdmin.principal.accountId, role = "ADMIN")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Conflict>()
                h.authService
                    .updateAccount(id = unclaimed.account.id, actingAccountId = setupAdmin.principal.accountId, disabled = false)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Conflict>()
                h.authService
                    .updateAccount(
                        id = unclaimed.account.id,
                        actingAccountId = setupAdmin.principal.accountId,
                        password = "NewStrongPassword123!",
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Conflict>()
                h.authService
                    .setMediaUserLinkMode(unclaimed.account.id, MediaUserLinkMode.AUTO)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Conflict>()

                // 6. Profile edits (displayName, avatar) ARE allowed on UNCLAIMED.
                val renamed =
                    h.authService
                        .updateAccount(
                            id = unclaimed.account.id,
                            actingAccountId = setupAdmin.principal.accountId,
                            displayName = "Alex Household",
                        ).shouldBeRight()
                renamed.account.displayName shouldBe "Alex Household"
                renamed.account.isUnclaimed() shouldBe true
                renamed.account.disabled shouldBe true
            }
        }

        test("fraudulent same-email OIDC login cannot hijack media users owned by an UNCLAIMED profile") {
            createUnclaimedHarness(mode = AuthMode.OIDC, allowLocalLogin = false, oidcEnabled = true, autoLinkByEmail = true).use { h ->
                seedServersAndUsers(h)

                val unclaimed =
                    h.authService
                        .createUnclaimedProfile(
                            displayName = "Alex Family",
                            linkedMediaUserIds = listOf("mu-alex-plex", "mu-alex-jf"),
                        ).shouldBeRight()

                // An OIDC user signs in with the exact same verified email ("alex@example.com") in AUTO mode.
                val oidcAccount =
                    AuthAccountRecord(
                        id = "acc-oidc-attacker",
                        username = "alex.sso",
                        usernameNormalized = "alex.sso",
                        email = "alex@example.com",
                        emailVerified = true,
                        passwordHash = "",
                        role = MiruRole.USER.name,
                        disabled = false,
                        authProvider = PROVIDER_OIDC,
                        externalSubject = "sub-123",
                        mediaUserLinkMode = MediaUserLinkMode.AUTO.name,
                        roleMode = RoleMode.AUTO.name,
                        createdAtMs = 2_000L,
                        updatedAtMs = 2_000L,
                    )
                h.accountRepo.insert(oidcAccount).shouldBeRight()

                val linked = h.emailLinker.relink(oidcAccount).shouldBeRight()
                linked.shouldBeEmpty()
                h.emailLinker.relinkAll().shouldBeRight() shouldBe 0
                h.accountRepo.findLinkedMediaUserIds(unclaimed.account.id).shouldBeRight() shouldContainExactlyInAnyOrder
                    listOf("mu-alex-plex", "mu-alex-jf")
            }
        }

        test("HTTP routes: create, unify, activate, merge (LOCAL & OIDC + conflicts), RBAC 403, follower 503, and AUTH_MODE=NONE") {
            createUnclaimedHarness(mode = AuthMode.LOCAL).use { h ->
                seedServersAndUsers(h)
                val adminLogin = h.authService.setupInitialAdmin("admin", "AdminStrongPass123!").shouldBeRight()
                val viewer = h.authService.createAccount("viewer", "ViewerStrongPass123!", role = MiruRole.USER).shouldBeRight()
                val viewerLogin = h.authService.login("viewer", "ViewerStrongPass123!").shouldBeRight()

                testApplication {
                    application {
                        miruModule(config = h.appConfig, auth = AuthRouteDeps(authService = h.authService))
                    }
                    val client = createClient { followRedirects = false }

                    // Scoped USER gets 403 on unclaimed endpoints.
                    client
                        .post("/api/v1/admin/accounts/unclaimed") {
                            cookie(SESSION_COOKIE_NAME, viewerLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(CreateUnclaimedProfileRequest("Nope", listOf("mu-alex-plex"))))
                        }.status shouldBe HttpStatusCode.Forbidden

                    // Validation: empty links & blank displayName -> 400.
                    client
                        .post("/api/v1/admin/accounts/unclaimed") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(CreateUnclaimedProfileRequest("  ", listOf("mu-alex-plex"))))
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .post("/api/v1/admin/accounts/unclaimed") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(CreateUnclaimedProfileRequest("Alex", emptyList())))
                        }.status shouldBe HttpStatusCode.BadRequest

                    // Validation: two media users on same server -> 400.
                    client
                        .post("/api/v1/admin/accounts/unclaimed") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(CreateUnclaimedProfileRequest("Alex", listOf("mu-alex-plex", "mu-sam-plex"))))
                        }.status shouldBe HttpStatusCode.BadRequest

                    // Create Unclaimed profile spanning Plex + Jellyfin -> 201.
                    val createRes =
                        client.post("/api/v1/admin/accounts/unclaimed") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateUnclaimedProfileRequest("Alex Family", listOf("mu-alex-plex", "mu-alex-jf")),
                                ),
                            )
                        }
                    createRes.status shouldBe HttpStatusCode.Created
                    val created = MiruJson.decodeFromString<AccountResponse>(createRes.bodyAsText())
                    created.authProvider shouldBe AuthService.PROVIDER_UNCLAIMED
                    created.displayName shouldBe "Alex Family"
                    created.disabled shouldBe true
                    created.linkedMediaUserIds shouldContainExactlyInAnyOrder listOf("mu-alex-plex", "mu-alex-jf")

                    // Attempting to link an already-claimed media user gives 409 naming displayName, NOT synthetic username.
                    val dupRes =
                        client.post("/api/v1/admin/accounts/unclaimed") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(CreateUnclaimedProfileRequest("Dup", listOf("mu-alex-plex"))))
                        }
                    dupRes.status shouldBe HttpStatusCode.Conflict
                    dupRes.bodyAsText() shouldContain "Alex Family"
                    dupRes.bodyAsText() shouldNotContain "unclaimed-"

                    // ViewerIdentityResolver + StreamsAndUsersService unify both servers under the unclaimed profile.
                    val streamsAndUsers =
                        StreamsAndUsersService(
                            activeSessionRepository = app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository(h.dbHandle),
                            userRepository = h.userRepo,
                            playbackHistoryRepository = h.historyRepo,
                            mediaServerRepository = h.serverRepo,
                            authAccountRepository = h.accountRepo,
                        )
                    val unified =
                        streamsAndUsers.listUsers(adminLogin.principal).shouldBeRight().users.single { it.accountId == created.id }
                    unified.displayName shouldBe "Alex Family"
                    unified.linkedProfiles.map { it.userId } shouldContainExactlyInAnyOrder listOf("mu-alex-plex", "mu-alex-jf")

                    // Activate unclaimed profile into a LOCAL account -> 200.
                    val activateRes =
                        client.post("/api/v1/admin/accounts/${created.id}/activate") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    ActivateUnclaimedProfileRequest(
                                        username = "alex.activated",
                                        password = "ActivatedPass123!",
                                        email = "alex@miru.local",
                                        role = "USER",
                                    ),
                                ),
                            )
                        }
                    activateRes.status shouldBe HttpStatusCode.OK
                    val activated = MiruJson.decodeFromString<AccountResponse>(activateRes.bodyAsText())
                    activated.id shouldBe created.id
                    activated.authProvider shouldBe "LOCAL"
                    activated.disabled shouldBe false
                    activated.username shouldBe "alex.activated"
                    activated.displayName shouldBe "Alex Family"
                    activated.linkedMediaUserIds shouldContainExactlyInAnyOrder listOf("mu-alex-plex", "mu-alex-jf")

                    // Newly activated account can now sign in!
                    client
                        .post("/api/v1/auth/login") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("alex.activated", "ActivatedPass123!")))
                        }.status shouldBe HttpStatusCode.OK

                    // Activating again fails with 409.
                    client
                        .post("/api/v1/admin/accounts/${created.id}/activate") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    ActivateUnclaimedProfileRequest("alex2", "ActivatedPass123!"),
                                ),
                            )
                        }.status shouldBe HttpStatusCode.Conflict

                    // Now test Merge into an OIDC AUTO account with a same-server conflict + avatar carryover + cache invalidation.
                    val unclaimedSam =
                        h.authService
                            .createUnclaimedProfile("Sam Shared", listOf("mu-sam-plex"))
                            .shouldBeRight()
                    h.accountRepo
                        .updateProfile(
                            id = unclaimedSam.account.id,
                            avatar = AvatarMutation.Set(MINIMAL_PNG_BYTES, "image/png", null, 5_000L),
                            updatedAtMs = 5_000L,
                        ).shouldBeRight()
                    val oidcTarget =
                        AuthAccountRecord(
                            id = "acc-oidc-target",
                            username = "sam.sso",
                            usernameNormalized = "sam.sso",
                            email = "sam@example.com",
                            emailVerified = true,
                            passwordHash = "",
                            role = MiruRole.USER.name,
                            disabled = false,
                            authProvider = PROVIDER_OIDC,
                            externalSubject = "sub-sam",
                            mediaUserLinkMode = MediaUserLinkMode.AUTO.name,
                            roleMode = RoleMode.AUTO.name,
                            createdAtMs = 2_000L,
                            updatedAtMs = 2_000L,
                        )
                    h.accountRepo.insert(oidcTarget).shouldBeRight()
                    // Give oidcTarget a conflicting Plex link (move mu-alex-plex to oidcTarget temporarily).
                    h.authService.setLinkedMediaUsers(activated.id, setOf("mu-alex-jf")).shouldBeRight()
                    h.accountRepo.replaceLinkedMediaUserIds(oidcTarget.id, setOf("mu-alex-plex"), 2_000L).shouldBeRight()

                    // Seed snapshots & stats cache to verify invalidation on merge.
                    h.wrappedSnapshots
                        .upsert(
                            WrappedSnapshotRecord(
                                viewerScopeKey = accountViewerScopeKey(oidcTarget.id),
                                utcYear = 2026,
                                timeZoneId = "",
                                detectorVersion = 1,
                                payloadJson = """{"patterns":[]}""",
                                computedAtMs = 1_000L,
                                sourcePlayCount = 1L,
                                sourceMaxStoppedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    h.highlightsSnapshots
                        .upsert(
                            PersonalHighlightsSnapshotRecord(
                                viewerScopeKey = accountViewerScopeKey(oidcTarget.id),
                                windowKey = "2026-evergreen",
                                timeZoneId = "",
                                detectorVersion = 1,
                                payloadJson = """{"window":"evergreen","title":"Evergreen","patterns":[]}""",
                                computedAtMs = 1_000L,
                                sourcePlayCount = 1L,
                                sourceMaxStoppedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()

                    // Merge without replaceConflictingServerLinks -> 409 Conflict naming srv-plex.
                    val conflictRes =
                        client.post("/api/v1/admin/accounts/${unclaimedSam.account.id}/merge") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    MergeUnclaimedProfileRequest(oidcTarget.id, replaceConflictingServerLinks = false),
                                ),
                            )
                        }
                    conflictRes.status shouldBe HttpStatusCode.Conflict
                    conflictRes.bodyAsText() shouldContain "srv-plex"

                    // Merge with replaceConflictingServerLinks = true -> 200, replaces Plex link,
                    // switches OIDC to MANUAL, carries over name & avatar, deletes source.
                    val mergeRes =
                        client.post("/api/v1/admin/accounts/${unclaimedSam.account.id}/merge") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    MergeUnclaimedProfileRequest(oidcTarget.id, replaceConflictingServerLinks = true),
                                ),
                            )
                        }
                    mergeRes.status shouldBe HttpStatusCode.OK
                    val merged = MiruJson.decodeFromString<AccountResponse>(mergeRes.bodyAsText())
                    merged.id shouldBe oidcTarget.id
                    merged.mediaUserLinkMode shouldBe MediaUserLinkMode.MANUAL
                    merged.displayName shouldBe "Sam Shared"
                    merged.hasCustomAvatar shouldBe true
                    merged.linkedMediaUserIds shouldContainExactlyInAnyOrder listOf("mu-sam-plex")
                    h.accountRepo.findById(unclaimedSam.account.id).shouldBeRight().shouldBeNull()
                    h.wrappedSnapshots.find(accountViewerScopeKey(oidcTarget.id), 2026, "").shouldBeRight().shouldBeNull()
                    h.highlightsSnapshots.find(accountViewerScopeKey(oidcTarget.id), "2026-evergreen", "").shouldBeRight().shouldBeNull()

                    // Scoped USER cannot call activate or merge either (403).
                    client
                        .post("/api/v1/admin/accounts/${viewer.account.id}/activate") {
                            cookie(SESSION_COOKIE_NAME, viewerLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ActivateUnclaimedProfileRequest("nope", "ViewerStrongPass123!")))
                        }.status shouldBe HttpStatusCode.Forbidden
                    client
                        .post("/api/v1/admin/accounts/${viewer.account.id}/merge") {
                            cookie(SESSION_COOKIE_NAME, viewerLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(MergeUnclaimedProfileRequest(adminLogin.principal.accountId)))
                        }.status shouldBe HttpStatusCode.Forbidden
                }
            }
        }

        test("AUTH_MODE=NONE allows unclaimed CRUD while blocking local account creation and activation; follower returns 503") {
            createUnclaimedHarness(mode = AuthMode.NONE, allowLocalLogin = false, oidcEnabled = false).use { h ->
                seedServersAndUsers(h)

                testApplication {
                    application {
                        miruModule(config = h.appConfig, auth = AuthRouteDeps(authService = h.authService))
                    }
                    val client = createClient { followRedirects = false }

                    // Creating local account in AUTH_MODE=NONE is blocked with 409.
                    client
                        .post("/api/v1/admin/accounts") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(CreateAccountRequest("localuser", "StrongPass123!")))
                        }.status shouldBe HttpStatusCode.Conflict

                    // Creating, listing, renaming, relinking, and deleting Unclaimed profile works in AUTH_MODE=NONE.
                    val created =
                        MiruJson.decodeFromString<AccountResponse>(
                            client
                                .post("/api/v1/admin/accounts/unclaimed") {
                                    contentType(ContentType.Application.Json)
                                    setBody(MiruJson.encodeToString(CreateUnclaimedProfileRequest("Alex", listOf("mu-alex-plex"))))
                                }.also { it.status shouldBe HttpStatusCode.Created }
                                .bodyAsText(),
                        )

                    val listed =
                        MiruJson.decodeFromString<AccountListResponse>(
                            client.get("/api/v1/admin/accounts").also { it.status shouldBe HttpStatusCode.OK }.bodyAsText(),
                        )
                    listed.accounts.map { it.id } shouldContainExactlyInAnyOrder
                        listOf(SYSTEM_NOAUTH_ADMIN_ID, created.id)

                    client
                        .patch("/api/v1/admin/accounts/${created.id}") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateAccountRequest(displayName = "Alex Renamed")))
                        }.status shouldBe HttpStatusCode.OK

                    client
                        .put("/api/v1/admin/accounts/${created.id}/media-users") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(SetLinkedMediaUsersRequest(setOf("mu-alex-plex", "mu-alex-jf"))))
                        }.status shouldBe HttpStatusCode.OK

                    // Activating in AUTH_MODE=NONE is blocked with 409.
                    client
                        .post("/api/v1/admin/accounts/${created.id}/activate") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ActivateUnclaimedProfileRequest("alex", "StrongPass123!")))
                        }.status shouldBe HttpStatusCode.Conflict

                    client.delete("/api/v1/admin/accounts/${created.id}").status shouldBe HttpStatusCode.NoContent
                }

                // Standby follower returns 503 on unclaimed mutations (and 409 for /activate when LOCAL_LOGIN is disabled).
                testApplication {
                    application {
                        miruModule(
                            config = h.appConfig,
                            serverOptions = HttpServerOptions(leadershipState = FOLLOWER_STATE),
                            auth = AuthRouteDeps(authService = h.authService),
                        )
                    }
                    val client = createClient { followRedirects = false }
                    client
                        .post("/api/v1/admin/accounts/unclaimed") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(CreateUnclaimedProfileRequest("Alex", listOf("mu-alex-plex"))))
                        }.status shouldBe HttpStatusCode.ServiceUnavailable
                    client
                        .post("/api/v1/admin/accounts/any-id/activate") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ActivateUnclaimedProfileRequest("alex", "StrongPass123!")))
                        }.status shouldBe HttpStatusCode.Conflict
                    client
                        .post("/api/v1/admin/accounts/any-id/merge") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(MergeUnclaimedProfileRequest("target-id")))
                        }.status shouldBe HttpStatusCode.ServiceUnavailable
                }
            }

            // Standby follower returns 503 on /activate when LOCAL_LOGIN is enabled and caller is an ADMIN.
            createUnclaimedHarness(mode = AuthMode.LOCAL, allowLocalLogin = true, oidcEnabled = false).use { h ->
                val adminLogin = h.authService.setupInitialAdmin("admin", "AdminStrongPass123!").shouldBeRight()
                testApplication {
                    application {
                        miruModule(
                            config = h.appConfig,
                            serverOptions = HttpServerOptions(leadershipState = FOLLOWER_STATE),
                            auth = AuthRouteDeps(authService = h.authService),
                        )
                    }
                    val client = createClient { followRedirects = false }
                    client
                        .post("/api/v1/admin/accounts/any-id/activate") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ActivateUnclaimedProfileRequest("alex", "StrongPass123!")))
                        }.status shouldBe HttpStatusCode.ServiceUnavailable
                }
            }
        }

        test("nightly wrapped and personal highlights snapshot jobs skip UNCLAIMED accounts") {
            createUnclaimedHarness(mode = AuthMode.LOCAL).use { h ->
                seedServersAndUsers(h)
                val now = h.nowMs.get()
                h.authService.createUnclaimedProfile("Alex Unclaimed", listOf("mu-alex-plex")).shouldBeRight()
                h.historyRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "play-unclaimed-1",
                            serverId = "srv-plex",
                            userId = "mu-alex-plex",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "rk-1",
                                    mediaType = "movie",
                                    title = "Spirited Away",
                                    durationMs = 7_200_000L,
                                ),
                            viewOffsetMs = 6_800_000L,
                            watchedDurationSec = 3_600,
                            pausedDurationSec = 0,
                            completionPercent = 94.4,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "direct_play"),
                            player = PlayerRecord(playerName = "Web"),
                            startedAtMs = now - 7_200_000L,
                            stoppedAtMs = now - 3_600_000L,
                        ),
                    ).shouldBeRight()

                val wrappedPatterns =
                    WrappedPatternsService(
                        analyticsQueryRepository = h.historyRepo,
                        wrappedSnapshotRepository = h.wrappedSnapshots,
                        authAccountRepository = h.accountRepo,
                        userPreferencesRepository = h.preferencesRepo,
                        clock = { now },
                    )
                val highlightsService =
                    PersonalHighlightsService(
                        analyticsQueryRepository = h.historyRepo,
                        snapshotRepository = h.highlightsSnapshots,
                        authAccountRepository = h.accountRepo,
                        userPreferencesRepository = h.preferencesRepo,
                        clock = { now },
                    )

                wrappedPatterns.refreshCurrentYearSnapshots().shouldBeRight() shouldBe "No active accounts to refresh"
                highlightsService.refreshCurrentSnapshots().shouldBeRight() shouldBe "No active accounts to refresh"
            }
        }
    })
