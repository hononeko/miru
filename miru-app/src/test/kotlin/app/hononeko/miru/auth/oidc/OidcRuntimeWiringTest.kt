package app.hononeko.miru.auth.oidc

import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.service.EmailMediaUserLinker
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.OidcConfig
import app.hononeko.miru.config.SecurityConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.initOidcServices
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.nio.file.Files

class OidcRuntimeWiringTest :
    FunSpec({
        test("initOidcServices disables OIDC when mode is NONE and wires encryptionKey when enabled") {
            val dir = Files.createTempDirectory("miru-oidc-wiring-test-")
            val dbPath = dir.resolve("miru.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            val encryptionKey = TestCredentials.sessionSecret(seed = "oidc-wiring-primary")
            val otherEncryptionKey = TestCredentials.sessionSecret(seed = "oidc-wiring-other")
            try {
                val accountRepo = ExposedAuthAccountRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                val authConfig =
                    AuthConfig(
                        mode = AuthMode.OIDC,
                        sessionSecret = TestCredentials.sessionSecret(seed = "oidc-wiring-session"),
                        allowLocalLogin = false,
                        oidc =
                            OidcConfig(
                                enabled = true,
                                issuerUrl = "http://127.0.0.1:1/o/miru",
                                clientId = "miru-app",
                                clientSecret = TestCredentials.token(seed = "oidc-wiring-secret"),
                                redirectUri = "http://localhost/api/v1/auth/oidc/callback",
                                adminGroups = setOf("miru-admins"),
                            ),
                    )
                val emailLinker = EmailMediaUserLinker(accountRepo, userRepo, authConfig)
                val authService =
                    AuthService(
                        accountRepository = accountRepo,
                        sessionRepository = ExposedAuthSessionRepository(handle),
                        apiKeyRepository = ExposedApiKeyRepository(handle),
                        userRepository = userRepo,
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = authConfig,
                        emailLinker = emailLinker,
                    )
                val disabledConfig =
                    AppConfig(
                        server = ServerConfig(host = "127.0.0.1", port = 8080),
                        database = DatabaseConfig.Sqlite(":memory:"),
                        session = SessionConfig(),
                        auth = authConfig.copy(mode = AuthMode.NONE),
                        security = SecurityConfig(encryptionKey = encryptionKey),
                    )
                initOidcServices(disabledConfig, authService, accountRepo, emailLinker) shouldBe (null to null)

                val enabledConfig = disabledConfig.copy(auth = authConfig)
                val (wiredClient, wiredService) = initOidcServices(enabledConfig, authService, accountRepo, emailLinker)
                try {
                    (wiredClient != null) shouldBe true
                    (wiredService != null) shouldBe true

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
                                plaintext = MiruJson.encodeToString(payload),
                                encryptionKey = otherEncryptionKey,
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

                    val validKeyCookie =
                        CredentialCrypto
                            .encrypt(
                                plaintext = MiruJson.encodeToString(payload),
                                encryptionKey = encryptionKey,
                                purpose = CredentialPurpose.OIDC_TRANSACTION_COOKIE,
                            ).shouldBeRight()
                    wiredService
                        .handleCallback(
                            code = "code-wiring",
                            state = "state-wiring-check",
                            txCookie = validKeyCookie,
                            errorParam = null,
                            errorDescription = null,
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    val replay =
                        wiredService
                            .handleCallback(
                                code = "code-wiring",
                                state = "state-wiring-check",
                                txCookie = validKeyCookie,
                                errorParam = null,
                                errorDescription = null,
                            ).shouldBeLeft()
                    replay.shouldBeInstanceOf<MiruError.Unauthorized>()
                    replay.message shouldBe "OIDC transaction not found or expired"
                } finally {
                    wiredClient?.close()
                }
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
