package app.hononeko.miru.auth.oidc

import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.service.EmailMediaUserLinker
import app.hononeko.miru.auth.service.LoginResult
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.OidcConfig
import app.hononeko.miru.config.SecurityConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.initOidcServices
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import arrow.core.right
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.http.Url
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import io.mockk.slot
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import app.hononeko.miru.oidc.client.OidcClient

private const val TEST_SESSION_SECRET = "super-secret-session-signing-key-32-chars"
private const val TEST_ENCRYPTION_KEY = "miru-test-encryption-key-at-least-32-chars"
private const val OTHER_ENCRYPTION_KEY = "other-encryption-key-at-least-32-characters"

private class OidcServiceTestHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val nowMs: AtomicLong,
    val accountRepo: ExposedAuthAccountRepository,
    val emailLinker: EmailMediaUserLinker,
    val authService: AuthService,
    val authConfig: AuthConfig,
    val oidcClient: OidcClient,
    val capturedVerifier: io.mockk.CapturingSlot<String>,
    val capturedNonce: io.mockk.CapturingSlot<String>,
) : AutoCloseable {
    fun createService(encryptionKey: String? = TEST_ENCRYPTION_KEY): OidcAuthService =
        OidcAuthService(
            oidcClient = oidcClient,
            authService = authService,
            accountRepository = accountRepo,
            emailLinker = emailLinker,
            authConfig = authConfig,
            clock = { nowMs.get() },
            encryptionKey = encryptionKey,
        )

    override fun close() {
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createServiceHarness(
    autoLinkByEmail: Boolean = false,
): OidcServiceTestHarness {
    val dir = Files.createTempDirectory("miru-oidc-svc-test-")
    val dbPath = dir.resolve("miru-oidc-svc.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val nowMs = AtomicLong(1_700_000_000_000L)
    val accountRepo = ExposedAuthAccountRepository(handle)
    val sessionRepo = ExposedAuthSessionRepository(handle)
    val apiKeyRepo = ExposedApiKeyRepository(handle)
    val userRepo = ExposedUserRepository(handle)
    val hasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1))

    val oidcConfig =
        OidcConfig(
            enabled = true,
            issuerUrl = "https://idp.miru.test/o/miru",
            clientId = "miru-app",
            clientSecret = "super-secret-oidc-client-secret-value",
            redirectUri = "http://localhost/api/v1/auth/oidc/callback",
            displayName = "Authentik",
            scopes = listOf("openid", "profile", "email", "groups"),
            groupsClaim = "groups",
            adminGroups = setOf("miru-admins"),
            userGroups = setOf("miru-users"),
            autoLinkByEmail = autoLinkByEmail,
        )
    val authConfig =
        AuthConfig(
            mode = AuthMode.OIDC,
            sessionSecret = TEST_SESSION_SECRET,
            allowLocalLogin = false,
            oidc = oidcConfig,
        )

    val emailLinker = EmailMediaUserLinker(accountRepo, userRepo, authConfig, clock = { nowMs.get() })
    val authService =
        AuthService(
            accountRepository = accountRepo,
            sessionRepository = sessionRepo,
            apiKeyRepository = apiKeyRepo,
            userRepository = userRepo,
            passwordHasher = hasher,
            authConfig = authConfig,
            clock = { nowMs.get() },
            emailLinker = emailLinker,
        )

    val oidcClient = mockk<OidcClient>()
    val capturedVerifier = slot<String>()
    val capturedNonce = slot<String>()

    coEvery { oidcClient.getDiscovery() } returns
        OidcDiscoveryDocument(
            issuer = "https://idp.miru.test/o/miru",
            authorizationEndpoint = "https://idp.miru.test/o/miru/authorize",
            tokenEndpoint = "https://idp.miru.test/o/miru/token",
            jwksUri = "https://idp.miru.test/o/miru/jwks",
        ).right()
    coEvery { oidcClient.exchangeCode(any(), capture(capturedVerifier)) } returns
        OidcTokenResponse(accessToken = "at-1", idToken = "idt-1").right()
    coEvery { oidcClient.verifyIdToken("idt-1", capture(capturedNonce)) } returns
        OidcIdTokenClaims(
            subject = "sub-alice",
            issuer = "https://idp.miru.test/o/miru",
            audiences = listOf("miru-app"),
            preferredUsername = "alice",
            email = "alice@miru.local",
            emailVerified = true,
            groups = setOf("miru-admins"),
            expiresAtEpochSec = 2_000_000L,
        ).right()
    coEvery { oidcClient.fetchUserInfo(any()) } returns null.right()

    return OidcServiceTestHarness(
        tempDir = dir,
        dbHandle = handle,
        nowMs = nowMs,
        accountRepo = accountRepo,
        emailLinker = emailLinker,
        authService = authService,
        authConfig = authConfig,
        oidcClient = oidcClient,
        capturedVerifier = capturedVerifier,
        capturedNonce = capturedNonce,
    )
}

private fun s256Challenge(verifier: String): String =
    Base64
        .getUrlEncoder()
        .withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

class OidcAuthServiceTest :
    FunSpec({
        test("completes stateless encrypted OIDC login across brand-new service instance restart") {
            createServiceHarness().use { h ->
                val instanceA = h.createService(encryptionKey = TEST_ENCRYPTION_KEY)
                val start = instanceA.startAuthorization().shouldBeRight()

                start.txCookieValue shouldStartWith "v2:"
                start.txCookieValue shouldNotContain start.state
                start.txCookieValue shouldNotContain TEST_ENCRYPTION_KEY

                val authUrl = Url(start.authorizationUrl)
                val expectedChallenge = authUrl.parameters["code_challenge"]
                val expectedNonce = authUrl.parameters["nonce"]

                // Simulate full server restart / deploy: brand-new OidcAuthService with empty memory
                val instanceB = h.createService(encryptionKey = TEST_ENCRYPTION_KEY)
                val callbackResult =
                    instanceB
                        .handleCallback(
                            code = "auth-code-1",
                            state = start.state,
                            txCookie = start.txCookieValue,
                            errorParam = null,
                            errorDescription = null,
                        ).shouldBeRight()

                s256Challenge(h.capturedVerifier.captured) shouldBe expectedChallenge
                h.capturedNonce.captured shouldBe expectedNonce
                h.authService.authenticateCookie(callbackResult.loginResult.signedToken).shouldBeRight().apply {
                    username shouldBe "alice"
                    role shouldBe MiruRole.ADMIN
                }
            }
        }

        test("rejects replay of the exact same stateless cookie and state on the running instance") {
            createServiceHarness().use { h ->
                val instanceA = h.createService(encryptionKey = TEST_ENCRYPTION_KEY)
                val start = instanceA.startAuthorization().shouldBeRight()

                val instanceB = h.createService(encryptionKey = TEST_ENCRYPTION_KEY)
                instanceB
                    .handleCallback(
                        code = "auth-code-1",
                        state = start.state,
                        txCookie = start.txCookieValue,
                        errorParam = null,
                        errorDescription = null,
                    ).shouldBeRight()

                val replayErr =
                    instanceB
                        .handleCallback(
                            code = "auth-code-1",
                            state = start.state,
                            txCookie = start.txCookieValue,
                            errorParam = null,
                            errorDescription = null,
                        ).shouldBeLeft()
                replayErr.shouldBeInstanceOf<MiruError.Unauthorized>()
                replayErr.message shouldBe "OIDC transaction not found or expired"

                coVerify(exactly = 1) { h.oidcClient.exchangeCode(any(), any()) }
            }
        }

        test("rejects tampered ciphertext, wrong encryption key, and malformed v1 payloads without leaking secrets") {
            createServiceHarness().use { h ->
                val appender = ListAppender<ILoggingEvent>().apply { start() }
                val serviceLogger = LoggerFactory.getLogger(OidcAuthService::class.java) as Logger
                serviceLogger.addAppender(appender)

                try {
                    val instanceA = h.createService(encryptionKey = TEST_ENCRYPTION_KEY)
                    val start = instanceA.startAuthorization().shouldBeRight()
                    val url = Url(start.authorizationUrl)
                    val nonce = url.parameters["nonce"]!!
                    val decryptedJson =
                        CredentialCrypto
                            .decrypt(
                                encrypted = start.txCookieValue,
                                encryptionKey = TEST_ENCRYPTION_KEY,
                                purpose = CredentialPurpose.OIDC_TRANSACTION_COOKIE,
                            ).shouldBeRight()
                    val decodedPayload = app.hononeko.miru.domain.MiruJson.decodeFromString<OidcStatelessTransaction>(decryptedJson)

                    val payloadPart = start.txCookieValue.removePrefix("v2:")
                    val dotIdx = payloadPart.indexOf('.')
                    val ivSeg = payloadPart.substring(0, dotIdx)
                    val ctBytes = Base64.getUrlDecoder().decode(payloadPart.substring(dotIdx + 1))
                    ctBytes[0] = (ctBytes[0].toInt() xor 0x01).toByte()
                    val tamperedCookie = "v2:$ivSeg.${Base64.getUrlEncoder().withoutPadding().encodeToString(ctBytes)}"

                    val nonJsonEncrypted =
                        CredentialCrypto
                            .encrypt(
                                plaintext = "not-valid-json",
                                encryptionKey = TEST_ENCRYPTION_KEY,
                                purpose = CredentialPurpose.OIDC_TRANSACTION_COOKIE,
                            ).shouldBeRight()
                    val missingFieldEncrypted =
                        CredentialCrypto
                            .encrypt(
                                plaintext = """{"state":"${start.state}"}""",
                                encryptionKey = TEST_ENCRYPTION_KEY,
                                purpose = CredentialPurpose.OIDC_TRANSACTION_COOKIE,
                            ).shouldBeRight()
                    val crossPurposeEncrypted =
                        CredentialCrypto
                            .encrypt(
                                plaintext = decryptedJson,
                                encryptionKey = TEST_ENCRYPTION_KEY,
                                purpose = CredentialPurpose.MEDIA_SERVER_TOKEN,
                            ).shouldBeRight()

                    val malformedInputs =
                        listOf(
                            tamperedCookie,
                            "v2:malformed-no-dot",
                            "v1:not!base64.also!bad",
                            nonJsonEncrypted,
                            missingFieldEncrypted,
                            crossPurposeEncrypted,
                        )
                    for (badCookie in malformedInputs) {
                        val err =
                            instanceA
                                .handleCallback(
                                    code = "code-1",
                                    state = start.state,
                                    txCookie = badCookie,
                                    errorParam = null,
                                    errorDescription = null,
                                ).shouldBeLeft()
                        err.shouldBeInstanceOf<MiruError.Unauthorized>()
                        err.message shouldBe "Invalid OIDC transaction cookie"
                        err.message shouldNotContain decodedPayload.codeVerifier
                        err.message shouldNotContain nonce
                        err.message shouldNotContain badCookie
                        err.message shouldNotContain TEST_ENCRYPTION_KEY
                    }

                    // Wrong encryption key on restarted instance B
                    val wrongKeyInstance = h.createService(encryptionKey = OTHER_ENCRYPTION_KEY)
                    val wrongKeyErr =
                        wrongKeyInstance
                            .handleCallback(
                                code = "code-1",
                                state = start.state,
                                txCookie = start.txCookieValue,
                                errorParam = null,
                                errorDescription = null,
                            ).shouldBeLeft()
                    wrongKeyErr.shouldBeInstanceOf<MiruError.Unauthorized>()
                    wrongKeyErr.message shouldBe "Invalid OIDC transaction cookie"
                    wrongKeyErr.message shouldNotContain decodedPayload.codeVerifier
                    wrongKeyErr.message shouldNotContain nonce
                    wrongKeyErr.message shouldNotContain start.txCookieValue

                    val loggedText = appender.list.joinToString("\n") { it.formattedMessage }
                    loggedText shouldNotContain decodedPayload.codeVerifier
                    loggedText shouldNotContain nonce
                    loggedText shouldNotContain start.txCookieValue
                    loggedText shouldNotContain TEST_ENCRYPTION_KEY
                    loggedText shouldNotContain OTHER_ENCRYPTION_KEY
                } finally {
                    serviceLogger.detachAppender(appender)
                }
            }
        }

        test("rejects expired stateless cookies while permitting exact TTL boundary") {
            createServiceHarness().use { h ->
                val instanceA = h.createService(encryptionKey = TEST_ENCRYPTION_KEY)
                val validAtBoundary = instanceA.startAuthorization().shouldBeRight()
                val expiredStart = instanceA.startAuthorization().shouldBeRight()

                val instanceB = h.createService(encryptionKey = TEST_ENCRYPTION_KEY)

                // Exact TTL boundary succeeds
                h.nowMs.addAndGet(OidcAuthService.TX_TTL_MS)
                instanceB
                    .handleCallback(
                        code = "code-boundary",
                        state = validAtBoundary.state,
                        txCookie = validAtBoundary.txCookieValue,
                        errorParam = null,
                        errorDescription = null,
                    ).shouldBeRight()

                // Past TTL is refused
                h.nowMs.addAndGet(1L)
                val expiredErr =
                    instanceB
                        .handleCallback(
                            code = "code-expired",
                            state = expiredStart.state,
                            txCookie = expiredStart.txCookieValue,
                            errorParam = null,
                            errorDescription = null,
                        ).shouldBeLeft()
                expiredErr.shouldBeInstanceOf<MiruError.Unauthorized>()
                expiredErr.message shouldBe "OIDC transaction not found or expired"
            }
        }

        test("rejects state mismatch, missing cookie, and non-v1 cookie when encryptionKey is configured") {
            createServiceHarness().use { h ->
                val service = h.createService(encryptionKey = TEST_ENCRYPTION_KEY)
                val start = service.startAuthorization().shouldBeRight()

                val mismatchErr =
                    service
                        .handleCallback(
                            code = "code-1",
                            state = "wrong-state-value",
                            txCookie = start.txCookieValue,
                            errorParam = null,
                            errorDescription = null,
                        ).shouldBeLeft()
                mismatchErr.shouldBeInstanceOf<MiruError.Unauthorized>()
                mismatchErr.message shouldBe "OIDC state mismatch"

                // Missing or blank cookie
                for (missingCookie in listOf(null, "", "   ")) {
                    val missingErr =
                        service
                            .handleCallback(
                                code = "code-1",
                                state = start.state,
                                txCookie = missingCookie,
                                errorParam = null,
                                errorDescription = null,
                            ).shouldBeLeft()
                    missingErr.shouldBeInstanceOf<MiruError.Unauthorized>()
                    missingErr.message shouldBe "Missing OIDC transaction cookie"
                }

                // Forged non-v1 cookie falls into HMAC check and fails
                val forgedNonV1Err =
                    service
                        .handleCallback(
                            code = "code-1",
                            state = start.state,
                            txCookie = "not-a-valid-hmac-cookie",
                            errorParam = null,
                            errorDescription = null,
                        ).shouldBeLeft()
                forgedNonV1Err.shouldBeInstanceOf<MiruError.Unauthorized>()
                forgedNonV1Err.message shouldBe "Invalid OIDC transaction cookie"

                // Valid HMAC cookie from a fallback instance has no in-memory tx on stateless instance -> refused
                val legacyInstance = h.createService(encryptionKey = null)
                val legacyStart = legacyInstance.startAuthorization().shouldBeRight()
                val legacyCookieOnNewInstance =
                    service
                        .handleCallback(
                            code = "code-1",
                            state = legacyStart.state,
                            txCookie = legacyStart.txCookieValue,
                            errorParam = null,
                            errorDescription = null,
                        ).shouldBeLeft()
                legacyCookieOnNewInstance.shouldBeInstanceOf<MiruError.Unauthorized>()
                legacyCookieOnNewInstance.message shouldBe "OIDC transaction not found or expired"
            }
        }

        test("falls back to in-memory transactions when encryptionKey is null or blank and rejects across restart") {
            createServiceHarness().use { h ->
                val blankKeys = listOf<String?>(null, "", "   ", " ".repeat(CredentialCrypto.MIN_KEY_LENGTH))
                for (key in blankKeys) {
                    val instanceA = h.createService(encryptionKey = key)
                    val sameInstanceStart = instanceA.startAuthorization().shouldBeRight()
                    sameInstanceStart.txCookieValue.startsWith("v1:") shouldBe false

                    // Same instance succeeds
                    instanceA
                        .handleCallback(
                            code = "code-same",
                            state = sameInstanceStart.state,
                            txCookie = sameInstanceStart.txCookieValue,
                            errorParam = null,
                            errorDescription = null,
                        ).shouldBeRight()

                    // Cross-restart is rejected when falling back to in-memory storage
                    val crossRestartStart = instanceA.startAuthorization().shouldBeRight()
                    val instanceB = h.createService(encryptionKey = key)
                    val err =
                        instanceB
                            .handleCallback(
                                code = "code-restart",
                                state = crossRestartStart.state,
                                txCookie = crossRestartStart.txCookieValue,
                                errorParam = null,
                                errorDescription = null,
                            ).shouldBeLeft()
                    err.shouldBeInstanceOf<MiruError.Unauthorized>()
                    err.message shouldBe "OIDC transaction not found or expired"
                }
            }
        }

        test("prunes expired stateless replay entries and caps consumedStatelessStates at MAX_PENDING_TRANSACTIONS") {
            val nowMs = AtomicLong(1_700_000_000_000L)
            val oidcConfig =
                OidcConfig(
                    enabled = true,
                    issuerUrl = "https://idp.miru.test/o/miru",
                    clientId = "miru-app",
                    clientSecret = "super-secret-oidc-client-secret-value",
                    redirectUri = "http://localhost/api/v1/auth/oidc/callback",
                    adminGroups = setOf("miru-admins"),
                    userGroups = setOf("miru-users"),
                )
            val authConfig =
                AuthConfig(
                    mode = AuthMode.OIDC,
                    sessionSecret = TEST_SESSION_SECRET,
                    allowLocalLogin = false,
                    oidc = oidcConfig,
                )

            val accountRecord =
                AuthAccountRecord(
                    id = "acc-1",
                    username = "alice",
                    usernameNormalized = "alice",
                    email = "alice@miru.local",
                    passwordHash = "",
                    role = MiruRole.ADMIN.name,
                    authProvider = OidcAuthService.PROVIDER_OIDC,
                    externalSubject = "sub-alice",
                    emailVerified = true,
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            val principal =
                MiruPrincipal(
                    accountId = "acc-1",
                    username = "alice",
                    role = MiruRole.ADMIN,
                    linkedMediaUserIds = emptySet(),
                    authSource = AuthSource.SESSION_COOKIE,
                )

            val oidcClient = mockk<OidcClient>()
            val authService = mockk<AuthService>(relaxed = true)
            val accountRepo = mockk<AuthAccountRepository>()
            val emailLinker = mockk<EmailMediaUserLinker>()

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
                    subject = "sub-alice",
                    issuer = "https://idp.miru.test/o/miru",
                    audiences = listOf("miru-app"),
                    preferredUsername = "alice",
                    email = "alice@miru.local",
                    emailVerified = true,
                    groups = setOf("miru-admins"),
                    expiresAtEpochSec = 2_000_000L,
                ).right()
            coEvery { oidcClient.fetchUserInfo(any()) } returns null.right()
            coEvery { accountRepo.findByProviderAndSubject(OidcAuthService.PROVIDER_OIDC, "sub-alice") } returns accountRecord.right()
            coEvery { accountRepo.findByNormalizedUsername("alice") } returns accountRecord.right()
            coEvery {
                accountRepo.updateOidcProfile(any(), any(), any(), any(), any(), any(), any())
            } returns accountRecord.right()
            coEvery { accountRepo.findLinkedMediaUserIds("acc-1") } returns emptySet<String>().right()
            coEvery { authService.issueSessionForAccount(accountRecord, emptySet()) } returns
                LoginResult(principal = principal, signedToken = "tok.sig", expiresAtMs = 2_000_000_000L).right()

            val service =
                OidcAuthService(
                    oidcClient = oidcClient,
                    authService = authService,
                    accountRepository = accountRepo,
                    emailLinker = emailLinker,
                    authConfig = authConfig,
                    clock = { nowMs.get() },
                    encryptionKey = TEST_ENCRYPTION_KEY,
                )

            // Exceed MAX_PENDING_TRANSACTIONS to exercise evictOldestToCap on consumedStatelessStates
            val firstStart = service.startAuthorization().shouldBeRight()
            service.handleCallback("code-0", firstStart.state, firstStart.txCookieValue, null, null).shouldBeRight()

            repeat(OidcAuthService.MAX_PENDING_TRANSACTIONS) { idx ->
                val start = service.startAuthorization().shouldBeRight()
                service.handleCallback("code-${idx + 1}", start.state, start.txCookieValue, null, null).shouldBeRight()
            }

            // Oldest consumed state was evicted by cap, while the most recent remains blocked
            val latestStart = service.startAuthorization().shouldBeRight()
            service.handleCallback("code-latest", latestStart.state, latestStart.txCookieValue, null, null).shouldBeRight()
            service
                .handleCallback("code-latest", latestStart.state, latestStart.txCookieValue, null, null)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Unauthorized>()

            // Advance past TX_TTL_MS so pruneExpired removes expired consumed states before inserting a fresh one
            nowMs.addAndGet(OidcAuthService.TX_TTL_MS + 1L)
            val freshAfterPrune = service.startAuthorization().shouldBeRight()
            service
                .handleCallback("code-after-prune", freshAfterPrune.state, freshAfterPrune.txCookieValue, null, null)
                .shouldBeRight()
        }

        test("OidcStatelessTransaction redacts nonce and codeVerifier in toString and initOidcServices wires encryptionKey") {
            val tx =
                OidcStatelessTransaction(
                    state = "public-state",
                    nonce = "secret-nonce-value",
                    codeVerifier = "secret-pkce-verifier",
                    expiresAtMs = 1_700_000_600_000L,
                )
            val str = tx.toString()
            str shouldNotContain "secret-nonce-value"
            str shouldNotContain "secret-pkce-verifier"

            createServiceHarness().use { h ->
                val disabledConfig =
                    AppConfig(
                        server = ServerConfig(host = "127.0.0.1", port = 8080),
                        database = DatabaseConfig.Sqlite(":memory:"),
                        session = SessionConfig(),
                        auth = h.authConfig.copy(mode = AuthMode.NONE),
                        security = SecurityConfig(encryptionKey = TEST_ENCRYPTION_KEY),
                    )
                initOidcServices(disabledConfig, h.authService, h.accountRepo, h.emailLinker) shouldBe (null to null)

                val enabledConfig =
                    disabledConfig.copy(
                        auth = h.authConfig.copy(oidc = h.authConfig.oidc.copy(issuerUrl = "http://127.0.0.1:1/o/miru")),
                    )
                val (wiredClient, wiredService) = initOidcServices(enabledConfig, h.authService, h.accountRepo, h.emailLinker)
                try {
                    (wiredClient != null) shouldBe true
                    (wiredService != null) shouldBe true

                    // Verify wired service rejects a cookie encrypted with a DIFFERENT key (proving TEST_ENCRYPTION_KEY was wired)
                    val payload =
                        OidcStatelessTransaction(
                            state = "state-wiring-check",
                            nonce = "nonce-wiring",
                            codeVerifier = "verifier-wiring",
                            expiresAtMs = Long.MAX_VALUE,
                        )
                    val wrongKeyCookie =
                        CredentialCrypto
                            .encrypt(
                                plaintext = app.hononeko.miru.domain.MiruJson.encodeToString(payload),
                                encryptionKey = OTHER_ENCRYPTION_KEY,
                                purpose = CredentialPurpose.OIDC_TRANSACTION_COOKIE,
                            ).shouldBeRight()
                    val err =
                        wiredService!!
                            .handleCallback(
                                code = "code-wiring",
                                state = "state-wiring-check",
                                txCookie = wrongKeyCookie,
                                errorParam = null,
                                errorDescription = null,
                            ).shouldBeLeft()
                    err.shouldBeInstanceOf<MiruError.Unauthorized>()
                    err.message shouldBe "Invalid OIDC transaction cookie"

                    // Verify it accepts a valid cookie encrypted with enabledConfig.security.encryptionKey
                    // (decryption + replay cache pass, reaching oidcClient.exchangeCode which fails upstream)
                    val validKeyCookie =
                        CredentialCrypto
                            .encrypt(
                                plaintext = app.hononeko.miru.domain.MiruJson.encodeToString(payload),
                                encryptionKey = TEST_ENCRYPTION_KEY,
                                purpose = CredentialPurpose.OIDC_TRANSACTION_COOKIE,
                            ).shouldBeRight()
                    // Replaying the same valid-key cookie after it passes decryption/state/replay checks fails with Unauthorized replay
                    wiredService
                        .handleCallback(
                            code = "code-wiring",
                            state = "state-wiring-check",
                            txCookie = validKeyCookie,
                            errorParam = null,
                            errorDescription = null,
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    val secondCall =
                        wiredService
                            .handleCallback(
                                code = "code-wiring",
                                state = "state-wiring-check",
                                txCookie = validKeyCookie,
                                errorParam = null,
                                errorDescription = null,
                            ).shouldBeLeft()
                    secondCall.shouldBeInstanceOf<MiruError.Unauthorized>()
                    secondCall.message shouldBe "OIDC transaction not found or expired"
                } finally {
                    wiredClient?.close()
                }
            }
        }

        test("handles callback error/missing params, logout URL edge cases, UserInfo claim enrichment, and username collisions") {
            val oidcConfig =
                OidcConfig(
                    enabled = true,
                    issuerUrl = "https://idp.miru.test/o/miru",
                    clientId = "miru-app",
                    clientSecret = "super-secret-oidc-client-secret-value",
                    redirectUri = "http://localhost/api/v1/auth/oidc/callback",
                    postLogoutRedirectUri = "http://localhost/login",
                    adminGroups = setOf("miru-admins"),
                    userGroups = setOf("miru-users"),
                )
            val authConfig =
                AuthConfig(
                    mode = AuthMode.OIDC,
                    sessionSecret = TEST_SESSION_SECRET,
                    allowLocalLogin = false,
                    oidc = oidcConfig,
                )

            val oidcClient = mockk<OidcClient>()
            val authService = mockk<AuthService>(relaxed = true)
            val accountRepo = mockk<AuthAccountRepository>()
            val emailLinker = mockk<EmailMediaUserLinker>(relaxed = true)

            val disabledService =
                OidcAuthService(
                    oidcClient = oidcClient,
                    authService = authService,
                    accountRepository = accountRepo,
                    emailLinker = emailLinker,
                    authConfig = authConfig.copy(oidc = oidcConfig.copy(enabled = false)),
                )
            disabledService.hasEndSessionEndpoint() shouldBe false
            disabledService.buildEndSessionUrl(idTokenHint = "tok").shouldBeNull()

            // Discovery with end_session_endpoint missing vs present
            coEvery { oidcClient.getDiscovery() } returns
                OidcDiscoveryDocument(
                    issuer = "https://idp.miru.test/o/miru",
                    authorizationEndpoint = "https://idp.miru.test/o/miru/authorize",
                    tokenEndpoint = "https://idp.miru.test/o/miru/token",
                    jwksUri = "https://idp.miru.test/o/miru/jwks",
                    endSessionEndpoint = "   ",
                ).right()
            val service =
                OidcAuthService(
                    oidcClient = oidcClient,
                    authService = authService,
                    accountRepository = accountRepo,
                    emailLinker = emailLinker,
                    authConfig = authConfig,
                    encryptionKey = TEST_ENCRYPTION_KEY,
                )
            service.hasEndSessionEndpoint() shouldBe false
            service.buildEndSessionUrl(null).shouldBeNull()

            coEvery { oidcClient.getDiscovery() } returns
                OidcDiscoveryDocument(
                    issuer = "https://idp.miru.test/o/miru",
                    authorizationEndpoint = "https://idp.miru.test/o/miru/authorize",
                    tokenEndpoint = "https://idp.miru.test/o/miru/token",
                    jwksUri = "https://idp.miru.test/o/miru/jwks",
                    endSessionEndpoint = "https://idp.miru.test/o/miru/logout",
                ).right()
            service.hasEndSessionEndpoint() shouldBe true
            val logoutUrlWithHint = service.buildEndSessionUrl(idTokenHint = "id-tok-1").shouldNotBeNull()
            logoutUrlWithHint shouldContain "post_logout_redirect_uri="
            logoutUrlWithHint shouldContain "id_token_hint=id-tok-1"

            val logoutUrlNoHint = service.buildEndSessionUrl(idTokenHint = "   ").shouldNotBeNull()
            logoutUrlNoHint shouldNotContain "id_token_hint"

            // Callback error params & missing parameters
            service
                .handleCallback(null, null, null, errorParam = "access_denied", errorDescription = "User cancelled")
                .shouldBeLeft()
                .message shouldContain "User cancelled"
            service
                .handleCallback(null, null, null, errorParam = "access_denied", errorDescription = "   ")
                .shouldBeLeft()
                .message shouldContain "access_denied"
            service.handleCallback(code = "c", state = "   ", txCookie = "tx", errorParam = null, errorDescription = null).shouldBeLeft()
            service.handleCallback(code = "   ", state = "s", txCookie = "tx", errorParam = null, errorDescription = null).shouldBeLeft()
            service.handleCallback(code = "c", state = "s", txCookie = "   ", errorParam = null, errorDescription = null).shouldBeLeft()

            // Missing id_token from token endpoint
            val startNoIdToken = service.startAuthorization().shouldBeRight()
            coEvery { oidcClient.exchangeCode("code-no-id", any()) } returns
                OidcTokenResponse(accessToken = "at-1", idToken = "  ").right()
            service
                .handleCallback("code-no-id", startNoIdToken.state, startNoIdToken.txCookieValue, null, null)
                .shouldBeLeft()
                .message shouldContain "id_token"

            // UserInfo enrichment fills missing preferred_username, name, email + resolves colliding username
            val startEnrich = service.startAuthorization().shouldBeRight()
            coEvery { oidcClient.exchangeCode("code-enrich", any()) } returns
                OidcTokenResponse(accessToken = "at-enrich", idToken = "idt-enrich").right()
            coEvery { oidcClient.verifyIdToken("idt-enrich", any()) } returns
                OidcIdTokenClaims(
                    subject = "sub-new",
                    issuer = "https://idp.miru.test/o/miru",
                    audiences = listOf("miru-app"),
                    preferredUsername = null,
                    name = null,
                    email = null,
                    emailVerified = null,
                    groups = setOf("miru-users"),
                    expiresAtEpochSec = 2_000_000L,
                ).right()
            coEvery { oidcClient.fetchUserInfo("at-enrich") } returns
                buildJsonObject {
                    put("sub", "sub-new")
                    put("preferred_username", "  bob  ")
                    put("name", "  Bob Smith  ")
                    put("email", "bob@example.com")
                    put("email_verified", true)
                }.right()

            val existingBob =
                AuthAccountRecord(
                    id = "acc-other-bob",
                    username = "bob",
                    usernameNormalized = "bob",
                    email = "other@example.com",
                    passwordHash = "",
                    role = MiruRole.USER.name,
                    authProvider = "LOCAL",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            coEvery { accountRepo.findByProviderAndSubject(OidcAuthService.PROVIDER_OIDC, "sub-new") } returns null.right()
            coEvery { accountRepo.findByNormalizedUsername("bob") } returns existingBob.right()
            coEvery { accountRepo.findByNormalizedUsername("bob-2") } returns null.right()
            coEvery { accountRepo.countAdmins() } returns 1L.right()
            coEvery { accountRepo.insert(any()) } answers { firstArg<AuthAccountRecord>().right() }
            coEvery { accountRepo.findLinkedMediaUserIds(any()) } returns emptySet<String>().right()
            coEvery { emailLinker.relink(any()) } returns emptySet<String>().right()
            coEvery { authService.issueSessionForAccount(any(), any()) } answers {
                val acc = firstArg<AuthAccountRecord>()
                LoginResult(
                    principal =
                        MiruPrincipal(
                            accountId = acc.id,
                            username = acc.username,
                            role = MiruRole.USER,
                            linkedMediaUserIds = emptySet(),
                            authSource = AuthSource.SESSION_COOKIE,
                        ),
                    signedToken = "tok.sig",
                    expiresAtMs = 2_000_000_000L,
                ).right()
            }

            val enrichedLogin =
                service
                    .handleCallback("code-enrich", startEnrich.state, startEnrich.txCookieValue, null, null)
                    .shouldBeRight()
            enrichedLogin.loginResult.principal.username shouldBe "bob-2"
        }
    })
