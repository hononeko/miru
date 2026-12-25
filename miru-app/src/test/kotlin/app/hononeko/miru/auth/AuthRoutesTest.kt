package app.hononeko.miru.auth

import app.hononeko.miru.MiruJson
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.AuthRateLimitConfig
import app.hononeko.miru.config.CookieSecureMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.http.AccountListResponse
import app.hononeko.miru.http.AccountResponse
import app.hononeko.miru.http.ApiKeyListResponse
import app.hononeko.miru.http.AuthProvidersResponse
import app.hononeko.miru.http.ChangePasswordRequest
import app.hononeko.miru.http.CreateAccountRequest
import app.hononeko.miru.http.CreateApiKeyRequest
import app.hononeko.miru.http.CreateApiKeyResponse
import app.hononeko.miru.http.LoginRequest
import app.hononeko.miru.http.PrincipalResponse
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.http.RotateApiKeyRequest
import app.hononeko.miru.http.SetLinkedMediaUsersRequest
import app.hononeko.miru.http.SetupAdminRequest
import app.hononeko.miru.http.UpdateAccountRequest
import app.hononeko.miru.http.UpdateUserPreferencesRequest
import app.hononeko.miru.http.UserPreferencesResponse
import app.hononeko.miru.http.respondEither
import app.hononeko.miru.http.shouldBeProblem
import app.hononeko.miru.http.shouldHaveStatus
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.PROVIDER_NONE
import app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_ID
import app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_USERNAME
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.domain.error.MiruError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.request.cookie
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
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthRateLimiter
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.service.UpdateUserPreferencesCommand
import app.hononeko.miru.auth.service.UserPreferences
import app.hononeko.miru.auth.service.LoginResult
import app.hononeko.miru.auth.service.PasswordHasher
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.runtime.AuthRouteDeps

private class TestAuthHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val nowMs: AtomicLong,
    val accountRepo: ExposedAuthAccountRepository,
    val sessionRepo: ExposedAuthSessionRepository,
    val apiKeyRepo: ExposedApiKeyRepository,
    val serverRepo: ExposedMediaServerRepository,
    val userRepo: ExposedUserRepository,
    val preferencesRepo: ExposedUserPreferencesRepository,
    val hasher: PasswordHasher,
    val authService: AuthService,
    val appConfig: AppConfig,
) : AutoCloseable {
    override fun close() {
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createHarness(
    mode: AuthMode = AuthMode.LOCAL,
    sessionSecret: String = "super-secret-session-signing-key-32-chars",
    adminUsername: String? = null,
    adminPassword: String? = null,
    sessionTtlMs: Long = 60_000L,
): TestAuthHarness {
    val dir = Files.createTempDirectory("miru-auth-test-")
    val dbPath = dir.resolve("miru-auth.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val nowMs = AtomicLong(1_000_000L)
    val accountRepo = ExposedAuthAccountRepository(handle)
    val sessionRepo = ExposedAuthSessionRepository(handle)
    val apiKeyRepo = ExposedApiKeyRepository(handle)
    val serverRepo = ExposedMediaServerRepository(handle)
    val userRepo = ExposedUserRepository(handle)
    val preferencesRepo = ExposedUserPreferencesRepository(handle)
    val hasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1))
    val authConfig =
        AuthConfig(
            mode = mode,
            sessionSecret = sessionSecret,
            adminUsername = adminUsername,
            adminPassword = adminPassword,
        )
    val service =
        AuthService(
            accountRepository = accountRepo,
            sessionRepository = sessionRepo,
            apiKeyRepository = apiKeyRepo,
            userRepository = userRepo,
            passwordHasher = hasher,
            authConfig = authConfig,
            sessionTtlMs = sessionTtlMs,
            clock = { nowMs.get() },
            preferencesRepository = preferencesRepo,
        )
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 8080),
            database = DatabaseConfig.Sqlite(dbPath),
            session = SessionConfig(),
            auth = authConfig,
        )
    return TestAuthHarness(
        tempDir = dir,
        dbHandle = handle,
        nowMs = nowMs,
        accountRepo = accountRepo,
        sessionRepo = sessionRepo,
        apiKeyRepo = apiKeyRepo,
        serverRepo = serverRepo,
        userRepo = userRepo,
        preferencesRepo = preferencesRepo,
        hasher = hasher,
        authService = service,
        appConfig = appConfig,
    )
}

private fun extractCookieValue(
    setCookieHeader: String?,
    cookieName: String = SESSION_COOKIE_NAME,
): String? {
    if (setCookieHeader == null) return null
    val prefix = "$cookieName="
    val start = setCookieHeader.indexOf(prefix)
    if (start < 0) return null
    val after = setCookieHeader.substring(start + prefix.length)
    val end = after.indexOf(';')
    return if (end >= 0) after.substring(0, end) else after
}

