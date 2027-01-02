package app.hononeko.miru.auth.service

import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MediaUserLinkMode
import app.hononeko.miru.auth.MediaUserLinkSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.OidcConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome
import app.hononeko.miru.persistence.model.UserRecord
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.nio.file.Files

class SelfLinkEmailPreservationTest :
    FunSpec({
        val fastHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1))

        test("EmailMediaUserLinker preserves SELF_VERIFIED links while updating AUTO_EMAIL links and keeping AUTO mode") {
            val dir = Files.createTempDirectory("miru-self-link-email-preserve-")
            try {
                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("auth.db").toString())).shouldBeRight().use { handle ->
                    val serverRepo = ExposedMediaServerRepository(handle)
                    val userRepo = ExposedUserRepository(handle)
                    val accountRepo = ExposedAuthAccountRepository(handle)
                    val sessionRepo = ExposedAuthSessionRepository(handle)
                    val apiKeyRepo = ExposedApiKeyRepository(handle)

                    serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "srv-plex",
                                slug = "plex",
                                name = "Plex",
                                serverType = "plex",
                                machineId = "mach-plex",
                                baseUrl = "http://plex:32400",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "srv-jf",
                                slug = "jf",
                                name = "Jellyfin",
                                serverType = "jellyfin",
                                machineId = "mach-jf",
                                baseUrl = "http://jf:8096",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "srv-plex-2",
                                slug = "plex-2",
                                name = "Plex 2",
                                serverType = "plex",
                                machineId = "mach-plex-2",
                                baseUrl = "http://plex2:32400",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()

                    userRepo
                        .upsert(
                            UserRecord(
                                id = "u-plex-alice",
                                serverId = "srv-plex",
                                externalUserId = "1001",
                                username = "alice_plex",
                                email = "alice@example.test",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    userRepo
                        .upsert(
                            UserRecord(
                                id = "u-jf-alice",
                                serverId = "srv-jf",
                                externalUserId = "jf-u-1",
                                username = "alice_jf",
                                email = null,
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    userRepo
                        .upsert(
                            UserRecord(
                                id = "u-jf-other-same-email",
                                serverId = "srv-jf",
                                externalUserId = "jf-u-2",
                                username = "alice_jf_alt",
                                email = "alice@example.test",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()

                    val oidcAccount =
                        AuthAccountRecord(
                            id = "acc-oidc-alice",
                            username = "alice",
                            usernameNormalized = "alice",
                            email = "alice@example.test",
                            emailVerified = true,
                            passwordHash = "",
                            role = "USER",
                            authProvider = "OIDC",
                            externalSubject = "sub-alice",
                            mediaUserLinkMode = MediaUserLinkMode.AUTO.name,
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        )
                    accountRepo.insert(oidcAccount).shouldBeRight()

                    // Self-link Jellyfin profile (has no email) before auto email linking runs
                    accountRepo
                        .addSelfVerifiedMediaUserLink("acc-oidc-alice", "u-jf-alice", "srv-jf", createdAtMs = 1_500L)
                        .shouldBeRight() shouldBe SelfVerifiedLinkOutcome.Linked

                    val authConfig =
                        AuthConfig(
                            mode = AuthMode.LOCAL,
                            sessionSecret = TestCredentials.sessionSecret(seed = "preserve"),
                            oidc =
                                OidcConfig(
                                    enabled = true,
                                    issuerUrl = "https://idp.example.test",
                                    clientId = "miru",
                                    redirectUri = "https://miru.example.test/api/v1/auth/oidc/callback",
                                    autoLinkByEmail = true,
                                    adminGroups = setOf("admins"),
                                ),
                        )
                    val invalidated = mutableListOf<String>()
                    val linker =
                        EmailMediaUserLinker(
                            accountRepository = accountRepo,
                            userRepository = userRepo,
                            authConfig = authConfig,
                            onAccountLinksChanged = { invalidated += it },
                        )

                    // First relink attaches u-plex-alice as AUTO_EMAIL while preserving u-jf-alice (SELF_VERIFIED)
                    // and skipping u-jf-other-same-email because srv-jf already has a SELF_VERIFIED link!
                    val linked = linker.relink(oidcAccount).shouldBeRight()
                    linked shouldBe setOf("u-jf-alice", "u-plex-alice")
                    accountRepo.findById("acc-oidc-alice").shouldBeRight()!!.mediaUserLinkMode shouldBe MediaUserLinkMode.AUTO.name
                    accountRepo.findLinkedMediaUserLinks("acc-oidc-alice").shouldBeRight().associate {
                        it.mediaUserId to it.linkSource
                    } shouldBe
                        mapOf(
                            "u-jf-alice" to MediaUserLinkSource.SELF_VERIFIED,
                            "u-plex-alice" to MediaUserLinkSource.AUTO_EMAIL,
                        )

                    // Even if another email-matched server appears and Plex email stops matching,
                    // SELF_VERIFIED link survives relinkAll while AUTO_EMAIL updates cleanly.
                    userRepo
                        .upsert(
                            UserRecord(
                                id = "u-plex-alice",
                                serverId = "srv-plex",
                                externalUserId = "1001",
                                username = "alice_plex",
                                email = "changed@example.test",
                                createdAtMs = 1_000L,
                                updatedAtMs = 2_000L,
                            ),
                        ).shouldBeRight()
                    userRepo
                        .upsert(
                            UserRecord(
                                id = "u-plex2-alice",
                                serverId = "srv-plex-2",
                                externalUserId = "2001",
                                username = "alice_plex2",
                                email = "alice@example.test",
                                createdAtMs = 1_000L,
                                updatedAtMs = 2_000L,
                            ),
                        ).shouldBeRight()

                    linker.relinkAll().shouldBeRight()
                    accountRepo.findLinkedMediaUserLinks("acc-oidc-alice").shouldBeRight().associate {
                        it.mediaUserId to it.linkSource
                    } shouldBe
                        mapOf(
                            "u-jf-alice" to MediaUserLinkSource.SELF_VERIFIED,
                            "u-plex2-alice" to MediaUserLinkSource.AUTO_EMAIL,
                        )
                    accountRepo.findById("acc-oidc-alice").shouldBeRight()!!.mediaUserLinkMode shouldBe MediaUserLinkMode.AUTO.name

                    // AccountProfileService & AccountManagementService expose linkSource and selfLinkLocked
                    val composed =
                        AuthService.compose(
                            accountRepository = accountRepo,
                            sessionRepository = sessionRepo,
                            apiKeyRepository = apiKeyRepo,
                            userRepository = userRepo,
                            passwordHasher = fastHasher,
                            authConfig = authConfig,
                            transactionRunner = ExposedTransactionRunner(handle),
                            emailLinkerFactory = { _, _ -> linker },
                        )
                    val adminAccount =
                        AuthAccountRecord(
                            id = "acc-admin",
                            username = "admin",
                            usernameNormalized = "admin",
                            passwordHash = fastHasher.hash(TestCredentials.password(seed = "sl-admin")),
                            role = MiruRole.ADMIN.name,
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        )
                    accountRepo.insert(adminAccount).shouldBeRight()
                    val profile =
                        composed.authService.accountProfiles
                            .resolvePrincipalProfile(
                                MiruPrincipal(
                                    accountId = "acc-oidc-alice",
                                    username = "alice",
                                    role = MiruRole.USER,
                                    linkedMediaUserIds = setOf("u-jf-alice", "u-plex2-alice"),
                                    authSource = AuthSource.SESSION_COOKIE,
                                    authProvider = "OIDC",
                                ),
                            ).shouldBeRight()
                    profile.linkedMediaUsers.associate { it.id to it.linkSource } shouldBe
                        mapOf(
                            "u-jf-alice" to MediaUserLinkSource.SELF_VERIFIED,
                            "u-plex2-alice" to MediaUserLinkSource.AUTO_EMAIL,
                        )

                    // Locking self-linking persists on login account and is rejected on UNCLAIMED profile
                    val locked =
                        composed.authService.accountManagement
                            .updateAccount(
                                id = "acc-oidc-alice",
                                actingAccountId = adminAccount.id,
                                selfLinkLocked = true,
                            ).shouldBeRight()
                    locked.account.selfLinkLocked shouldBe true
                    locked.linkedMediaUserSources shouldBe
                        mapOf(
                            "u-jf-alice" to MediaUserLinkSource.SELF_VERIFIED,
                            "u-plex2-alice" to MediaUserLinkSource.AUTO_EMAIL,
                        )

                    val unclaimed =
                        composed.authService.accountManagement
                            .createUnclaimedProfile("Guest", listOf("u-plex-alice"))
                            .shouldBeRight()
                    composed.authService.accountManagement
                        .updateAccount(
                            id = unclaimed.account.id,
                            actingAccountId = adminAccount.id,
                            selfLinkLocked = true,
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.Conflict>()
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
