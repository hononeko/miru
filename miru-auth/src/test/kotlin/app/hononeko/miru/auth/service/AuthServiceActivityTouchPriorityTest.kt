package app.hononeko.miru.auth.service

import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.persistence.port.DbWritePriorityContext
import app.hononeko.miru.persistence.port.WritePriority
import app.hononeko.miru.persistence.model.ApiKeyAuthContext
import app.hononeko.miru.persistence.model.ApiKeyRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.AuthSessionRecord
import app.hononeko.miru.persistence.model.SessionAuthContext
import app.hononeko.miru.persistence.repository.ApiKeyRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.AuthSessionRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.auth.TokenCrypto

class AuthServiceActivityTouchPriorityTest :
    FunSpec({
        test("async cookie touchLastSeen and API key updateLastUsed execute with WritePriority.BACKGROUND") {
            val accountRepo = mockk<AuthAccountRepository>(relaxed = true)
            val sessionRepo = mockk<AuthSessionRepository>(relaxed = true)
            val apiKeyRepo = mockk<ApiKeyRepository>(relaxed = true)
            val userRepo = mockk<UserRepository>(relaxed = true)

            val sessionSecret = TestCredentials.sessionSecret()
            val rawSessionToken = TestCredentials.token("sess")
            val signedToken = TokenCrypto.signSessionToken(rawSessionToken, sessionSecret)
            val tokenHash = TokenCrypto.sha256Hex(rawSessionToken)

            val rawApiKey = TestCredentials.apiKey()
            val apiKeyHash = TokenCrypto.sha256Hex(rawApiKey)

            val now = 1_765_000_000_000L
            val account =
                AuthAccountRecord(
                    id = "acc-1",
                    username = "admin",
                    usernameNormalized = "admin",
                    email = null,
                    passwordHash = "hash",
                    role = MiruRole.ADMIN.name,
                    disabled = false,
                    createdAtMs = now - 60_000L,
                    updatedAtMs = now - 60_000L,
                )
            val session =
                AuthSessionRecord(
                    id = "sess-1",
                    accountId = account.id,
                    tokenHash = tokenHash,
                    createdAtMs = now - 60_000L,
                    expiresAtMs = now + 3_600_000L,
                    lastSeenAtMs = now - 300_000L,
                )
            val apiKey =
                ApiKeyRecord(
                    id = "key-1",
                    accountId = account.id,
                    name = "automation",
                    keyPrefix = rawApiKey.take(8),
                    keyHash = apiKeyHash,
                    role = MiruRole.ADMIN.name,
                    createdAtMs = now - 60_000L,
                    lastUsedAtMs = now - 300_000L,
                    expiresAtMs = null,
                    revokedAtMs = null,
                )

            val sessionTouchPriority = CompletableDeferred<WritePriority?>()
            val apiKeyTouchPriority = CompletableDeferred<WritePriority?>()

            coEvery { sessionRepo.findSessionAuthContextByTokenHash(tokenHash) } returns
                SessionAuthContext(session = session, account = account, linkedMediaUserIds = emptySet()).right()
            coEvery { sessionRepo.touchLastSeen(session.id, now) } coAnswers {
                sessionTouchPriority.complete(currentCoroutineContext()[DbWritePriorityContext]?.priority)
                true.right()
            }

            coEvery { apiKeyRepo.findApiKeyAuthContextByKeyHash(apiKeyHash) } returns
                ApiKeyAuthContext(apiKey = apiKey, account = account, linkedMediaUserIds = emptySet()).right()
            coEvery { apiKeyRepo.updateLastUsed(apiKey.id, now) } coAnswers {
                apiKeyTouchPriority.complete(currentCoroutineContext()[DbWritePriorityContext]?.priority)
                true.right()
            }

            val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val authService =
                    AuthService(
                        accountRepository = accountRepo,
                        sessionRepository = sessionRepo,
                        apiKeyRepository = apiKeyRepo,
                        userRepository = userRepo,
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = sessionSecret),
                        clock = { now },
                        lastSeenTouchThresholdMs = 60_000L,
                        activityTouchScope = activityScope,
                    )

                authService.authenticateCookie(signedToken).shouldBeRight()
                authService.authenticateApiKey(rawApiKey).shouldBeRight()

                withTimeout(5.seconds) {
                    sessionTouchPriority.await() shouldBe WritePriority.BACKGROUND
                    apiKeyTouchPriority.await() shouldBe WritePriority.BACKGROUND
                }
            } finally {
                activityScope.cancel()
            }
        }
    })