private suspend fun seedMediaUser(
    harness: TestAuthHarness,
    userId: String = "media-user-1",
    externalUserId: String = "plex-42",
    serverId: String = "srv-1",
    username: String = "plexuser",
) {
    harness.serverRepo
        .upsert(
            MediaServerRecord(
                id = serverId,
                name = if (serverId == "srv-1") "Main Plex" else "Server $serverId",
                serverType = "PLEX",
                machineId = if (serverId == "srv-1") "mach-1" else "mach-$serverId",
                baseUrl = "http://plex.local:32400",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    harness.userRepo
        .upsert(
            UserRecord(
                id = userId,
                serverId = serverId,
                externalUserId = externalUserId,
                username = username,
                displayName = "Plex User",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
}

private fun ApplicationTestBuilder.setupAuthApp(harness: TestAuthHarness) {
    application {
        miruModule(config = harness.appConfig, auth = AuthRouteDeps(authService = harness.authService))
    }
}

/** The role mode of `PATCH /api/v1/admin/accounts/{id}`. The OIDC account starts and ends as a USER in MANUAL mode. */
private suspend fun ApplicationTestBuilder.assertRoleModeUpdates(
    adminLogin: LoginResult,
    bobId: String,
    oidcAccountId: String,
) {
    suspend fun patchAccount(
        id: String,
        body: String,
    ) = client.patch("/api/v1/admin/accounts/$id") {
        cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    // A role and "take it from the groups" contradict each other, and unknown modes are refused
    val contradiction = patchAccount(oidcAccountId, """{"role":"USER","roleMode":"AUTO"}""")
    contradiction.status shouldBe HttpStatusCode.BadRequest
    MiruJson
        .decodeFromString<ProblemDetails>(contradiction.bodyAsText())
        .errors
        .shouldNotBeNull()
        .keys shouldContainExactly setOf("roleMode")
    patchAccount(oidcAccountId, """{"roleMode":"SOMETIMES"}""").status shouldBe HttpStatusCode.BadRequest

    // Local accounts have no groups, and an admin cannot put their own role at risk
    patchAccount(bobId, """{"roleMode":"AUTO"}""").status shouldBe HttpStatusCode.Conflict
    patchAccount(adminLogin.principal.accountId, """{"roleMode":"AUTO"}""").status shouldBe HttpStatusCode.Conflict

    val handedBack = patchAccount(oidcAccountId, """{"roleMode":"AUTO"}""")
    handedBack.status shouldBe HttpStatusCode.OK
    MiruJson.decodeFromString<AccountResponse>(handedBack.bodyAsText()).roleMode shouldBe RoleMode.AUTO

    // MANUAL on its own keeps the role the account has
    val kept = MiruJson.decodeFromString<AccountResponse>(patchAccount(oidcAccountId, """{"roleMode":"MANUAL"}""").bodyAsText())
    kept.role shouldBe MiruRole.USER
    kept.roleMode shouldBe RoleMode.MANUAL
}

class AuthRoutesTest :
    FunSpec({
        test("without an admin, setup stays closed once an account exists, and bootstrapAdminIfConfigured creates the admin") {
            createHarness(adminUsername = "bootadmin", adminPassword = "Boot-password-1234").use { harness ->
                harness.authService.isSetupRequired().shouldBeRight() shouldBe true
                harness.accountRepo
                    .insert(
                        AuthAccountRecord(
                            id = "acc-sso",
                            username = "sso.user",
                            usernameNormalized = "sso.user",
                            passwordHash = "",
                            role = "USER",
                            authProvider = "OIDC",
                            externalSubject = "sub-sso",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                harness.authService.isSetupRequired().shouldBeRight() shouldBe false
                harness.authService.setupInitialAdmin("intruder", "Intruder-password-1").shouldBeLeft()
                harness.accountRepo.countAdmins().shouldBeRight() shouldBe 0L

                harness.authService.bootstrapAdminIfConfigured().shouldBeRight() shouldBe true
                harness.accountRepo.countAdmins().shouldBeRight() shouldBe 1L
            }
        }

        test("bootstrapAdminIfConfigured creates admin idempotently when env credentials are provided") {
            createHarness(adminUsername = "bootadmin", adminPassword = "Boot-password-1234").use { harness ->
                harness.authService.bootstrapAdminIfConfigured().shouldBeRight() shouldBe true
                harness.authService.bootstrapAdminIfConfigured().shouldBeRight() shouldBe false
                harness.authService.isSetupRequired().shouldBeRight() shouldBe false

                val accounts = harness.accountRepo.findAll().shouldBeRight()
                accounts shouldHaveSize 1
                accounts.first().username shouldBe "bootadmin"
                accounts.first().role shouldBe "ADMIN"

                testApplication {
                    setupAuthApp(harness)
                    val providersResp = client.get("/api/v1/auth/providers")
                    providersResp.status shouldBe HttpStatusCode.OK
                    val providers = MiruJson.decodeFromString<AuthProvidersResponse>(providersResp.bodyAsText())
                    providers.authMode shouldBe "local"
                    providers.setupRequired shouldBe false
                    providers.localEnabled shouldBe true
                    providers.oidcEnabled shouldBe false

                    // Removed in favor of /providers
                    client.get("/api/v1/auth/status").status shouldBe HttpStatusCode.NotFound

                    val setupResp =
                        client.post("/api/v1/auth/setup") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(SetupAdminRequest("other", "Another-strong-password-1")))
                        }
                    setupResp.status shouldBe HttpStatusCode.Conflict
                }
            }
        }

        test("first-run setup succeeds once, sets signed HttpOnly SameSite=Lax cookie, and locks afterward") {
            createHarness().use { harness ->
                testApplication {
                    setupAuthApp(harness)

                    val initialProviders =
                        MiruJson.decodeFromString<AuthProvidersResponse>(client.get("/api/v1/auth/providers").bodyAsText())
                    initialProviders.authMode shouldBe "local"
                    initialProviders.setupRequired shouldBe true
                    initialProviders.localEnabled shouldBe true
                    initialProviders.oidcEnabled shouldBe false

                    val setupResponse =
                        client.post("/api/v1/auth/setup") {
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    SetupAdminRequest(
                                        username = "admin",
                                        password = "Admin-strong-password-123",
                                        email = "admin@miru.local",
                                    ),
                                ),
                            )
                        }
                    setupResponse.status shouldBe HttpStatusCode.Created
                    val setCookie = setupResponse.headers[HttpHeaders.SetCookie].shouldNotBeNull()
                    setCookie shouldContain "HttpOnly"
                    setCookie shouldContain "SameSite=Lax"
                    val cookieVal = extractCookieValue(setCookie).shouldNotBeNull()

                    val principal = MiruJson.decodeFromString<PrincipalResponse>(setupResponse.bodyAsText())
                    principal.username shouldBe "admin"
                    principal.role shouldBe MiruRole.ADMIN
                    principal.authSource shouldBe AuthSource.SESSION_COOKIE

                    val meResp =
                        client.get("/api/v1/auth/me") {
                            cookie(SESSION_COOKIE_NAME, cookieVal)
                        }
                    meResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<PrincipalResponse>(meResp.bodyAsText()).accountId shouldBe principal.accountId

                    val secondSetup =
                        client.post("/api/v1/auth/setup") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(SetupAdminRequest("admin2", "Admin2-strong-password-1")))
                        }
                    secondSetup.status shouldBe HttpStatusCode.Conflict
                    secondSetup.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson
                }
            }
        }

        test("enforces password complexity requirements on setup and account creation") {
            createHarness().use { harness ->
                val weakPasswords =
                    listOf(
                        "Short1a",
                        "alllowercase12",
                        "ALLUPPERCASE12",
                        "NoDigitsPasswordHere",
                    )
                for (weak in weakPasswords) {
                    val setupErr = harness.authService.setupInitialAdmin("admin", weak).shouldBeLeft()
                    setupErr.shouldBeInstanceOf<MiruError.ValidationError>().fieldErrors.keys shouldContainExactly setOf("password")
                }

                harness.authService.setupInitialAdmin("admin", "Valid-admin-pass-123").shouldBeRight()
                for (weak in weakPasswords) {
                    val accErr = harness.authService.createAccount("viewer", weak).shouldBeLeft()
                    accErr.shouldBeInstanceOf<MiruError.ValidationError>().fieldErrors.keys shouldContainExactly setOf("password")
                }
            }
        }

        test("accepts usernames, passwords, display names and API key names at their limits, and rejects one past them") {
            createHarness().use { harness ->
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                testApplication {
                    setupAuthApp(harness)

                    suspend fun post(
                        path: String,
                        body: String,
                    ) = client.post(path) {
                        cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }

                    suspend fun patch(
                        path: String,
                        body: String,
                    ) = client.patch(path) {
                        cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }

                    fun account(
                        username: String,
                        password: String = "Valid-pass-123",
                        displayName: String? = null,
                    ) = MiruJson.encodeToString(
                        CreateAccountRequest.serializer(),
                        CreateAccountRequest(username = username, password = password, displayName = displayName),
                    )

                    val minUsername = "u".repeat(AuthService.MIN_USERNAME_LENGTH)
                    val maxUsername = "v".repeat(AuthService.MAX_USERNAME_LENGTH)
                    // Twelve characters, with a lowercase and an uppercase letter and a digit
                    val shortestPassword = "Abcdefghij1k".also { it.length shouldBe AuthService.MIN_PASSWORD_LENGTH }
                    val longestName = "d".repeat(AuthService.MAX_DISPLAY_NAME_LENGTH)
                    post("/api/v1/admin/accounts", account(minUsername)).shouldHaveStatus(HttpStatusCode.Created)
                    post("/api/v1/admin/accounts", account(maxUsername)).shouldHaveStatus(HttpStatusCode.Created)
                    post("/api/v1/admin/accounts", account("pw-user", password = shortestPassword)).shouldHaveStatus(HttpStatusCode.Created)
                    post("/api/v1/admin/accounts", account("named", displayName = longestName)).shouldHaveStatus(HttpStatusCode.Created)

                    val rejectedAccounts =
                        listOf(
                            account("u".repeat(AuthService.MIN_USERNAME_LENGTH - 1)) to "username",
                            account("w".repeat(AuthService.MAX_USERNAME_LENGTH + 1)) to "username",
                            // Trimmed before it is counted
                            account("  ab  ") to "username",
                            account("short-pw", password = shortestPassword.drop(1)) to "password",
                            account("long-name", displayName = longestName + "d") to "displayName",
                        )
                    for ((body, field) in rejectedAccounts) {
                        post("/api/v1/admin/accounts", body).shouldBeProblem(field = field)
                    }

                    patch("/api/v1/auth/me/profile", """{"displayName":"$longestName"}""").shouldHaveStatus()
                    patch("/api/v1/auth/me/profile", """{"displayName":"${longestName}d"}""").shouldBeProblem(field = "displayName")

                    fun apiKey(
                        name: String,
                        expiresAtMs: Long? = null,
                    ) = MiruJson.encodeToString(
                        CreateApiKeyRequest.serializer(),
                        CreateApiKeyRequest(name = name, role = MiruRole.USER, expiresAtMs = expiresAtMs),
                    )
                    val now = harness.nowMs.get()
                    for (body in listOf(apiKey("k"), apiKey("k".repeat(AuthService.MAX_API_KEY_NAME_LENGTH)), apiKey("soon", now + 1))) {
                        post("/api/v1/admin/api-keys", body).shouldHaveStatus(HttpStatusCode.Created)
                    }
                    val rejectedKeys =
                        listOf(
                            apiKey("") to "name",
                            apiKey("   ") to "name",
                            apiKey("k".repeat(AuthService.MAX_API_KEY_NAME_LENGTH + 1)) to "name",
                            apiKey("now", now) to "expiresAtMs",
                            apiKey("never-valid", Long.MIN_VALUE) to "expiresAtMs",
                        )
                    for ((body, field) in rejectedKeys) {
                        post("/api/v1/admin/api-keys", body).shouldBeProblem(field = field)
                    }
                    post("/api/v1/admin/api-keys", """{"name":"k","expiresAtMs":9223372036854775808}""").shouldBeProblem()

                    // A real JSON route, sent without the JSON content type
                    client.post("/api/v1/auth/login") { setBody("""{"username":"admin","password":"Admin-password-123"}""") }
                        .shouldBeProblem(field = HttpHeaders.ContentType)
                }
            }
        }

        test("login validates credentials, rejects disabled accounts, rejects tampered/expired cookies, and supports logout") {
            createHarness(sessionTtlMs = 30_000L).use { harness ->
                val activePass = "Active-strong-password-123"
                val disabledPass = "Disabled-strong-password-123"
                harness.authService.setupInitialAdmin("admin", activePass).shouldBeRight()
                harness.accountRepo
                    .insert(
                        AuthAccountRecord(
                            id = "acc-disabled",
                            username = "locked",
                            usernameNormalized = "locked",
                            passwordHash = harness.hasher.hash(disabledPass),
                            role = "USER",
                            disabled = true,
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                testApplication {
                    setupAuthApp(harness)

                    // Invalid password and unknown user both return 401
                    val badPassResp =
                        client.post("/api/v1/auth/login") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("admin", "wrong-password")))
                        }
                    badPassResp.status shouldBe HttpStatusCode.Unauthorized

                    val unknownUserResp =
                        client.post("/api/v1/auth/login") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("nobody", "wrong-password")))
                        }
                    unknownUserResp.status shouldBe HttpStatusCode.Unauthorized

                    // Disabled account rejected
                    val disabledResp =
                        client.post("/api/v1/auth/login") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("locked", disabledPass)))
                        }
                    disabledResp.status shouldBe HttpStatusCode.Unauthorized

                    // Valid login
                    val loginResp =
                        client.post("/api/v1/auth/login") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("ADMIN", activePass)))
                        }
                    loginResp.status shouldBe HttpStatusCode.OK
                    val cookieVal = extractCookieValue(loginResp.headers[HttpHeaders.SetCookie]).shouldNotBeNull()

                    // Tampered signature rejected before DB lookup
                    val dotIndex = cookieVal.indexOf('.')
                    val sigFirst = cookieVal[dotIndex + 1]
                    val tampered =
                        cookieVal.substring(0, dotIndex + 1) +
                            (if (sigFirst == 'A') 'Z' else 'A') +
                            cookieVal.substring(dotIndex + 2)
                    client
                        .get("/api/v1/auth/me") {
                            cookie(SESSION_COOKIE_NAME, tampered)
                        }.status shouldBe HttpStatusCode.Unauthorized

                    // Unauthenticated /me rejected
                    client.get("/api/v1/auth/me").status shouldBe HttpStatusCode.Unauthorized

                    // Expired session rejected
                    harness.nowMs.addAndGet(31_000L)
                    client
                        .get("/api/v1/auth/me") {
                            cookie(SESSION_COOKIE_NAME, cookieVal)
                        }.status shouldBe HttpStatusCode.Unauthorized

                    // Fresh login then logout invalidates session
                    val loginResp2 =
                        client.post("/api/v1/auth/login") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("admin", activePass)))
                        }
                    loginResp2.status shouldBe HttpStatusCode.OK
                    val cookieVal2 = extractCookieValue(loginResp2.headers[HttpHeaders.SetCookie]).shouldNotBeNull()

                    val logoutResp =
                        client.post("/api/v1/auth/logout") {
                            cookie(SESSION_COOKIE_NAME, cookieVal2)
                        }
                    logoutResp.status shouldBe HttpStatusCode.NoContent
                    logoutResp.headers["Clear-Site-Data"] shouldBe "\"cache\""
                    val clearedHeader = logoutResp.headers[HttpHeaders.SetCookie].shouldNotBeNull()
                    clearedHeader shouldContain "Max-Age=0"

                    client
                        .get("/api/v1/auth/me") {
                            cookie(SESSION_COOKIE_NAME, cookieVal2)
                        }.status shouldBe HttpStatusCode.Unauthorized
                }
            }
        }

        test("links an account to at most one media user on each media server") {
            createHarness().use { harness ->
                seedMediaUser(harness, userId = "mu-alice", externalUserId = "plex-1", username = "alice")
                seedMediaUser(harness, userId = "mu-alice-old", externalUserId = "plex-2", username = "alice_old")
                seedMediaUser(harness, userId = "mu-alice-jf", externalUserId = "jf-1", serverId = "srv-2", username = "alice")
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()

                testApplication {
                    setupAuthApp(harness)

                    suspend fun createAccount(links: Set<String>) =
                        client.post("/api/v1/admin/accounts") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateAccountRequest(
                                        username = "alice",
                                        password = "Alice-password-123",
                                        role = MiruRole.USER,
                                        linkedMediaUserIds = links,
                                    ),
                                ),
                            )
                        }

                    suspend fun setLinks(
                        accountId: String,
                        links: Set<String>,
                    ) = client.put("/api/v1/admin/accounts/$accountId/media-users") {
                        cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(SetLinkedMediaUsersRequest(links)))
                    }

                    // Two users on the same server are refused when creating the account, which isn't created
                    val sameServerCreate = createAccount(setOf("mu-alice", "mu-alice-old"))
                    sameServerCreate.status shouldBe HttpStatusCode.BadRequest
                    val problem = MiruJson.decodeFromString<ProblemDetails>(sameServerCreate.bodyAsText())
                    problem.detail shouldBe "A Miru account can be linked to only one media user on each media server"
                    problem.errors.shouldNotBeNull()["linkedMediaUserIds"] shouldBe
                        "links 'alice' and 'alice_old', who are on the same media server"
                    harness.authService.listAccounts().shouldBeRight().map { it.account.username } shouldContainExactly listOf("admin")

                    // One user on each of two servers is fine
                    val created = createAccount(setOf("mu-alice", "mu-alice-jf"))
                    created.status shouldBe HttpStatusCode.Created
                    val account = MiruJson.decodeFromString<AccountResponse>(created.bodyAsText())
                    account.linkedMediaUserIds.toSet() shouldBe setOf("mu-alice", "mu-alice-jf")

                    // Replacing the links with two users on one server is refused and leaves the links as they were
                    setLinks(account.id, setOf("mu-alice", "mu-alice-old", "mu-alice-jf")).status shouldBe HttpStatusCode.BadRequest
                    harness.authService.listAccounts().shouldBeRight().single { it.account.id == account.id }.linkedMediaUserIds shouldBe
                        setOf("mu-alice", "mu-alice-jf")

                    // Swapping which user on a server is linked works
                    val swapped = setLinks(account.id, setOf("mu-alice-old", "mu-alice-jf"))
                    swapped.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<AccountResponse>(swapped.bodyAsText()).linkedMediaUserIds.toSet() shouldBe
                        setOf("mu-alice-old", "mu-alice-jf")
                }
            }
        }

        test("enforces ADMIN vs USER RBAC, media user linking, and self/last-admin deletion guards") {
            createHarness().use { harness ->
                seedMediaUser(harness, userId = "mu-alice")
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()

                testApplication {
                    setupAuthApp(harness)

                    // Create a USER account linked to mu-alice
                    val createUserResp =
                        client.post("/api/v1/admin/accounts") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateAccountRequest(
                                        username = "alice",
                                        password = "Alice-password-123",
                                        email = "alice@miru.local",
                                        role = MiruRole.USER,
                                        linkedMediaUserIds = setOf("mu-alice"),
                                    ),
                                ),
                            )
                        }
                    createUserResp.status shouldBe HttpStatusCode.Created
                    val createdAlice = MiruJson.decodeFromString<AccountResponse>(createUserResp.bodyAsText())
                    createdAlice.linkedMediaUserIds shouldContainExactly listOf("mu-alice")

                    // Unknown media user returns 404
                    val missingLinkResp =
                        client.put("/api/v1/admin/accounts/${createdAlice.id}/media-users") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(SetLinkedMediaUsersRequest(setOf("missing-user"))))
                        }
                    missingLinkResp.status shouldBe HttpStatusCode.NotFound

                    // Log in as USER alice
                    val aliceLogin =
                        client.post("/api/v1/auth/login") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("alice", "Alice-password-123")))
                        }
                    val aliceCookie = extractCookieValue(aliceLogin.headers[HttpHeaders.SetCookie]).shouldNotBeNull()

                    // USER can access /auth/me, denied on /admin/*
                    val aliceMeResp =
                        client.get("/api/v1/auth/me") {
                            cookie(SESSION_COOKIE_NAME, aliceCookie)
                        }
                    aliceMeResp.status shouldBe HttpStatusCode.OK
                    val alicePrincipalBody = MiruJson.decodeFromString<PrincipalResponse>(aliceMeResp.bodyAsText())
                    alicePrincipalBody.role shouldBe MiruRole.USER
                    alicePrincipalBody.linkedMediaUserIds shouldContainExactly listOf("mu-alice")

                    val forbiddenAdminResp =
                        client.get("/api/v1/admin/accounts") {
                            cookie(SESSION_COOKIE_NAME, aliceCookie)
                        }
                    forbiddenAdminResp.status shouldBe HttpStatusCode.Forbidden
                    forbiddenAdminResp.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson

                    // MiruPrincipal scoping helpers
                    val adminPrincipal = adminLogin.principal
                    adminPrincipal.isAdmin() shouldBe true
                    adminPrincipal.requireAdmin().shouldBeRight()
                    adminPrincipal.canAccessMediaUser("any-user") shouldBe true
                    adminPrincipal.requireMediaUserAccess("any-user").shouldBeRight()

                    val userPrincipal =
                        MiruPrincipal(
                            accountId = createdAlice.id,
                            username = "alice",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("mu-alice"),
                        )
                    userPrincipal.isAdmin() shouldBe false
                    userPrincipal.requireAdmin().shouldBeLeft()
                    userPrincipal.canAccessMediaUser("mu-alice") shouldBe true
                    userPrincipal.requireMediaUserAccess("mu-alice").shouldBeRight()
                    userPrincipal.canAccessMediaUser("mu-bob") shouldBe false
                    userPrincipal.requireMediaUserAccess("mu-bob").shouldBeLeft()

                    // Admin cannot delete self (last admin check too)
                    client
                        .delete("/api/v1/admin/accounts/${adminLogin.principal.accountId}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.Conflict

                    // Replace links to empty, list accounts, and delete USER account
                    val clearLinksResp =
                        client.put("/api/v1/admin/accounts/${createdAlice.id}/media-users") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(SetLinkedMediaUsersRequest(emptySet())))
                        }
                    clearLinksResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<AccountResponse>(clearLinksResp.bodyAsText()).linkedMediaUserIds shouldHaveSize 0

                    val listResp =
                        client.get("/api/v1/admin/accounts") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    listResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<AccountListResponse>(listResp.bodyAsText()).accounts shouldHaveSize 2

                    client
                        .delete("/api/v1/admin/accounts/${createdAlice.id}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.NoContent
                }
            }
        }

        test("API keys support X-Api-Key and Bearer auth, role clamping, expiration, revocation, and secret redaction") {
            createHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                val userAccount =
                    harness.authService
                        .createAccount(
                            username = "viewer",
                            password = "Viewer-password-123",
                            role = MiruRole.USER,
                        ).shouldBeRight()

                testApplication {
                    setupAuthApp(harness)

                    // Create ADMIN API key for admin account
                    val createAdminKeyResp =
                        client.post("/api/v1/admin/api-keys") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateApiKeyRequest(
                                        name = "Automation Key",
                                        role = MiruRole.ADMIN,
                                        expiresAtMs = harness.nowMs.get() + 10_000L,
                                    ),
                                ),
                            )
                        }
                    createAdminKeyResp.status shouldBe HttpStatusCode.Created
                    val createdAdminKey = MiruJson.decodeFromString<CreateApiKeyResponse>(createAdminKeyResp.bodyAsText())
                    createdAdminKey.rawKey shouldStartWith "miru_"
                    createdAdminKey.apiKey.keyPrefix shouldBe createdAdminKey.rawKey.take(12)

                    // Creating an ADMIN key on a USER account is rejected at creation time (MRU-193)
                    val createEscalatedKeyResp =
                        client.post("/api/v1/admin/api-keys") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateApiKeyRequest(
                                        accountId = userAccount.account.id,
                                        name = "Escalated Viewer Key",
                                        role = MiruRole.ADMIN,
                                    ),
                                ),
                            )
                        }
                    createEscalatedKeyResp.status shouldBe HttpStatusCode.BadRequest

                    // Creating a USER key on a USER account succeeds
                    val createClampedKeyResp =
                        client.post("/api/v1/admin/api-keys") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateApiKeyRequest(
                                        accountId = userAccount.account.id,
                                        name = "Viewer Key",
                                        role = MiruRole.USER,
                                    ),
                                ),
                            )
                        }
                    createClampedKeyResp.status shouldBe HttpStatusCode.Created
                    val clampedKey = MiruJson.decodeFromString<CreateApiKeyResponse>(createClampedKeyResp.bodyAsText())

                    // List keys must never contain raw keys or key hashes
                    val listKeysResp =
                        client.get("/api/v1/admin/api-keys") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    listKeysResp.status shouldBe HttpStatusCode.OK
                    val listBody = listKeysResp.bodyAsText()
                    listBody shouldNotContain createdAdminKey.rawKey
                    listBody shouldNotContain clampedKey.rawKey
                    val listedKeys = MiruJson.decodeFromString<ApiKeyListResponse>(listBody).apiKeys
                    listedKeys shouldHaveSize 2

                    // Authenticate with X-Api-Key
                    val meWithHeader =
                        client.get("/api/v1/auth/me") {
                            header("X-Api-Key", createdAdminKey.rawKey)
                        }
                    meWithHeader.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<PrincipalResponse>(meWithHeader.bodyAsText()).authSource shouldBe AuthSource.API_KEY

                    // Authenticate with Authorization: Bearer
                    val adminWithBearer =
                        client.get("/api/v1/admin/accounts") {
                            header(HttpHeaders.Authorization, "Bearer ${createdAdminKey.rawKey}")
                        }
                    adminWithBearer.status shouldBe HttpStatusCode.OK

                    // Clamped USER key can call /auth/me (as USER) but gets 403 on /admin/accounts
                    val clampedMe =
                        client.get("/api/v1/auth/me") {
                            header("X-Api-Key", clampedKey.rawKey)
                        }
                    clampedMe.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<PrincipalResponse>(clampedMe.bodyAsText()).role shouldBe MiruRole.USER

                    client
                        .get("/api/v1/admin/accounts") {
                            header(HttpHeaders.Authorization, "Bearer ${clampedKey.rawKey}")
                        }.status shouldBe HttpStatusCode.Forbidden

                    // Revoke clamped key -> 401 afterward
                    client
                        .delete("/api/v1/admin/api-keys/${clampedKey.apiKey.id}") {
                            header("X-Api-Key", createdAdminKey.rawKey)
                        }.status shouldBe HttpStatusCode.NoContent

                    client
                        .get("/api/v1/auth/me") {
                            header("X-Api-Key", clampedKey.rawKey)
                        }.status shouldBe HttpStatusCode.Unauthorized

                    // Advance clock past admin key expiry -> 401
                    harness.nowMs.addAndGet(15_000L)
                    client
                        .get("/api/v1/auth/me") {
                            header("X-Api-Key", createdAdminKey.rawKey)
                        }.status shouldBe HttpStatusCode.Unauthorized
                }
            }
        }

        test("API key creation supports preset intervals, rejects past and ambiguous expirations, and enforces EXPIRED cutoff") {
            createHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                val baseNow = harness.nowMs.get()
                val dayMs = AuthService.MILLIS_PER_DAY

                testApplication {
                    setupAuthApp(harness)

                    val presets =
                        listOf(
                            "7d" to baseNow + 7L * dayMs,
                            "30d" to baseNow + 30L * dayMs,
                            "90d" to baseNow + 90L * dayMs,
                            "365d" to baseNow + 365L * dayMs,
                            "never" to null,
                        )

                    for ((preset, expectedExpiry) in presets) {
                        val resp =
                            client.post("/api/v1/admin/api-keys") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody(
                                    MiruJson.encodeToString(
                                        CreateApiKeyRequest(
                                            name = "Key-$preset",
                                            role = MiruRole.USER,
                                            expiresIn = preset,
                                        ),
                                    ),
                                )
                            }
                        resp.status shouldBe HttpStatusCode.Created
                        val created = MiruJson.decodeFromString<CreateApiKeyResponse>(resp.bodyAsText())
                        created.apiKey.expiresAtMs shouldBe expectedExpiry
                    }

                    // Reject past or equal expiresAtMs with 400 ValidationError
                    val pastResp =
                        client.post("/api/v1/admin/api-keys") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateApiKeyRequest(
                                        name = "Past Key",
                                        role = MiruRole.USER,
                                        expiresAtMs = baseNow,
                                    ),
                                ),
                            )
                        }
                    pastResp.status shouldBe HttpStatusCode.BadRequest
                    val pastProblem = MiruJson.decodeFromString<ProblemDetails>(pastResp.bodyAsText())
                    pastProblem.status shouldBe 400
                    pastProblem.errors.shouldNotBeNull().keys shouldContainExactly setOf("expiresAtMs")

                    // Reject expiresAtMs together with expiresIn, even when the preset means no expiration
                    for (preset in listOf("30d", "never")) {
                        val bothResp =
                            client.post("/api/v1/admin/api-keys") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody(
                                    MiruJson.encodeToString(
                                        CreateApiKeyRequest(
                                            name = "Both",
                                            role = MiruRole.USER,
                                            expiresAtMs = baseNow + dayMs,
                                            expiresIn = preset,
                                        ),
                                    ),
                                )
                            }
                        bothResp.status shouldBe HttpStatusCode.BadRequest
                        MiruJson
                            .decodeFromString<ProblemDetails>(bothResp.bodyAsText())
                            .errors
                            .shouldNotBeNull() shouldBe mapOf("expiresAtMs" to "must not be combined with expiresIn")
                    }

                    // Reject unknown expiresIn preset with 400 ValidationError
                    val badPresetResp =
                        client.post("/api/v1/admin/api-keys") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateApiKeyRequest(
                                        name = "Bad Preset Key",
                                        role = MiruRole.USER,
                                        expiresIn = "14d",
                                    ),
                                ),
                            )
                        }
                    badPresetResp.status shouldBe HttpStatusCode.BadRequest
                    val badPresetProblem = MiruJson.decodeFromString<ProblemDetails>(badPresetResp.bodyAsText())
                    badPresetProblem.status shouldBe 400
                    badPresetProblem.errors.shouldNotBeNull().keys shouldContainExactly setOf("expiresIn")

                    // Verify exact boundary expiration: valid at expiresAtMs - 1, rejected at expiresAtMs
                    val shortResp =
                        client.post("/api/v1/admin/api-keys") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateApiKeyRequest(
                                        name = "Boundary Key",
                                        role = MiruRole.USER,
                                        expiresAtMs = baseNow + 5_000L,
                                    ),
                                ),
                            )
                        }
                    val boundaryKey = MiruJson.decodeFromString<CreateApiKeyResponse>(shortResp.bodyAsText())

                    harness.nowMs.set(baseNow + 4_999L)
                    client
                        .get("/api/v1/auth/me") {
                            header("X-Api-Key", boundaryKey.rawKey)
                        }.status shouldBe HttpStatusCode.OK

                    harness.nowMs.set(baseNow + 5_000L)
                    val expiredAuth =
                        client.get("/api/v1/auth/me") {
                            header("X-Api-Key", boundaryKey.rawKey)
                        }
                    expiredAuth.status shouldBe HttpStatusCode.Unauthorized
                    MiruJson.decodeFromString<ProblemDetails>(expiredAuth.bodyAsText()).detail shouldContain "expired"
                }
            }
        }

        test("rotates active and expired API keys, revokes old secrets, and enforces validation & conflict rules") {
            createHarness().use { harness ->
                testApplication {
                    application {
                        miruModule(config = harness.appConfig, auth = AuthRouteDeps(authService = harness.authService))
                    }

                    val baseNow = harness.nowMs.get()
                    val dayMs = 86_400_000L

                    val adminLogin = harness.authService.setupInitialAdmin("admin", "AdminSecret123!").shouldBeRight()
                    val viewer =
                        harness.authService
                            .createAccount(username = "viewer", password = "ViewerSecret123!", role = MiruRole.USER)
                            .shouldBeRight()
                    val viewerLogin = harness.authService.login("viewer", "ViewerSecret123!").shouldBeRight()

                    // Create an active ADMIN key and an expiring USER key at distinct timestamps
                    val activeKey =
                        harness.authService
                            .createApiKey(
                                accountId = adminLogin.principal.accountId,
                                name = "Grafana",
                                role = MiruRole.ADMIN,
                                expiresIn = "30d",
                            ).shouldBeRight()
                    harness.nowMs.set(baseNow + 1_000L)
                    val expiringKey =
                        harness.authService
                            .createApiKey(
                                accountId = viewer.account.id,
                                name = "Kometa",
                                role = MiruRole.USER,
                                expiresAtMs = baseNow + 5_000L,
                            ).shouldBeRight()

                    // Unauthenticated and non-admin callers are rejected
                    client.post("/api/v1/admin/api-keys/${activeKey.record.id}/rotate").status shouldBe
                        HttpStatusCode.Unauthorized
                    client
                        .post("/api/v1/admin/api-keys/${activeKey.record.id}/rotate") {
                            cookie(SESSION_COOKIE_NAME, viewerLogin.signedToken)
                        }.status shouldBe HttpStatusCode.Forbidden

                    // Non-existent key -> 404
                    client
                        .post("/api/v1/admin/api-keys/does-not-exist/rotate") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(RotateApiKeyRequest(expiresIn = "30d")))
                        }.status shouldBe HttpStatusCode.NotFound

                    // Invalid expiration -> 400 ValidationError
                    val badRotateResp =
                        client.post("/api/v1/admin/api-keys/${activeKey.record.id}/rotate") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    RotateApiKeyRequest(expiresAtMs = baseNow - 1L),
                                ),
                            )
                        }
                    badRotateResp.status shouldBe HttpStatusCode.BadRequest
                    MiruJson
                        .decodeFromString<ProblemDetails>(badRotateResp.bodyAsText())
                        .errors
                        .shouldNotBeNull() shouldBe mapOf("expiresAtMs" to "must be in the future")

                    // Rotate active key -> 201 Created, new rawKey works, old rawKey immediately 401
                    harness.nowMs.set(baseNow + 2_000L)
                    val rotateActiveResp =
                        client.post("/api/v1/admin/api-keys/${activeKey.record.id}/rotate") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(RotateApiKeyRequest(expiresIn = "90d")))
                        }
                    rotateActiveResp.status shouldBe HttpStatusCode.Created
                    val rotatedActive = MiruJson.decodeFromString<CreateApiKeyResponse>(rotateActiveResp.bodyAsText())
                    rotatedActive.apiKey.id shouldNotBe activeKey.record.id
                    rotatedActive.apiKey.name shouldBe "Grafana"
                    rotatedActive.apiKey.role shouldBe MiruRole.ADMIN
                    rotatedActive.apiKey.accountId shouldBe adminLogin.principal.accountId
                    rotatedActive.apiKey.expiresAtMs shouldBe (baseNow + 2_000L + 90L * dayMs)
                    rotatedActive.rawKey shouldNotBe activeKey.rawKey

                    client
                        .get("/api/v1/auth/me") { header("X-Api-Key", activeKey.rawKey) }
                        .status shouldBe HttpStatusCode.Unauthorized
                    client
                        .get("/api/v1/auth/me") { header("X-Api-Key", rotatedActive.rawKey) }
                        .status shouldBe HttpStatusCode.OK

                    // Rotating an already-revoked key -> 409 Conflict
                    client
                        .post("/api/v1/admin/api-keys/${activeKey.record.id}/rotate") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(RotateApiKeyRequest()))
                        }.status shouldBe HttpStatusCode.Conflict

                    // Advance past expiringKey's expiration and rotate the expired key (empty body -> never expires)
                    harness.nowMs.set(baseNow + 10_000L)
                    client
                        .get("/api/v1/auth/me") { header("X-Api-Key", expiringKey.rawKey) }
                        .status shouldBe HttpStatusCode.Unauthorized

                    val rotateExpiredResp =
                        client.post("/api/v1/admin/api-keys/${expiringKey.record.id}/rotate") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    rotateExpiredResp.status shouldBe HttpStatusCode.Created
                    val rotatedExpired = MiruJson.decodeFromString<CreateApiKeyResponse>(rotateExpiredResp.bodyAsText())
                    rotatedExpired.apiKey.name shouldBe "Kometa"
                    rotatedExpired.apiKey.role shouldBe MiruRole.USER
                    rotatedExpired.apiKey.accountId shouldBe viewer.account.id
                    rotatedExpired.apiKey.expiresAtMs shouldBe null

                    client
                        .get("/api/v1/auth/me") { header("X-Api-Key", rotatedExpired.rawKey) }
                        .status shouldBe HttpStatusCode.OK

                    // Verify newest-first ordering with all revoked keys at the bottom
                    val listed =
                        MiruJson
                            .decodeFromString<ApiKeyListResponse>(
                                client
                                    .get("/api/v1/admin/api-keys") {
                                        cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                    }.bodyAsText(),
                            ).apiKeys
                    listed.map { it.id } shouldContainExactly
                        listOf(
                            rotatedExpired.apiKey.id,
                            rotatedActive.apiKey.id,
                            expiringKey.record.id,
                            activeKey.record.id,
                        )

                    // Disabled owner account cannot rotate its key -> 409 Conflict
                    harness.authService
                        .updateAccount(
                            id = viewer.account.id,
                            actingAccountId = adminLogin.principal.accountId,
                            disabled = true,
                        ).shouldBeRight()
                    client
                        .post("/api/v1/admin/api-keys/${rotatedExpired.apiKey.id}/rotate") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(RotateApiKeyRequest(expiresIn = "7d")))
                        }.status shouldBe HttpStatusCode.Conflict
                }
            }
        }

        test("AUTH_MODE=none resolves a persisted NO_AUTH admin and system endpoints remain unauthenticated") {
            createHarness(mode = AuthMode.NONE, sessionSecret = "").use { harness ->
                testApplication {
                    application {
                        miruModule(config = harness.appConfig, auth = AuthRouteDeps(authService = harness.authService))
                        routing {
                            requireAdmin {
                                get("/test/protected") {
                                    call.respondEither(call.requireMiruPrincipal().map { it.username })
                                }
                            }
                        }
                    }

                    client.get("/healthz").status shouldBe HttpStatusCode.OK
                    client.get("/readyz").status shouldBe HttpStatusCode.OK
                    client.get("/api/v1/openapi.yaml").status shouldBe HttpStatusCode.OK

                    val meResp = client.get("/api/v1/auth/me")
                    meResp.status shouldBe HttpStatusCode.OK
                    val principal = MiruJson.decodeFromString<PrincipalResponse>(meResp.bodyAsText())
                    principal.accountId shouldBe SYSTEM_NOAUTH_ADMIN_ID
                    principal.role shouldBe MiruRole.ADMIN
                    principal.authSource shouldBe AuthSource.NO_AUTH
                    principal.authProvider shouldBe PROVIDER_NONE

                    val adminResp = client.get("/api/v1/admin/accounts")
                    adminResp.status shouldBe HttpStatusCode.OK

                    val customResp = client.get("/test/protected")
                    customResp.status shouldBe HttpStatusCode.OK
                    customResp.bodyAsText() shouldContain SYSTEM_NOAUTH_ADMIN_USERNAME
                }
            }

            // Also verify system endpoints are unauthenticated when AUTH_MODE=local
            createHarness(mode = AuthMode.LOCAL).use { harness ->
                testApplication {
                    setupAuthApp(harness)
                    client.get("/healthz").status shouldBe HttpStatusCode.OK
                    client.get("/readyz").status shouldBe HttpStatusCode.OK
                    client.get("/api/v1/openapi.yaml").status shouldBe HttpStatusCode.OK
                }
            }
        }

        test("redacts secrets from toString(), AuthConfig, persistence records, DTOs, and error responses") {
            createHarness(adminUsername = "admin", adminPassword = "Top-secret-password-999").use { harness ->
                val rawPassword = "User-super-secret-password1"
                val created =
                    harness.authService
                        .createAccount(username = "secretcheck", password = rawPassword, role = MiruRole.ADMIN)
                        .shouldBeRight()
                val login = harness.authService.login("secretcheck", rawPassword).shouldBeRight()
                val apiKey =
                    harness.authService
                        .createApiKey(accountId = created.account.id, name = "Key", role = MiruRole.ADMIN)
                        .shouldBeRight()

                val authConfigText = harness.appConfig.auth.toString()
                authConfigText shouldNotContain "Top-secret-password-999"
                authConfigText shouldNotContain harness.appConfig.auth.sessionSecret

                val accountRecordText = created.account.toString()
                accountRecordText shouldNotContain created.account.passwordHash
                accountRecordText shouldNotContain rawPassword

                val sessionRecords = harness.sessionRepo.findByTokenHash(TokenCrypto.sha256Hex("nonexistent"))
                sessionRecords.shouldBeRight().shouldBeNull()

                val loginText = login.toString()
                loginText shouldNotContain login.signedToken

                val apiKeyText = apiKey.toString()
                apiKeyText shouldNotContain apiKey.rawKey
                apiKeyText shouldNotContain apiKey.record.keyHash

                val setupDto = SetupAdminRequest("u", rawPassword)
                setupDto.toString() shouldNotContain rawPassword
                LoginRequest("u", rawPassword).toString() shouldNotContain rawPassword
                CreateAccountRequest("u", rawPassword).toString() shouldNotContain rawPassword

                testApplication {
                    setupAuthApp(harness)
                    val badAuth =
                        client.get("/api/v1/auth/me") {
                            header("X-Api-Key", "miru_wrong_secret_key_value")
                        }
                    badAuth.status shouldBe HttpStatusCode.Unauthorized
                    val problem = MiruJson.decodeFromString<ProblemDetails>(badAuth.bodyAsText())
                    problem.status shouldBe 401
                    badAuth.bodyAsText() shouldNotContain "miru_wrong_secret_key_value"
                }
            }
        }

        test("/api/v1/auth/me and /login include proxy avatarUrl when linked user has thumbUrl and null otherwise") {
            createHarness().use { harness ->
                harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            name = "Main Plex",
                            serverType = "PLEX",
                            machineId = "mach-1",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "media-no-thumb",
                            serverId = "srv-1",
                            externalUserId = "plex-10",
                            username = "nothumb",
                            thumbUrl = null,
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "media-no-thumb-bob",
                            serverId = "srv-1",
                            externalUserId = "plex-12",
                            username = "nothumb-bob",
                            thumbUrl = null,
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                // On a second server: an account has one media user per server
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-2",
                            name = "Second Plex",
                            serverType = "PLEX",
                            machineId = "mach-2",
                            baseUrl = "http://plex2.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "media-with-thumb",
                            serverId = "srv-2",
                            externalUserId = "plex-11",
                            username = "withthumb",
                            thumbUrl = "https://plex.tv/users/secret-hash/avatar?X-Plex-Token=leak",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val aliceCreated =
                    harness.authService
                        .createAccount(
                            username = "alice",
                            password = "Alice-strong-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("media-no-thumb", "media-with-thumb"),
                        ).shouldBeRight()
                val aliceWithAvatar =
                    harness.authService
                        .uploadAccountAvatar(
                            id = aliceCreated.account.id,
                            bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D),
                            declaredContentType = "image/png",
                        ).shouldBeRight()
                harness.authService
                    .createAccount(
                        username = "bob",
                        password = "Bob-strong-password-123",
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf("media-no-thumb-bob"),
                    ).shouldBeRight()

                testApplication {
                    setupAuthApp(harness)

                    // Account with its own avatar gets its versioned proxy avatarUrl (never raw Plex URL/token)
                    val aliceLogin =
                        client.post("/api/v1/auth/login") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("alice", "Alice-strong-password-123")))
                        }
                    aliceLogin.status shouldBe HttpStatusCode.OK
                    val aliceLoginBody = aliceLogin.bodyAsText()
                    aliceLoginBody shouldNotContain "plex.tv"
                    aliceLoginBody shouldNotContain "secret-hash"
                    MiruJson.decodeFromString<PrincipalResponse>(aliceLoginBody).avatarUrl shouldBe
                        "/api/v1/users/${aliceCreated.account.id}/avatar?v=${aliceWithAvatar.account.avatarUpdatedAtMs}"

                    val aliceCookie = extractCookieValue(aliceLogin.headers[HttpHeaders.SetCookie]).shouldNotBeNull()
                    val aliceMe =
                        client.get("/api/v1/auth/me") {
                            cookie(SESSION_COOKIE_NAME, aliceCookie)
                        }
                    aliceMe.status shouldBe HttpStatusCode.OK
                    val aliceMeBody = aliceMe.bodyAsText()
                    aliceMeBody shouldNotContain "plex.tv"
                    MiruJson.decodeFromString<PrincipalResponse>(aliceMeBody).avatarUrl shouldBe
                        "/api/v1/users/${aliceCreated.account.id}/avatar?v=${aliceWithAvatar.account.avatarUpdatedAtMs}"

                    // User whose linked user has no thumbUrl gets null avatarUrl
                    val bobLogin =
                        client.post("/api/v1/auth/login") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("bob", "Bob-strong-password-123")))
                        }
                    val bobCookie = extractCookieValue(bobLogin.headers[HttpHeaders.SetCookie]).shouldNotBeNull()
                    val bobMe =
                        client.get("/api/v1/auth/me") {
                            cookie(SESSION_COOKIE_NAME, bobCookie)
                        }
                    bobMe.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<PrincipalResponse>(bobMe.bodyAsText()).avatarUrl.shouldBeNull()

                    // Unlinked admin gets null avatarUrl
                    val adminLogin =
                        client.post("/api/v1/auth/login") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("admin", "Admin-strong-password-123")))
                        }
                    val adminCookie = extractCookieValue(adminLogin.headers[HttpHeaders.SetCookie]).shouldNotBeNull()
                    val adminMe =
                        client.get("/api/v1/auth/me") {
                            cookie(SESSION_COOKIE_NAME, adminCookie)
                        }
                    adminMe.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<PrincipalResponse>(adminMe.bodyAsText()).avatarUrl.shouldBeNull()
                }
            }
        }

        test("GET and PUT /api/v1/auth/me/preferences return defaults, persist per-account updates, and validate fields") {
            createHarness(adminUsername = "admin", adminPassword = "Admin-strong-password-1").use { harness ->
                harness.authService.bootstrapAdminIfConfigured().shouldBeRight()
                val adminLogin = harness.authService.login("admin", "Admin-strong-password-1").shouldBeRight()
                harness.authService
                    .createAccount(
                        username = "viewer",
                        password = "Viewer-strong-password-1",
                        role = MiruRole.USER,
                    ).shouldBeRight()
                val viewerLogin = harness.authService.login("viewer", "Viewer-strong-password-1").shouldBeRight()

                testApplication {
                    setupAuthApp(harness)

                    // Unauthenticated -> 401 Problem Details
                    client.get("/api/v1/auth/me/preferences").status shouldBe HttpStatusCode.Unauthorized
                    val unauthPut =
                        client.put("/api/v1/auth/me/preferences") {
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    UpdateUserPreferencesRequest(
                                        theme = "dark",
                                        palette = "oled-cobalt",
                                        timeFormat = "12h",
                                        dateFormat = "mdy",
                                        defaultStatsRange = "7d",
                                        relativeTimestamps = false,
                                    ),
                                ),
                            )
                        }
                    unauthPut.status shouldBe HttpStatusCode.Unauthorized

                    // Initial GET returns defaults
                    val initialAdmin =
                        client.get("/api/v1/auth/me/preferences") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    initialAdmin.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<UserPreferencesResponse>(initialAdmin.bodyAsText()) shouldBe
                        UserPreferencesResponse(
                            theme = "system",
                            palette = "hononeko",
                            timeFormat = "24h",
                            dateFormat = "iso",
                            defaultStatsRange = "30d",
                            relativeTimestamps = true,
                            updatedAtMs = null,
                        )

                    // Viewer updates preferences
                    harness.nowMs.set(1_010_000L)
                    val updateViewer =
                        client.put("/api/v1/auth/me/preferences") {
                            cookie(SESSION_COOKIE_NAME, viewerLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    UpdateUserPreferencesRequest(
                                        theme = "dark",
                                        palette = "oled-cobalt",
                                        timeFormat = "12h",
                                        dateFormat = "mdy",
                                        defaultStatsRange = "7d",
                                        relativeTimestamps = false,
                                        analyticsMetric = "duration",
                                        motionPreference = "reduced",
                                        smoothLiveProgress = false,
                                        showDashboardHighlights = false,
                                        timeZone = "America/New_York",
                                    ),
                                ),
                            )
                        }
                    updateViewer.status shouldBe HttpStatusCode.OK
                    val expectedViewer =
                        UserPreferencesResponse(
                            theme = "dark",
                            palette = "oled-cobalt",
                            timeFormat = "12h",
                            dateFormat = "mdy",
                            defaultStatsRange = "7d",
                            relativeTimestamps = false,
                            analyticsMetric = "duration",
                            motionPreference = "reduced",
                            smoothLiveProgress = false,
                            showDashboardHighlights = false,
                            timeZone = "America/New_York",
                            updatedAtMs = 1_010_000L,
                        )
                    MiruJson.decodeFromString<UserPreferencesResponse>(updateViewer.bodyAsText()) shouldBe expectedViewer

                    // Subsequent GET for viewer returns persisted preferences
                    val getViewer =
                        client.get("/api/v1/auth/me/preferences") {
                            cookie(SESSION_COOKIE_NAME, viewerLogin.signedToken)
                        }
                    getViewer.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<UserPreferencesResponse>(getViewer.bodyAsText()) shouldBe expectedViewer

                    // Admin preferences remain independent defaults
                    val getAdminAfter =
                        client.get("/api/v1/auth/me/preferences") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    getAdminAfter.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<UserPreferencesResponse>(getAdminAfter.bodyAsText()) shouldBe
                        UserPreferencesResponse(
                            theme = "system",
                            timeFormat = "24h",
                            dateFormat = "iso",
                            defaultStatsRange = "30d",
                            relativeTimestamps = true,
                            analyticsMetric = "plays",
                            motionPreference = "system",
                            smoothLiveProgress = true,
                            showDashboardHighlights = true,
                            updatedAtMs = null,
                        )

                    // Invalid fields -> 400 Problem Details with field errors
                    val invalidResp =
                        client.put("/api/v1/auth/me/preferences") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    UpdateUserPreferencesRequest(
                                        theme = "neon",
                                        palette = "prism-rose",
                                        timeFormat = "99h",
                                        dateFormat = "ymd",
                                        defaultStatsRange = "1y",
                                        relativeTimestamps = true,
                                        analyticsMetric = "bytes",
                                        motionPreference = "ludicrous",
                                        timeZone = "Mars/Olympus_Mons",
                                    ),
                                ),
                            )
                        }
                    invalidResp.status shouldBe HttpStatusCode.BadRequest
                    val problem = MiruJson.decodeFromString<ProblemDetails>(invalidResp.bodyAsText())
                    problem.status shouldBe 400
                    val fieldErrors = problem.errors.shouldNotBeNull()
                    fieldErrors.keys shouldContainExactly
                        setOf(
                            "theme",
                            "palette",
                            "timeFormat",
                            "dateFormat",
                            "defaultStatsRange",
                            "analyticsMetric",
                            "motionPreference",
                            "timeZone",
                        )
                }
            }
        }

        test("PUT /api/v1/auth/me/preferences keeps the preferences that are left out") {
            createHarness().use { harness ->
                val login = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                testApplication {
                    setupAuthApp(harness)

                    suspend fun put(body: String): UserPreferencesResponse {
                        val response =
                            client.put("/api/v1/auth/me/preferences") {
                                cookie(SESSION_COOKIE_NAME, login.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody(body)
                            }
                        response.status shouldBe HttpStatusCode.OK
                        return MiruJson.decodeFromString<UserPreferencesResponse>(response.bodyAsText())
                    }

                    // Before anything is stored, the rest are the defaults
                    put("""{"relativeTimestamps":false}""").copy(updatedAtMs = null) shouldBe
                        UserPreferencesResponse(
                            theme = "system",
                            timeFormat = "24h",
                            dateFormat = "iso",
                            defaultStatsRange = "30d",
                            relativeTimestamps = false,
                            analyticsMetric = "plays",
                        )

                    val stored =
                        put(
                            """{"theme":"dark","timeFormat":"12h","dateFormat":"dmy",
                                "defaultStatsRange":"all","analyticsMetric":"duration"}""",
                        )
                    stored.relativeTimestamps shouldBe false

                    // One field at a time, and none at all
                    val changes =
                        listOf<Pair<String, UserPreferencesResponse.() -> UserPreferencesResponse>>(
                            """{"theme":"light"}""" to { copy(theme = "light") },
                            """{"palette":"kintsugi"}""" to { copy(palette = "kintsugi") },
                            """{"palette":"rose-pine"}""" to { copy(palette = "rose-pine") },
                            """{"palette":null}""" to { this },
                            """{"palette":"  nord  "}""" to { copy(palette = "nord") },
                            """{"timeFormat":"24h"}""" to { copy(timeFormat = "24h") },
                            """{"dateFormat":"mdy"}""" to { copy(dateFormat = "mdy") },
                            """{"defaultStatsRange":"7d"}""" to { copy(defaultStatsRange = "7d") },
                            """{"relativeTimestamps":true}""" to { copy(relativeTimestamps = true) },
                            """{"analyticsMetric":"plays"}""" to { copy(analyticsMetric = "plays") },
                            """{"motionPreference":"full"}""" to { copy(motionPreference = "full") },
                            """{"smoothLiveProgress":false}""" to { copy(smoothLiveProgress = false) },
                            """{"motionPreference":"reduced"}""" to { copy(motionPreference = "reduced") },
                            """{"smoothLiveProgress":true}""" to { copy(smoothLiveProgress = true) },
                            """{"showDashboardHighlights":false}""" to { copy(showDashboardHighlights = false) },
                            "{}" to { this },
                            """{"showDashboardHighlights":true}""" to { copy(showDashboardHighlights = true) },
                            """{"timeZone":"America/New_York"}""" to { copy(timeZone = "America/New_York") },
                            "{}" to { this },
                            """{"theme":null}""" to { this },
                            """{"timeZone":null}""" to { this },
                            """{"timeZone":"  Europe/Helsinki  "}""" to { copy(timeZone = "Europe/Helsinki") },
                            """{"timeZone":""}""" to { copy(timeZone = null) },
                            """{"timeZone":"UTC"}""" to { copy(timeZone = "UTC") },
                            """{"timeZone":"   "}""" to { copy(timeZone = null) },
                        )
                    changes.fold(stored) { before, (body, change) ->
                        val after = put(body)
                        after.copy(updatedAtMs = null) shouldBe before.change().copy(updatedAtMs = null)
                        after
                    }
                }
            }
        }

        test("preferences endpoints and AuthService handle AUTH_MODE=none, synthetic accounts, and null repository gracefully") {
            createHarness(mode = AuthMode.NONE, sessionSecret = "").use { harness ->
                testApplication {
                    setupAuthApp(harness)

                    val getResp = client.get("/api/v1/auth/me/preferences")
                    getResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<UserPreferencesResponse>(getResp.bodyAsText()) shouldBe
                        UserPreferencesResponse(
                            theme = "system",
                            timeFormat = "24h",
                            dateFormat = "iso",
                            defaultStatsRange = "30d",
                            relativeTimestamps = true,
                            updatedAtMs = null,
                        )

                    val putResp =
                        client.put("/api/v1/auth/me/preferences") {
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    UpdateUserPreferencesRequest(
                                        theme = "light",
                                        timeFormat = "12h",
                                        dateFormat = "dmy",
                                        defaultStatsRange = "90d",
                                        relativeTimestamps = false,
                                    ),
                                ),
                            )
                        }
                    putResp.status shouldBe HttpStatusCode.OK
                    val updated = MiruJson.decodeFromString<UserPreferencesResponse>(putResp.bodyAsText())
                    updated.theme shouldBe "light"
                    updated.timeFormat shouldBe "12h"
                    updated.dateFormat shouldBe "dmy"
                    updated.defaultStatsRange shouldBe "90d"
                    updated.relativeTimestamps shouldBe false
                    updated.updatedAtMs.shouldNotBeNull()

                    val persistedGet = client.get("/api/v1/auth/me/preferences")
                    persistedGet.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<UserPreferencesResponse>(persistedGet.bodyAsText()) shouldBe updated

                    val invalidPut =
                        client.put("/api/v1/auth/me/preferences") {
                            contentType(ContentType.Application.Json)
                            setBody("""{"theme":"invalid"}""")
                        }
                    invalidPut.status shouldBe HttpStatusCode.BadRequest
                }
            }

            // Synthetic/missing account row and null preferencesRepository in LOCAL mode
            createHarness(mode = AuthMode.LOCAL).use { harness ->
                val syntheticPrincipal =
                    MiruPrincipal(
                        accountId = "missing-account-id",
                        username = "ghost",
                        role = MiruRole.USER,
                        authSource = AuthSource.SESSION_COOKIE,
                    )
                harness.authService.preferences.getPreferences(syntheticPrincipal).shouldBeRight() shouldBe
                    UserPreferences(
                        theme = "system",
                        timeFormat = "24h",
                        dateFormat = "iso",
                        defaultStatsRange = "30d",
                        relativeTimestamps = true,
                        updatedAtMs = null,
                    )
                val updatedMissing =
                    harness.authService.preferences
                        .updatePreferences(
                            syntheticPrincipal,
                            UpdateUserPreferencesCommand(
                                theme = "dark",
                                timeFormat = "24h",
                                dateFormat = "iso",
                                defaultStatsRange = "all",
                                relativeTimestamps = true,
                            ),
                        ).shouldBeRight()
                updatedMissing.theme shouldBe "dark"
                updatedMissing.defaultStatsRange shouldBe "all"

                val serviceWithoutRepo =
                    AuthService(
                        accountRepository = harness.accountRepo,
                        sessionRepository = harness.sessionRepo,
                        apiKeyRepository = harness.apiKeyRepo,
                        userRepository = harness.userRepo,
                        passwordHasher = harness.hasher,
                        authConfig = harness.appConfig.auth,
                    )
                serviceWithoutRepo.preferences.getPreferences(syntheticPrincipal).shouldBeRight().theme shouldBe "system"
                val invalidErr =
                    serviceWithoutRepo.preferences
                        .updatePreferences(
                            syntheticPrincipal,
                            UpdateUserPreferencesCommand(theme = "sepia"),
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()
                invalidErr.fieldErrors.keys shouldContainExactly setOf("theme")
            }
        }

        test("sets Secure flag on session cookies and logout clearing cookies according to CookieSecureMode and proxy headers") {
            createHarness(adminUsername = "admin", adminPassword = "Admin-strong-password-1").use { harness ->
                harness.authService.bootstrapAdminIfConfigured().shouldBeRight()

                fun hasSecureFlag(setCookieHeaders: List<String>, name: String): Boolean {
                    val target = setCookieHeaders.first { it.startsWith("$name=") }
                    return target.split(';').any { it.trim().equals("Secure", ignoreCase = true) }
                }

                // AUTO mode with trustProxyHeaders=false ignores spoofed X-Forwarded-Proto
                testApplication {
                    application { miruModule(config = harness.appConfig, auth = AuthRouteDeps(authService = harness.authService)) }

                    val httpLogin =
                        client.post("/api/v1/auth/login") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("admin", "Admin-strong-password-1")))
                        }
                    hasSecureFlag(httpLogin.headers.getAll(HttpHeaders.SetCookie).orEmpty(), SESSION_COOKIE_NAME) shouldBe false

                    val spoofedForwarded =
                        client.post("/api/v1/auth/login") {
                            header("X-Forwarded-Proto", "https")
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("admin", "Admin-strong-password-1")))
                        }
                    hasSecureFlag(spoofedForwarded.headers.getAll(HttpHeaders.SetCookie).orEmpty(), SESSION_COOKIE_NAME) shouldBe false
                }

                // AUTO mode with trustProxyHeaders=true honors rightmost X-Forwarded-Proto and Forwarded proto
                testApplication {
                    val trustedConfig =
                        harness.appConfig.copy(server = harness.appConfig.server.copy(trustProxyHeaders = true))
                    application { miruModule(config = trustedConfig, auth = AuthRouteDeps(authService = harness.authService)) }

                    val rightmostHttp =
                        client.post("/api/v1/auth/login") {
                            header("X-Forwarded-Proto", "https, http")
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("admin", "Admin-strong-password-1")))
                        }
                    hasSecureFlag(rightmostHttp.headers.getAll(HttpHeaders.SetCookie).orEmpty(), SESSION_COOKIE_NAME) shouldBe false

                    val httpsLogin =
                        client.post("/api/v1/auth/login") {
                            header("X-Forwarded-Proto", "http, https")
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("admin", "Admin-strong-password-1")))
                        }
                    val httpsCookies = httpsLogin.headers.getAll(HttpHeaders.SetCookie).orEmpty()
                    hasSecureFlag(httpsCookies, SESSION_COOKIE_NAME) shouldBe true
                    val token = extractCookieValue(httpsCookies.first()).shouldNotBeNull()

                    val forwardedLogout =
                        client.post("/api/v1/auth/logout") {
                            header(HttpHeaders.Forwarded, "for=192.0.2.1;proto=\"https\"")
                            cookie(SESSION_COOKIE_NAME, token)
                        }
                    hasSecureFlag(
                        forwardedLogout.headers.getAll(HttpHeaders.SetCookie).orEmpty(),
                        SESSION_COOKIE_NAME,
                    ) shouldBe true
                }

                // ALWAYS mode sets Secure even over plain HTTP
                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig.copy(auth = harness.appConfig.auth.copy(cookieSecure = CookieSecureMode.ALWAYS)),
                            auth = AuthRouteDeps(authService = harness.authService),
                        )
                    }
                    val login =
                        client.post("/api/v1/auth/login") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("admin", "Admin-strong-password-1")))
                        }
                    hasSecureFlag(login.headers.getAll(HttpHeaders.SetCookie).orEmpty(), SESSION_COOKIE_NAME) shouldBe true
                }

                // NEVER mode omits Secure even when X-Forwarded-Proto: https is present
                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig.copy(auth = harness.appConfig.auth.copy(cookieSecure = CookieSecureMode.NEVER)),
                            auth = AuthRouteDeps(authService = harness.authService),
                        )
                    }
                    val login =
                        client.post("/api/v1/auth/login") {
                            header("X-Forwarded-Proto", "https")
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("admin", "Admin-strong-password-1")))
                        }
                    hasSecureFlag(login.headers.getAll(HttpHeaders.SetCookie).orEmpty(), SESSION_COOKIE_NAME) shouldBe false
                }
            }
        }

        test("rate limits /api/v1/auth/login (per-IP and per-account) and /api/v1/auth/setup with RFC 7807 429 and Retry-After") {
            createHarness(adminUsername = "admin", adminPassword = "Admin-strong-password-1").use { harness ->
                harness.authService.bootstrapAdminIfConfigured().shouldBeRight()
                val rateConfig =
                    AuthRateLimitConfig(
                        enabled = true,
                        windowSeconds = 60,
                        loginMaxPerIp = 4,
                        loginMaxFailuresPerAccount = 2,
                        setupMaxPerIp = 2,
                    )
                val nowMs = AtomicLong(1_000_000L)
                val limiter = AuthRateLimiter(config = rateConfig, clock = { nowMs.get() })
                val trustedConfig =
                    harness.appConfig.copy(
                        server = harness.appConfig.server.copy(trustProxyHeaders = true),
                        auth = harness.appConfig.auth.copy(rateLimit = rateConfig),
                    )

                testApplication {
                    application {
                        miruModule(
                            config = trustedConfig,
                            auth =
                                AuthRouteDeps(
                                authService = harness.authService,
                                authRateLimiter = limiter,
                                ),
                        )
                    }

                    // Setup endpoint limited after 2 attempts from same client IP
                    repeat(2) {
                        client.post("/api/v1/auth/setup") {
                            header(HttpHeaders.XForwardedFor, "203.0.113.1")
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(SetupAdminRequest("x", "Valid-password-123")))
                        }.status shouldBe HttpStatusCode.Conflict
                    }
                    val setupLimited =
                        client.post("/api/v1/auth/setup") {
                            header(HttpHeaders.XForwardedFor, "203.0.113.1")
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(SetupAdminRequest("x", "Valid-password-123")))
                        }
                    setupLimited.status shouldBe HttpStatusCode.TooManyRequests
                    setupLimited.headers[HttpHeaders.RetryAfter] shouldBe "60"
                    setupLimited.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson

                    // Account failure limit kicks in across rotating client IPs
                    client.post("/api/v1/auth/login") {
                        header(HttpHeaders.XForwardedFor, "203.0.113.10")
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(LoginRequest("admin", "Wrong-password-1")))
                    }.status shouldBe HttpStatusCode.Unauthorized
                    client.post("/api/v1/auth/login") {
                        header(HttpHeaders.XForwardedFor, "203.0.113.11")
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(LoginRequest("ADMIN", "Wrong-password-2")))
                    }.status shouldBe HttpStatusCode.Unauthorized

                    val acctLimited =
                        client.post("/api/v1/auth/login") {
                            header(HttpHeaders.XForwardedFor, "203.0.113.12")
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("admin", "Admin-strong-password-1")))
                        }
                    acctLimited.status shouldBe HttpStatusCode.TooManyRequests
                    acctLimited.headers[HttpHeaders.RetryAfter] shouldBe "60"
                    MiruJson.decodeFromString<ProblemDetails>(acctLimited.bodyAsText()).status shouldBe 429

                    // Per-IP limit triggers for repeated attempts against different usernames from same IP
                    val burstIp = "198.51.100.20"
                    repeat(4) { idx ->
                        client.post("/api/v1/auth/login") {
                            header(HttpHeaders.XForwardedFor, "1.1.1.$idx, $burstIp")
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("user$idx", "Wrong-password-1")))
                        }.status shouldBe HttpStatusCode.Unauthorized
                    }
                    val ipLimited =
                        client.post("/api/v1/auth/login") {
                            header(HttpHeaders.XForwardedFor, "2.2.2.2, $burstIp")
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("otheruser", "Wrong-password-1")))
                        }
                    ipLimited.status shouldBe HttpStatusCode.TooManyRequests
                    ipLimited.headers[HttpHeaders.RetryAfter] shouldBe "60"

                    // After window advances, account and IP can log in cleanly
                    nowMs.addAndGet(61_000L)
                    val recovered =
                        client.post("/api/v1/auth/login") {
                            header(HttpHeaders.XForwardedFor, burstIp)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("admin", "Admin-strong-password-1")))
                        }
                    recovered.status shouldBe HttpStatusCode.OK
                }
            }
        }

        test("AuthService bounds concurrent password hashing operations with a semaphore") {
            createHarness().use { harness ->
                val inFlight = AtomicInteger(0)
                val maxObserved = AtomicInteger(0)
                val blockingHasher =
                    object : PasswordHasher {
                        override fun hash(password: String): String {
                            val current = inFlight.incrementAndGet()
                            maxObserved.updateAndGet { prev -> max(prev, current) }
                            Thread.sleep(25)
                            inFlight.decrementAndGet()
                            return harness.hasher.hash(password)
                        }

                        override fun verify(
                            password: String,
                            encodedHash: String,
                        ): Boolean {
                            val current = inFlight.incrementAndGet()
                            maxObserved.updateAndGet { prev -> max(prev, current) }
                            Thread.sleep(25)
                            inFlight.decrementAndGet()
                            return harness.hasher.verify(password, encodedHash)
                        }
                    }

                val boundedService =
                    AuthService(
                        accountRepository = harness.accountRepo,
                        sessionRepository = harness.sessionRepo,
                        apiKeyRepository = harness.apiKeyRepo,
                        userRepository = harness.userRepo,
                        passwordHasher = blockingHasher,
                        authConfig = harness.appConfig.auth,
                        maxConcurrentPasswordHashes = 2,
                    )

                boundedService.setupInitialAdmin("admin", "Admin-strong-password-1").shouldBeRight()
                inFlight.set(0)
                maxObserved.set(0)

                coroutineScope {
                    (1..6)
                        .map {
                            async {
                                boundedService.login("admin", "Admin-strong-password-1").shouldBeRight()
                            }
                        }.awaitAll()
                }
                (maxObserved.get() in 1..2) shouldBe true
            }
        }

        test("POST /api/v1/auth/me/password verifies current password, rotates session, and rejects non-local modes") {
            val changeReq = ChangePasswordRequest(currentPassword = "Old-secret-pass-1", newPassword = "New-secret-pass-2")
            changeReq.toString() shouldNotContain "Old-secret-pass-1"
            changeReq.toString() shouldNotContain "New-secret-pass-2"

            createHarness(mode = AuthMode.NONE, sessionSecret = "").use { noneHarness ->
                testApplication {
                    setupAuthApp(noneHarness)
                    val meResp = client.get("/api/v1/auth/me")
                    meResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<PrincipalResponse>(meResp.bodyAsText()).authProvider shouldBe "NONE"

                    val noneChange =
                        client.post("/api/v1/auth/me/password") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(changeReq))
                        }
                    noneChange.status shouldBe HttpStatusCode.Conflict
                }
            }

            createHarness().use { harness ->
                val initialPass = "Alice-initial-password-1"
                val rotatedPass = "Alice-rotated-password-2"
                val finalPass = "Alice-final-password-3"
                harness.authService.setupInitialAdmin("admin", "Admin-strong-password-1").shouldBeRight()
                val alice =
                    harness.authService
                        .createAccount(
                            username = "alice",
                            password = initialPass,
                            role = MiruRole.USER,
                        ).shouldBeRight()
                val aliceKey =
                    harness.authService
                        .createApiKey(
                            accountId = alice.account.id,
                            name = "Alice CLI Key",
                            role = MiruRole.USER,
                        ).shouldBeRight()
                        .rawKey
                val oidcAccount =
                    AuthAccountRecord(
                        id = "acc-oidc-self",
                        username = "sso.user",
                        usernameNormalized = "sso.user",
                        email = "sso@miru.local",
                        passwordHash = "",
                        role = "USER",
                        disabled = false,
                        authProvider = "OIDC",
                        externalSubject = "sub-self-1",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    )
                harness.accountRepo.insert(oidcAccount).shouldBeRight()
                val oidcSession = harness.authService.issueSessionForAccount(oidcAccount, emptySet()).shouldBeRight()

                val session1 = harness.authService.login("alice", initialPass).shouldBeRight()
                val session2 = harness.authService.login("alice", initialPass).shouldBeRight()

                testApplication {
                    setupAuthApp(harness)

                    // Unauthenticated rejected
                    client
                        .post("/api/v1/auth/me/password") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(changeReq))
                        }.status shouldBe HttpStatusCode.Unauthorized

                    // OIDC account rejected with 409 Conflict
                    val oidcMe =
                        client.get("/api/v1/auth/me") {
                            cookie(SESSION_COOKIE_NAME, oidcSession.signedToken)
                        }
                    oidcMe.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<PrincipalResponse>(oidcMe.bodyAsText()).authProvider shouldBe "OIDC"

                    client
                        .post("/api/v1/auth/me/password") {
                            cookie(SESSION_COOKIE_NAME, oidcSession.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(changeReq))
                        }.status shouldBe HttpStatusCode.Conflict

                    // Blank currentPassword + weak newPassword -> 400 ValidationError
                    val invalidResp =
                        client.post("/api/v1/auth/me/password") {
                            cookie(SESSION_COOKIE_NAME, session1.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ChangePasswordRequest("", "weak")))
                        }
                    invalidResp.status shouldBe HttpStatusCode.BadRequest
                    val invalidProblem = MiruJson.decodeFromString<ProblemDetails>(invalidResp.bodyAsText())
                    invalidProblem.errors.shouldNotBeNull().keys shouldContainExactly setOf("currentPassword", "newPassword")

                    // Wrong current password -> 401 without invalidating existing sessions
                    client
                        .post("/api/v1/auth/me/password") {
                            cookie(SESSION_COOKIE_NAME, session1.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ChangePasswordRequest("Wrong-pass-123", rotatedPass)))
                        }.status shouldBe HttpStatusCode.Unauthorized

                    client
                        .get("/api/v1/auth/me") {
                            cookie(SESSION_COOKIE_NAME, session1.signedToken)
                        }.status shouldBe HttpStatusCode.OK

                    // Valid password change revokes old sessions and issues fresh rotated session cookie
                    val okResp =
                        client.post("/api/v1/auth/me/password") {
                            cookie(SESSION_COOKIE_NAME, session1.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ChangePasswordRequest(initialPass, rotatedPass)))
                        }
                    okResp.status shouldBe HttpStatusCode.NoContent
                    val rotatedCookieHeader = okResp.headers[HttpHeaders.SetCookie].shouldNotBeNull()
                    rotatedCookieHeader shouldContain "HttpOnly"
                    rotatedCookieHeader shouldContain "SameSite=Lax"
                    val rotatedCookie = extractCookieValue(rotatedCookieHeader).shouldNotBeNull()

                    // Both prior session cookies are invalidated
                    client
                        .get("/api/v1/auth/me") {
                            cookie(SESSION_COOKIE_NAME, session1.signedToken)
                        }.status shouldBe HttpStatusCode.Unauthorized
                    client
                        .get("/api/v1/auth/me") {
                            cookie(SESSION_COOKIE_NAME, session2.signedToken)
                        }.status shouldBe HttpStatusCode.Unauthorized

                    // Rotated session cookie remains authenticated
                    val meRotated =
                        client.get("/api/v1/auth/me") {
                            cookie(SESSION_COOKIE_NAME, rotatedCookie)
                        }
                    meRotated.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<PrincipalResponse>(meRotated.bodyAsText()).authProvider shouldBe "LOCAL"

                    // Old password rejected, new password succeeds
                    client
                        .post("/api/v1/auth/login") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("alice", initialPass)))
                        }.status shouldBe HttpStatusCode.Unauthorized
                    client
                        .post("/api/v1/auth/login") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("alice", rotatedPass)))
                        }.status shouldBe HttpStatusCode.OK

                    // API-key caller changes password -> 204 without Set-Cookie and revokes existing session cookies
                    val apiKeyChangeResp =
                        client.post("/api/v1/auth/me/password") {
                            header("X-Api-Key", aliceKey)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ChangePasswordRequest(rotatedPass, finalPass)))
                        }
                    apiKeyChangeResp.status shouldBe HttpStatusCode.NoContent
                    apiKeyChangeResp.headers[HttpHeaders.SetCookie].shouldBeNull()

                    client
                        .get("/api/v1/auth/me") {
                            cookie(SESSION_COOKIE_NAME, rotatedCookie)
                        }.status shouldBe HttpStatusCode.Unauthorized
                }
            }
        }

        test("PATCH /api/v1/admin/accounts/{id} updates role, disabled, and password with session revocation") {
            val redactedUpdate = UpdateAccountRequest(role = "USER", disabled = true, password = "Secret-reset-pass-1")
            redactedUpdate.toString() shouldNotContain "Secret-reset-pass-1"

            createHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-1").shouldBeRight()
                val bob =
                    harness.authService
                        .createAccount(
                            username = "bob",
                            password = "Bob-initial-password-1",
                            role = MiruRole.USER,
                        ).shouldBeRight()
                val disabledAdmin =
                    AuthAccountRecord(
                        id = "acc-disabled-admin",
                        username = "dormantadmin",
                        usernameNormalized = "dormantadmin",
                        passwordHash = harness.hasher.hash("Dormant-admin-pass-1"),
                        role = "ADMIN",
                        disabled = true,
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    )
                val oidcAccount =
                    AuthAccountRecord(
                        id = "acc-oidc-admin-target",
                        username = "sso.bob",
                        usernameNormalized = "sso.bob",
                        passwordHash = "",
                        role = "USER",
                        disabled = false,
                        authProvider = "OIDC",
                        externalSubject = "sub-target-1",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    )
                harness.accountRepo.insert(disabledAdmin).shouldBeRight()
                harness.accountRepo.insert(oidcAccount).shouldBeRight()

                val bobSession = harness.authService.login("bob", "Bob-initial-password-1").shouldBeRight()

                testApplication {
                    setupAuthApp(harness)

                    // Non-admin USER receives 403
                    client
                        .patch("/api/v1/admin/accounts/${bob.account.id}") {
                            cookie(SESSION_COOKIE_NAME, bobSession.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateAccountRequest(role = "ADMIN")))
                        }.status shouldBe HttpStatusCode.Forbidden

                    // Missing account receives 404
                    client
                        .patch("/api/v1/admin/accounts/does-not-exist") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateAccountRequest(disabled = true)))
                        }.status shouldBe HttpStatusCode.NotFound

                    // Empty body / invalid role / weak password return 400 ValidationError
                    client
                        .patch("/api/v1/admin/accounts/${bob.account.id}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody("{}")
                        }.status shouldBe HttpStatusCode.BadRequest

                    val badPatch =
                        client.patch("/api/v1/admin/accounts/${bob.account.id}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateAccountRequest(role = "SUPER", password = "short")))
                        }
                    badPatch.status shouldBe HttpStatusCode.BadRequest
                    val badProblem = MiruJson.decodeFromString<ProblemDetails>(badPatch.bodyAsText())
                    badProblem.errors.shouldNotBeNull().keys shouldContainExactly setOf("role", "password")

                    // Self-demotion & self-disable rejected with 409 even though a disabled admin row exists
                    client
                        .patch("/api/v1/admin/accounts/${adminLogin.principal.accountId}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateAccountRequest(role = "USER")))
                        }.status shouldBe HttpStatusCode.Conflict

                    client
                        .patch("/api/v1/admin/accounts/${adminLogin.principal.accountId}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateAccountRequest(disabled = true)))
                        }.status shouldBe HttpStatusCode.Conflict

                    // Password reset on OIDC account rejected with 409
                    client
                        .patch("/api/v1/admin/accounts/${oidcAccount.id}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateAccountRequest(password = "Valid-password-123")))
                        }.status shouldBe HttpStatusCode.Conflict

                    assertRoleModeUpdates(adminLogin, bobId = bob.account.id, oidcAccountId = oidcAccount.id)

                    // Disable Bob -> revokes active sessions and blocks login
                    val disableBobResp =
                        client.patch("/api/v1/admin/accounts/${bob.account.id}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateAccountRequest(disabled = true)))
                        }
                    disableBobResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<AccountResponse>(disableBobResp.bodyAsText()).disabled shouldBe true

                    client
                        .get("/api/v1/auth/me") {
                            cookie(SESSION_COOKIE_NAME, bobSession.signedToken)
                        }.status shouldBe HttpStatusCode.Unauthorized
                    client
                        .post("/api/v1/auth/login") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("bob", "Bob-initial-password-1")))
                        }.status shouldBe HttpStatusCode.Unauthorized

                    // Enable Bob, reset password, and promote to ADMIN
                    val resetPass = "Bob-reset-password-2"
                    val promoteBobResp =
                        client.patch("/api/v1/admin/accounts/${bob.account.id}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateAccountRequest(role = "ADMIN", disabled = false, password = resetPass)))
                        }
                    promoteBobResp.status shouldBe HttpStatusCode.OK
                    val promotedBob = MiruJson.decodeFromString<AccountResponse>(promoteBobResp.bodyAsText())
                    promotedBob.role shouldBe MiruRole.ADMIN
                    promotedBob.disabled shouldBe false

                    val bobAdminLogin =
                        client.post("/api/v1/auth/login") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest("bob", resetPass)))
                        }
                    bobAdminLogin.status shouldBe HttpStatusCode.OK
                    val bobAdminCookie = extractCookieValue(bobAdminLogin.headers[HttpHeaders.SetCookie]).shouldNotBeNull()

                    // Now that two active admins exist, Bob can downgrade the original admin -> revokes admin's session
                    val downgradeAdminResp =
                        client.patch("/api/v1/admin/accounts/${adminLogin.principal.accountId}") {
                            cookie(SESSION_COOKIE_NAME, bobAdminCookie)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateAccountRequest(role = "USER")))
                        }
                    downgradeAdminResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<AccountResponse>(downgradeAdminResp.bodyAsText()).role shouldBe MiruRole.USER

                    client
                        .get("/api/v1/auth/me") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.Unauthorized

                    // Re-promote admin via Bob, then verify disabling the sole active admin via another admin is impossible
                    // (First check Bob is now the sole active admin: deleting Bob via Bob -> 409; disabling dormantAdmin -> ok;
                    // deleting original user account -> ok)
                    client
                        .delete("/api/v1/admin/accounts/${adminLogin.principal.accountId}") {
                            cookie(SESSION_COOKIE_NAME, bobAdminCookie)
                        }.status shouldBe HttpStatusCode.NoContent

                    // Now Bob is the only active admin (dormantAdmin is disabled ADMIN) -> Bob cannot demote/disable self
                    client
                        .patch("/api/v1/admin/accounts/${bob.account.id}") {
                            cookie(SESSION_COOKIE_NAME, bobAdminCookie)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateAccountRequest(role = "USER")))
                        }.status shouldBe HttpStatusCode.Conflict

                    // Deleting dormantAdmin succeeds because Bob is still an active admin, whereas deleting Bob as last active admin fails
                    client
                        .delete("/api/v1/admin/accounts/${disabledAdmin.id}") {
                            cookie(SESSION_COOKIE_NAME, bobAdminCookie)
                        }.status shouldBe HttpStatusCode.NoContent
                }
            }
        }

        test("enforces single-account ownership per media_user_id with 409 Conflict and allows relinking after unlink") {
            createHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex",
                            name = "Plex",
                            serverType = "PLEX",
                            machineId = "m-plex",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "mu-elena",
                            serverId = "srv-plex",
                            externalUserId = "10",
                            username = "elena",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val accA =
                    harness.authService
                        .createAccount(
                            username = "elena-a",
                            password = "ElenaA-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("mu-elena"),
                        ).shouldBeRight()
                val accB =
                    harness.authService
                        .createAccount(
                            username = "elena-b",
                            password = "ElenaB-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = emptySet(),
                        ).shouldBeRight()

                testApplication {
                    setupAuthApp(harness)

                    // Creating another account claiming mu-elena -> 409 Conflict
                    val conflictCreate =
                        client.post("/api/v1/admin/accounts") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateAccountRequest(
                                        username = "elena-c",
                                        password = "ElenaC-password-123",
                                        role = MiruRole.USER,
                                        linkedMediaUserIds = setOf("mu-elena"),
                                    ),
                                ),
                            )
                        }
                    conflictCreate.status shouldBe HttpStatusCode.Conflict
                    harness.accountRepo.findByNormalizedUsername("elena-c").shouldBeRight().shouldBeNull()

                    // Linking accB to mu-elena while accA owns it -> 409 Conflict
                    val conflictPut =
                        client.put("/api/v1/admin/accounts/${accB.account.id}/media-users") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(SetLinkedMediaUsersRequest(setOf("mu-elena"))))
                        }
                    conflictPut.status shouldBe HttpStatusCode.Conflict
                    harness.accountRepo.findLinkedMediaUserIds(accB.account.id).shouldBeRight().shouldBeEmpty()

                    // Unlink from accA -> accB can now claim mu-elena
                    client
                        .put("/api/v1/admin/accounts/${accA.account.id}/media-users") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(SetLinkedMediaUsersRequest(emptySet())))
                        }.status shouldBe HttpStatusCode.OK

                    val successPut =
                        client.put("/api/v1/admin/accounts/${accB.account.id}/media-users") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(SetLinkedMediaUsersRequest(setOf("mu-elena"))))
                        }
                    successPut.status shouldBe HttpStatusCode.OK
                    harness.accountRepo.findLinkedMediaUserIds(accB.account.id).shouldBeRight() shouldBe setOf("mu-elena")
                }
            }
        }

        test("POST /api/v1/auth/me/password enforces per-account failure lockout and per-IP rate limits") {
            createHarness().use { harness ->
                harness.authService.setupInitialAdmin("admin", "Admin-strong-password-1").shouldBeRight()
                val alice =
                    harness.authService
                        .createAccount(
                            username = "alice",
                            password = "Alice-strong-password-1",
                            role = MiruRole.USER,
                        ).shouldBeRight()
                val aliceSession = harness.authService.login("alice", "Alice-strong-password-1").shouldBeRight()

                val rateLimiter =
                    AuthRateLimiter(
                        config =
                            AuthRateLimitConfig(
                                enabled = true,
                                windowSeconds = 60,
                                loginMaxPerIp = 5,
                                loginMaxFailuresPerAccount = 2,
                                setupMaxPerIp = 5,
                            ),
                        clock = { harness.nowMs.get() },
                    )
                val configWithProxy =
                    harness.appConfig.copy(
                        server = harness.appConfig.server.copy(trustProxyHeaders = true),
                    )

                testApplication {
                    application {
                        miruModule(
                            config = configWithProxy,
                            auth =
                                AuthRouteDeps(
                                authService = harness.authService,
                                authRateLimiter = rateLimiter,
                                ),
                        )
                    }

                    // Two wrong passwords from different IPs trigger per-account lockout
                    repeat(2) { idx ->
                        val resp =
                            client.post("/api/v1/auth/me/password") {
                                cookie(SESSION_COOKIE_NAME, aliceSession.signedToken)
                                header(HttpHeaders.XForwardedFor, "198.51.100.${idx + 1}")
                                contentType(ContentType.Application.Json)
                                setBody(MiruJson.encodeToString(ChangePasswordRequest("Wrong-pass-$idx", "New-strong-password-2")))
                            }
                        resp.status shouldBe HttpStatusCode.Unauthorized
                    }

                    val acctLimited =
                        client.post("/api/v1/auth/me/password") {
                            cookie(SESSION_COOKIE_NAME, aliceSession.signedToken)
                            header(HttpHeaders.XForwardedFor, "198.51.100.99")
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ChangePasswordRequest("Alice-strong-password-1", "New-strong-password-2")))
                        }
                    acctLimited.status shouldBe HttpStatusCode.TooManyRequests
                    acctLimited.headers[HttpHeaders.RetryAfter] shouldBe "60"

                    // After window expires, IP limit still throttles repeated probes from a single IP
                    harness.nowMs.addAndGet(61_000L)
                    val bob =
                        harness.authService
                            .createAccount(
                                username = "bob",
                                password = "Bob-strong-password-1",
                                role = MiruRole.USER,
                            ).shouldBeRight()
                    val bobSession = harness.authService.login("bob", "Bob-strong-password-1").shouldBeRight()
                    repeat(5) {
                        client
                            .post("/api/v1/auth/me/password") {
                                cookie(SESSION_COOKIE_NAME, bobSession.signedToken)
                                headers.append(HttpHeaders.XForwardedFor, "203.0.113.1")
                                headers.append(HttpHeaders.XForwardedFor, "203.0.113.50")
                                contentType(ContentType.Application.Json)
                                setBody(MiruJson.encodeToString(ChangePasswordRequest("", "weak")))
                            }.status shouldBe HttpStatusCode.BadRequest
                    }
                    val ipLimited =
                        client.post("/api/v1/auth/me/password") {
                            cookie(SESSION_COOKIE_NAME, bobSession.signedToken)
                            headers.append(HttpHeaders.XForwardedFor, "203.0.113.99")
                            headers.append(HttpHeaders.XForwardedFor, "203.0.113.50")
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(ChangePasswordRequest("Bob-strong-password-1", "Bob-strong-password-2")))
                        }
                    ipLimited.status shouldBe HttpStatusCode.TooManyRequests
                    ipLimited.headers[HttpHeaders.RetryAfter] shouldBe "60"
                    alice.account.id.isNotEmpty() shouldBe true
                    bob.account.id.isNotEmpty() shouldBe true
                }
            }
        }
    })
