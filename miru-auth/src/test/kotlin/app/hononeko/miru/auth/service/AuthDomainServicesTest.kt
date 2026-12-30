package app.hononeko.miru.auth.service

import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.repository.ApiKeyRepository
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

private val FAST_TEST_HASHER =
    object : PasswordHasher {
        override fun hash(password: String): String = "test-hash:$password"

        override fun verify(
            password: String,
            encodedHash: String,
        ): Boolean = encodedHash == "test-hash:$password"
    }

class AuthDomainServicesTest :
    FunSpec({
        fun withAuthDb(
            mode: AuthMode = AuthMode.LOCAL,
            block: suspend (
                authService: AuthService,
                apiKeys: ExposedApiKeyRepository,
                accounts: ExposedAuthAccountRepository,
                txRunner: ExposedTransactionRunner,
                nowMs: AtomicLong,
                events: CopyOnWriteArrayList<AuthInvalidationEvent>,
            ) -> Unit,
        ) = kotlinx.coroutines.runBlocking {
            val dir = Files.createTempDirectory("miru-auth-domain-test-")
            try {
                val dbPath = dir.resolve("auth.db").toString()
                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight().use { handle ->
                    val nowMs = AtomicLong(1_760_000_000_000L)
                    val accounts = ExposedAuthAccountRepository(handle)
                    val sessions = ExposedAuthSessionRepository(handle)
                    val apiKeys = ExposedApiKeyRepository(handle)
                    val users = ExposedUserRepository(handle)
                    val prefs = ExposedUserPreferencesRepository(handle)
                    val txRunner = ExposedTransactionRunner(handle)
                    val bus = AuthInvalidationBus()
                    val events = CopyOnWriteArrayList<AuthInvalidationEvent>()
                    val unsubscribe = bus.addListener { events += it }
                    try {
                        val authConfig =
                            AuthConfig(
                                mode = mode,
                                sessionSecret = TestCredentials.sessionSecret(seed = "auth-domain-services-test"),
                            )
                        val service =
                            AuthService(
                                accountRepository = accounts,
                                sessionRepository = sessions,
                                apiKeyRepository = apiKeys,
                                userRepository = users,
                                passwordHasher = FAST_TEST_HASHER,
                                authConfig = authConfig,
                                clock = { nowMs.get() },
                                preferencesRepository = prefs,
                                transactionRunner = txRunner,
                                invalidationBus = bus,
                            )
                        block(service, apiKeys, accounts, txRunner, nowMs, events)
                    } finally {
                        unsubscribe()
                    }
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("LocalAuthService and CredentialAuthService handle setup, login, cached verify, password rotation, and logout") {
            withAuthDb { auth, _, _, _, nowMs, events ->
                val adminPass = TestCredentials.password(seed = "admin-initial")
                val rotatedPass = TestCredentials.password(seed = "admin-rotated")

                auth.localAuth.isSetupRequired().shouldBeRight() shouldBe true
                val providers = auth.localAuth.getAuthProviders().shouldBeRight()
                providers.localEnabled shouldBe true
                providers.setupRequired shouldBe true

                val setup = auth.localAuth.setupInitialAdmin("admin", adminPass, "admin@example.test").shouldBeRight()
                setup.principal.role shouldBe MiruRole.ADMIN
                auth.localAuth.isSetupRequired().shouldBeRight() shouldBe false

                val verified = auth.credentialAuth.authenticateCookie(setup.signedToken).shouldBeRight()
                verified.accountId shouldBe setup.principal.accountId
                auth.credentialAuth.principalCacheSize() shouldBe 1

                // Password change revokes old session, emits invalidation, and refreshes cookie session
                nowMs.addAndGet(5_000L)
                val rotated =
                    auth.localAuth
                        .changeOwnPassword(verified, adminPass, rotatedPass)
                        .shouldBeRight()
                        .shouldNotBeNull()
                events.any { it is AuthInvalidationEvent.AccountSessionsRevoked } shouldBe true
                auth.credentialAuth.authenticateCookie(setup.signedToken).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Unauthorized>()
                auth.credentialAuth.authenticateCookie(rotated.signedToken).shouldBeRight().username shouldBe "admin"

                // Login with new password succeeds; logout revokes session
                val loggedIn = auth.localAuth.login("admin", rotatedPass).shouldBeRight()
                auth.credentialAuth.logout(loggedIn.signedToken).shouldBeRight()
                auth.credentialAuth.authenticateCookie(loggedIn.signedToken).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Unauthorized>()
            }
        }

        test("ApiKeyService rotates keys transactionally, revokes prior key, and rolls back cleanly when revoke fails") {
            withAuthDb { auth, apiKeyRepo, accountRepo, txRunner, nowMs, events ->
                val adminPass = TestCredentials.password(seed = "apikey-admin")
                val setup = auth.setupInitialAdmin("admin", adminPass).shouldBeRight()

                val created =
                    auth.apiKeys
                        .createApiKey(
                            accountId = setup.principal.accountId,
                            name = "CI Key",
                            role = MiruRole.ADMIN,
                            expiresIn = "30d",
                        ).shouldBeRight()
                auth.credentialAuth.authenticateApiKey(created.rawKey).shouldBeRight().authSource shouldBe AuthSource.API_KEY

                // Transactional rotation creates replacement, revokes old key, and invalidates cached credential
                nowMs.addAndGet(1_000L)
                val rotated = auth.apiKeys.rotateApiKey(created.record.id, expiresIn = "90d").shouldBeRight()
                rotated.record.id shouldNotBe created.record.id
                rotated.record.name shouldBe "CI Key"
                events shouldContain AuthInvalidationEvent.CredentialRevoked(CachedCredentialKind.API_KEY, created.record.keyHash)

                auth.credentialAuth.authenticateApiKey(created.rawKey).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Unauthorized>()
                auth.credentialAuth.authenticateApiKey(rotated.rawKey).shouldBeRight().accountId shouldBe setup.principal.accountId

                // Failure during revoke inside transaction rolls back inserted replacement key cleanly
                val failingRepo =
                    object : ApiKeyRepository by apiKeyRepo {
                        override suspend fun revoke(
                            id: String,
                            revokedAtMs: Long,
                        ): Either<MiruError.PersistenceError, Boolean> =
                            Either.Left(MiruError.PersistenceError("api_key_revoke", "simulated revoke failure"))
                    }
                val failingApiKeyService =
                    ApiKeyService(
                        accountRepository = accountRepo,
                        apiKeyRepository = failingRepo,
                        credentialAuthService = auth.credentialAuth,
                        transactionRunner = txRunner,
                        clock = { nowMs.get() },
                    )
                val keysBefore = apiKeyRepo.findAll().shouldBeRight()
                failingApiKeyService
                    .rotateApiKey(rotated.record.id)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.PersistenceError>()
                val keysAfter = apiKeyRepo.findAll().shouldBeRight()
                keysAfter shouldHaveSize keysBefore.size
            }
        }

        test("AccountProfileService and UserPreferencesService manage domain profiles and preferences without HTTP DTOs") {
            withAuthDb { auth, _, _, _, _, _ ->
                val adminPass = TestCredentials.password(seed = "profile-admin")
                val setup = auth.setupInitialAdmin("admin", adminPass).shouldBeRight()

                val updatedProfile =
                    auth.accountProfiles
                        .updateOwnProfile(
                            principal = setup.principal,
                            command = UpdateOwnProfileCommand(displayName = "Owner Display"),
                        ).shouldBeRight()
                updatedProfile.resolvedDisplayName shouldBe "Owner Display"

                val clearedProfile =
                    auth.accountProfiles
                        .updateOwnProfile(
                            principal = updatedProfile.principal,
                            command = UpdateOwnProfileCommand(clearDisplayName = true),
                        ).shouldBeRight()
                clearedProfile.resolvedDisplayName shouldBe null

                val defaults = auth.preferences.getPreferences(setup.principal).shouldBeRight()
                defaults.theme shouldBe UserPreferencesService.DEFAULT_THEME

                val savedPrefs =
                    auth.preferences
                        .updatePreferences(
                            principal = setup.principal,
                            command =
                                UpdateUserPreferencesCommand(
                                    theme = "dark",
                                    palette = "nord",
                                    timeZone = "UTC",
                                ),
                        ).shouldBeRight()
                savedPrefs.theme shouldBe "dark"
                savedPrefs.palette shouldBe "nord"
                savedPrefs.timeZone shouldBe "UTC"

                auth.preferences
                    .updatePreferences(
                        principal = setup.principal,
                        command = UpdateUserPreferencesCommand(timeZone = "Not/A_Real_Zone"),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            }
        }

        test("AccountManagementService enforces last-admin protection and manages account lifecycle") {
            withAuthDb { auth, _, _, _, _, _ ->
                val adminPass = TestCredentials.password(seed = "mgmt-admin")
                val memberPass = TestCredentials.password(seed = "mgmt-member")
                val setup = auth.setupInitialAdmin("admin", adminPass).shouldBeRight()

                val member =
                    auth.accountManagement
                        .createAccount(
                            username = "viewer",
                            password = memberPass,
                            role = MiruRole.USER,
                            displayName = "Viewer",
                        ).shouldBeRight()
                auth.accountManagement.listAccounts().shouldBeRight() shouldHaveSize 2

                // Cannot demote or disable self
                auth.accountManagement
                    .updateAccount(id = setup.principal.accountId, actingAccountId = setup.principal.accountId, disabled = true)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Conflict>()

                // Can update and delete member account
                val promoted =
                    auth.accountManagement
                        .updateAccount(id = member.account.id, actingAccountId = setup.principal.accountId, role = "ADMIN")
                        .shouldBeRight()
                promoted.account.role shouldBe MiruRole.ADMIN.name

                auth.accountManagement.deleteAccount(member.account.id, setup.principal.accountId).shouldBeRight()
                auth.accountManagement.listAccounts().shouldBeRight() shouldHaveSize 1
            }
        }

        test("AuthService.compose wires shared components cleanly and UserPreferencesService owns ALLOWED_* constants") {
            val dir = Files.createTempDirectory("miru-auth-compose-test-")
            try {
                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("auth.db").toString())).shouldBeRight().use { handle ->
                    val accountRepo = ExposedAuthAccountRepository(handle)
                    val sessionRepo = ExposedAuthSessionRepository(handle)
                    val apiKeyRepo = ExposedApiKeyRepository(handle)
                    val userRepo = ExposedUserRepository(handle)
                    val prefsRepo = ExposedUserPreferencesRepository(handle)
                    val authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = TestCredentials.sessionSecret(seed = "compose"))
                    val linker = EmailMediaUserLinker(accountRepo, userRepo, authConfig)
                    val composed =
                        AuthService.compose(
                            accountRepository = accountRepo,
                            sessionRepository = sessionRepo,
                            apiKeyRepository = apiKeyRepo,
                            userRepository = userRepo,
                            passwordHasher = FAST_TEST_HASHER,
                            authConfig = authConfig,
                            preferencesRepository = prefsRepo,
                            emailLinkerFactory = { _, _ -> linker },
                        )
                    composed.emailLinker shouldBe linker
                    composed.authService.emailLinkingEnabled shouldBe false

                    UserPreferencesService.ALLOWED_THEMES shouldBe listOf("system", "dark", "light")
                    UserPreferencesService.ALLOWED_TIME_FORMATS shouldBe listOf("24h", "12h")
                    UserPreferencesService.ALLOWED_DATE_FORMATS shouldBe listOf("iso", "mdy", "dmy")
                    UserPreferencesService.ALLOWED_STATS_RANGES shouldBe listOf("7d", "30d", "90d", "all")
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("LocalAuthService.changeOwnPassword revokes all Web Push subscriptions for the account") {
            val dir = Files.createTempDirectory("miru-auth-pw-push-test-")
            try {
                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("auth.db").toString())).shouldBeRight().use { handle ->
                    val accountRepo = ExposedAuthAccountRepository(handle)
                    val sessionRepo = ExposedAuthSessionRepository(handle)
                    val apiKeyRepo = ExposedApiKeyRepository(handle)
                    val userRepo = ExposedUserRepository(handle)
                    val webPushRepo = app.hononeko.miru.persistence.exposed.ExposedWebPushRepository(handle)
                    val authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = TestCredentials.sessionSecret(seed = "pw-push"))
                    val composed =
                        AuthService.compose(
                            accountRepository = accountRepo,
                            sessionRepository = sessionRepo,
                            apiKeyRepository = apiKeyRepo,
                            userRepository = userRepo,
                            passwordHasher = FAST_TEST_HASHER,
                            authConfig = authConfig,
                            transactionRunner = ExposedTransactionRunner(handle),
                            webPushRepository = webPushRepo,
                            emailLinkerFactory = { _, _ -> null },
                        )
                    val oldPass = TestCredentials.password(seed = "pw-push-old")
                    val newPass = TestCredentials.password(seed = "pw-push-new")
                    val setup = composed.authService.setupInitialAdmin("admin", oldPass).shouldBeRight()
                    webPushRepo
                        .upsertSubscription(
                            app.hononeko.miru.persistence.model.WebPushSubscriptionRecord(
                                id = "sub-1",
                                accountId = setup.principal.accountId,
                                endpoint = "https://push.example.test/device-1",
                                endpointHash = "hash-device-1",
                                encryptedKeys = "v2:enc",
                                userAgent = "Safari",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    webPushRepo.listSubscriptionsForAccount(setup.principal.accountId).shouldBeRight() shouldHaveSize 1

                    composed.authService
                        .changeOwnPassword(
                            principal = setup.principal,
                            currentPassword = oldPass,
                            newPassword = newPass,
                        ).shouldBeRight()

                    webPushRepo.listSubscriptionsForAccount(setup.principal.accountId).shouldBeRight() shouldHaveSize 0
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
