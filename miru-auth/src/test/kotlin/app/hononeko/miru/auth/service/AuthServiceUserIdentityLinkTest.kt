package app.hononeko.miru.auth.service

import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.ApiKeyRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.AuthSessionRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.mockk
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials

class AuthServiceUserIdentityLinkTest :
    FunSpec({
        test("rejects linking synthetic users from servers with supportsUserIdentity=false across create, unclaimed, and update") {
            val accountRepo = mockk<AuthAccountRepository>(relaxed = true)
            val sessionRepo = mockk<AuthSessionRepository>(relaxed = true)
            val apiKeyRepo = mockk<ApiKeyRepository>(relaxed = true)
            val userRepo = mockk<UserRepository>(relaxed = true)

            val plexUser =
                UserRecord(
                    id = "u-plex-1",
                    serverId = "srv-plex",
                    externalUserId = "ext-1",
                    username = "alice",
                    displayName = "Alice",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            val dispatcharrSyntheticUser =
                UserRecord(
                    id = "u-disp-1",
                    serverId = "srv-disp",
                    externalUserId = "client:tivimate",
                    username = "TiviMate",
                    displayName = "TiviMate",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            val existingAccount =
                AuthAccountRecord(
                    id = "acc-1",
                    username = "alice",
                    usernameNormalized = "alice",
                    email = null,
                    passwordHash = "hash",
                    role = MiruRole.USER.name,
                    disabled = false,
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )

            coEvery { userRepo.findByIds(any()) } answers {
                val ids = firstArg<Collection<String>>()
                listOf(plexUser, dispatcharrSyntheticUser).filter { user -> user.id in ids }.right()
            }
            coEvery { accountRepo.findAccountIdsByMediaUserIds(any()) } returns emptyMap<String, String>().right()
            coEvery { accountRepo.findByNormalizedUsername(any()) } returns null.right()
            coEvery { accountRepo.findById("acc-1") } returns existingAccount.right()
            coEvery { accountRepo.findLinkedMediaUserIds("acc-1") } returns emptySet<String>().right()
            coEvery { accountRepo.insert(any()) } answers { firstArg<AuthAccountRecord>().right() }
            coEvery { accountRepo.replaceLinkedMediaUserIds(any(), any(), any(), any()) } returns Unit.right()

            val authService =
                AuthService(
                    accountRepository = accountRepo,
                    sessionRepository = sessionRepo,
                    apiKeyRepository = apiKeyRepo,
                    userRepository = userRepo,
                    passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                    authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = TestCredentials.sessionSecret()),
                    supportsUserIdentityProvider = { serverId -> serverId != "srv-disp" },
                )

            val validPassword = TestCredentials.password()

            // createAccount rejects Dispatcharr synthetic user
            val createErr =
                authService
                    .createAccount(
                        username = "viewer1",
                        password = validPassword,
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf("u-disp-1"),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            createErr.fieldErrors shouldContainKey "linkedMediaUserIds"
            createErr.message shouldContain "does not support user identity"

            // createUnclaimedProfile rejects Dispatcharr synthetic user
            val unclaimedErr =
                authService
                    .createUnclaimedProfile(
                        displayName = "TiviMate Profile",
                        linkedMediaUserIds = listOf("u-disp-1"),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            unclaimedErr.fieldErrors shouldContainKey "linkedMediaUserIds"

            // setLinkedMediaUsers rejects Dispatcharr synthetic user even alongside valid Plex user
            val linkErr =
                authService
                    .setLinkedMediaUsers(
                        accountId = "acc-1",
                        mediaUserIds = setOf("u-plex-1", "u-disp-1"),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            linkErr.fieldErrors shouldContainKey "linkedMediaUserIds"

            // Linking a Plex user (supportsUserIdentity = true) succeeds cleanly
            val linked =
                authService
                    .setLinkedMediaUsers(
                        accountId = "acc-1",
                        mediaUserIds = setOf("u-plex-1"),
                    ).shouldBeRight()
            linked.linkedMediaUserIds shouldBe setOf("u-plex-1")

            // Hybrid server (supportsUserIdentity = true): authenticated user links cleanly, but anonymous client:* profile is rejected
            val hybridAuthService =
                AuthService(
                    accountRepository = accountRepo,
                    sessionRepository = sessionRepo,
                    apiKeyRepository = apiKeyRepo,
                    userRepository = userRepo,
                    passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                    authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = TestCredentials.sessionSecret()),
                    supportsUserIdentityProvider = { true },
                )
            val hybridAnonErr =
                hybridAuthService
                    .setLinkedMediaUsers(
                        accountId = "acc-1",
                        mediaUserIds = setOf("u-disp-1"),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            hybridAnonErr.fieldErrors shouldContainKey "linkedMediaUserIds"
            hybridAnonErr.message shouldContain "anonymous client"
        }
    })
