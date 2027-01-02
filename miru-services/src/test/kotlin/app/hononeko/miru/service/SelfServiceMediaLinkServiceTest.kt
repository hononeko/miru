package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.runtime.ManagedMediaServerRuntime
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MediaUserLinkSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.selflink.SelfLinkFlowType
import app.hononeko.miru.auth.selflink.SelfLinkProviderPollOutcome
import app.hononeko.miru.auth.selflink.SelfLinkProviderSession
import app.hononeko.miru.auth.selflink.SelfLinkProviderStartRequest
import app.hononeko.miru.auth.selflink.SelfLinkProviderStartResult
import app.hononeko.miru.auth.selflink.SelfLinkVerificationProvider
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.MediaUserLinkRecord
import app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private data class FakeProviderSession(
    override val serverId: String,
    override val serverType: String,
    val tag: String,
) : SelfLinkProviderSession {
    override fun toString(): String = "FakeProviderSession(serverId=$serverId, tag=***)"
}

private class FakeVerificationProvider(
    override val serverType: String,
    override val flowType: SelfLinkFlowType,
    var available: Boolean = true,
    var capabilityWarning: String? = null,
    var onStart: suspend (SelfLinkProviderStartRequest) -> Either<MiruError, SelfLinkProviderStartResult> = { req ->
        Either.Right(
            SelfLinkProviderStartResult(
                session = FakeProviderSession(req.server.id, serverType, "sess-${req.accountId}"),
                code = "123456",
                expiresAtMs = null,
                pollIntervalSeconds = 2,
            ),
        )
    },
    var onPoll: suspend (SelfLinkProviderSession) -> Either<MiruError, SelfLinkProviderPollOutcome> = {
        Either.Right(SelfLinkProviderPollOutcome.Pending())
    },
) : SelfLinkVerificationProvider {
    val startRequests = mutableListOf<SelfLinkProviderStartRequest>()
    val pollCalls = AtomicInteger(0)
    val canceledSessions = mutableListOf<SelfLinkProviderSession>()

    override fun isAvailable(): Boolean = available

    override suspend fun checkCapabilityWarning(server: MediaServerRecord): String? = capabilityWarning

    override suspend fun start(request: SelfLinkProviderStartRequest): Either<MiruError, SelfLinkProviderStartResult> {
        startRequests += request
        return onStart(request)
    }

    override suspend fun poll(session: SelfLinkProviderSession): Either<MiruError, SelfLinkProviderPollOutcome> {
        pollCalls.incrementAndGet()
        return onPoll(session)
    }

    override suspend fun cancelBestEffort(session: SelfLinkProviderSession) {
        canceledSessions += session
    }
}

class SelfServiceMediaLinkServiceTest :
    FunSpec({
        val jfServer =
            MediaServerRecord(
                id = "srv-jf",
                slug = "jellyfin",
                name = "Home Jellyfin",
                serverType = MediaServerProviderCatalog.JELLYFIN,
                machineId = "mach-jf",
                baseUrl = "http://jellyfin.internal:8096",
                externalUrl = "https://jf.example.com",
                allowSelfLinking = true,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )
        val plexServer =
            MediaServerRecord(
                id = "srv-plex",
                slug = "plex",
                name = "Home Plex",
                serverType = MediaServerProviderCatalog.PLEX,
                machineId = "mach-plex",
                baseUrl = "http://plex.internal:32400",
                allowSelfLinking = true,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )
        val optedOutServer =
            MediaServerRecord(
                id = "srv-closed",
                slug = "closed",
                name = "Closed Plex",
                serverType = MediaServerProviderCatalog.PLEX,
                machineId = "mach-closed",
                baseUrl = "http://closed.internal:32400",
                allowSelfLinking = false,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )
        val cookiePrincipal =
            MiruPrincipal(
                accountId = "acc-alice",
                username = "alice",
                role = MiruRole.USER,
                authSource = AuthSource.SESSION_COOKIE,
            )
        val otherPrincipal =
            MiruPrincipal(
                accountId = "acc-bob",
                username = "bob",
                role = MiruRole.USER,
                authSource = AuthSource.SESSION_COOKIE,
            )
        val activeAccount =
            AuthAccountRecord(
                id = "acc-alice",
                username = "alice",
                usernameNormalized = "alice",
                passwordHash = "h",
                role = "USER",
                disabled = false,
                selfLinkLocked = false,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )

        fun runtimeMock(
            configured: Boolean = true,
            envAllowSelfLinking: Boolean? = null,
        ): ManagedMediaServerRuntime =
            mockk(relaxed = true) {
                every { isConfigured() } returns configured
                every { configuredEnvAllowSelfLinking() } returns envAllowSelfLinking
            }

        test("getOptions performs zero upstream calls, hides opted-out/linked/unconfigured servers, and respects authSource and lock") {
            val serverRepo = mockk<MediaServerRepository>()
            val registry = mockk<MediaServerRegistry>()
            val userRepo = mockk<UserRepository>()
            val accountRepo = mockk<AuthAccountRepository>()
            val jfProvider = FakeVerificationProvider("jellyfin", SelfLinkFlowType.QUICK_CONNECT, capabilityWarning = "QC off")
            val plexProvider = FakeVerificationProvider("plex", SelfLinkFlowType.PLEX_PIN_OAUTH)

            val jfRuntime = runtimeMock(configured = true)
            val plexRuntime = runtimeMock(configured = true)
            val closedRuntime = runtimeMock(configured = true, envAllowSelfLinking = false)

            every { registry.runtimeForRecord(jfServer) } returns jfRuntime
            every { registry.runtimeForRecord(plexServer) } returns plexRuntime
            every { registry.runtimeForRecord(optedOutServer) } returns closedRuntime
            coEvery { serverRepo.findAll() } returns Either.Right(listOf(jfServer, plexServer, optedOutServer))
            coEvery { accountRepo.findById("acc-alice") } returns Either.Right(activeAccount)
            coEvery { accountRepo.findLinkedMediaUserLinks("acc-alice") } returns
                Either.Right(
                    listOf(MediaUserLinkRecord("acc-alice", "u-plex-1", "srv-plex", MediaUserLinkSource.AUTO_EMAIL, 100L)),
                )

            val service =
                SelfServiceMediaLinkService(
                    mediaServerRepository = serverRepo,
                    mediaServerRegistry = registry,
                    userRepository = userRepo,
                    accountRepository = accountRepo,
                    providers = listOf(jfProvider, plexProvider),
                )

            // Non-cookie callers receive empty options without touching providers
            service.getOptions(cookiePrincipal.copy(authSource = AuthSource.API_KEY)).shouldBeRight() shouldBe
                SelfLinkOptionsResult(selfLinkLocked = false, servers = emptyList())
            service.getOptions(cookiePrincipal.copy(authSource = AuthSource.NO_AUTH)).shouldBeRight() shouldBe
                SelfLinkOptionsResult(selfLinkLocked = false, servers = emptyList())

            // Cookie caller sees only opted-in, unlinked, configured Jellyfin server
            val options = service.getOptions(cookiePrincipal).shouldBeRight()
            options.selfLinkLocked shouldBe false
            options.servers shouldHaveSize 1
            options.servers.single() shouldBe
                SelfLinkServerOption(
                    serverId = "srv-jf",
                    serverSlug = "jellyfin",
                    serverName = "Home Jellyfin",
                    serverType = "jellyfin",
                    flowType = SelfLinkFlowType.QUICK_CONNECT,
                )
            jfProvider.startRequests.shouldBeEmpty()
            plexProvider.startRequests.shouldBeEmpty()

            // Locked account sees selfLinkLocked = true and no servers
            coEvery { accountRepo.findById("acc-alice") } returns Either.Right(activeAccount.copy(selfLinkLocked = true))
            service.getOptions(cookiePrincipal).shouldBeRight() shouldBe
                SelfLinkOptionsResult(selfLinkLocked = true, servers = emptyList())

            // Capability warning delegates to provider
            service.checkCapabilityWarning(jfServer) shouldBe "QC off"
            service.checkCapabilityWarning(jfServer.copy(serverType = "silo")).shouldBeNull()
        }

        test("startAttempt enforces cookie-only, lock, opt-in 404, already-linked 409, deviceName sanitization, 3-min TTL, and caps") {
            val nowMs = AtomicLong(1_000_000L)
            val idSeq = AtomicInteger(0)
            val serverRepo = mockk<MediaServerRepository>()
            val registry = mockk<MediaServerRegistry>()
            val userRepo = mockk<UserRepository>()
            val accountRepo = mockk<AuthAccountRepository>()
            val jfProvider =
                FakeVerificationProvider(
                    serverType = "jellyfin",
                    flowType = SelfLinkFlowType.QUICK_CONNECT,
                    onStart = { req ->
                        Either.Right(
                            SelfLinkProviderStartResult(
                                session = FakeProviderSession(req.server.id, "jellyfin", "s-${idSeq.get()}"),
                                code = "999111",
                                expiresAtMs = nowMs.get() + 900_000L, // 15m from provider -> must be capped at 3m!
                                pollIntervalSeconds = 1, // < 2s -> clamped to 2s!
                            ),
                        )
                    },
                )

            coEvery { accountRepo.findById("acc-alice") } returns Either.Right(activeAccount)
            coEvery { accountRepo.findLinkedMediaUserLinks("acc-alice") } returns Either.Right(emptyList())
            coEvery { serverRepo.findByIdOrSlug("jellyfin") } returns Either.Right(jfServer)
            coEvery { serverRepo.findByIdOrSlug("closed") } returns Either.Right(optedOutServer)
            coEvery { serverRepo.findById("srv-jf") } returns Either.Right(jfServer)
            every { registry.runtimeForRecord(jfServer) } returns runtimeMock(configured = true)
            every { registry.runtimeForRecord(optedOutServer) } returns runtimeMock(configured = true)

            val service =
                SelfServiceMediaLinkService(
                    mediaServerRepository = serverRepo,
                    mediaServerRegistry = registry,
                    userRepository = userRepo,
                    accountRepository = accountRepo,
                    providers = listOf(jfProvider),
                    clock = { nowMs.get() },
                    idGenerator = { "att-${idSeq.incrementAndGet()}" },
                )

            // Auth source & validation checks
            service.startAttempt(cookiePrincipal.copy(authSource = AuthSource.API_KEY), "jellyfin")
                .shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            service.startAttempt(cookiePrincipal.copy(authSource = AuthSource.NO_AUTH), "jellyfin")
                .shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
            service.startAttempt(cookiePrincipal, "   ")
                .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()

            // Unopted-in server returns 404 without revealing existence
            service.startAttempt(cookiePrincipal, "closed")
                .shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

            // Locked / disabled account checks
            coEvery { accountRepo.findById("acc-alice") } returns Either.Right(activeAccount.copy(selfLinkLocked = true))
            service.startAttempt(cookiePrincipal, "jellyfin")
                .shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            coEvery { accountRepo.findById("acc-alice") } returns Either.Right(activeAccount.copy(disabled = true))
            service.startAttempt(cookiePrincipal, "jellyfin")
                .shouldBeLeft().shouldBeInstanceOf<MiruError.Unauthorized>()
            coEvery { accountRepo.findById("acc-alice") } returns Either.Right(activeAccount)

            // Already linked on server -> 409 Conflict
            coEvery { accountRepo.findLinkedMediaUserLinks("acc-alice") } returns
                Either.Right(listOf(MediaUserLinkRecord("acc-alice", "u-jf-1", "srv-jf", MediaUserLinkSource.ADMIN_MANUAL, 1L)))
            service.startAttempt(cookiePrincipal, "jellyfin")
                .shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
            coEvery { accountRepo.findLinkedMediaUserLinks("acc-alice") } returns Either.Right(emptyList())

            // Happy start: sanitizes deviceName, caps TTL at 3 minutes, clamps pollIntervalSeconds >= 2, redacts code
            val weirdPrincipal = cookiePrincipal.copy(username = "al\"ice\n\u0007")
            val first = service.startAttempt(weirdPrincipal, "jellyfin").shouldBeRight()
            first.attemptId shouldBe "att-1"
            first.expiresAtMs shouldBe nowMs.get() + 180_000L
            first.pollIntervalSeconds shouldBe 2
            first.toString() shouldNotContain "999111"
            jfProvider.startRequests.last().deviceName shouldBe "Miru (@alice)"

            // Starting a 3rd attempt for the same account evicts the oldest (cap = 2) and calls cancelBestEffort
            service.startAttempt(cookiePrincipal, "jellyfin").shouldBeRight().attemptId shouldBe "att-2"
            jfProvider.canceledSessions.shouldBeEmpty()
            service.startAttempt(cookiePrincipal, "jellyfin").shouldBeRight().attemptId shouldBe "att-3"
            jfProvider.canceledSessions shouldHaveSize 1
            service.pollAttempt(cookiePrincipal, "att-1").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

            // Shutdown cleanup cancels remaining pending attempts
            service.cleanupPendingAttempts()
            jfProvider.canceledSessions shouldHaveSize 3
        }

        test("pollAttempt enforces ownership, >=2s throttling, 120s cooldown, UUID normalization, and conflict safety") {
            val nowMs = AtomicLong(10_000_000L)
            val syncCalls = AtomicInteger(0)
            val serverRepo = mockk<MediaServerRepository>()
            val registry = mockk<MediaServerRegistry>()
            val userRepo = mockk<UserRepository>()
            val accountRepo = mockk<AuthAccountRepository>()
            var nextPoll: SelfLinkProviderPollOutcome = SelfLinkProviderPollOutcome.Pending(opened = true)
            val jfProvider =
                FakeVerificationProvider(
                    serverType = "jellyfin",
                    flowType = SelfLinkFlowType.QUICK_CONNECT,
                    onPoll = { Either.Right(nextPoll) },
                )

            coEvery { accountRepo.findById("acc-alice") } returns Either.Right(activeAccount)
            coEvery { accountRepo.findLinkedMediaUserLinks("acc-alice") } returns Either.Right(emptyList())
            coEvery { serverRepo.findByIdOrSlug("srv-jf") } returns Either.Right(jfServer)
            coEvery { serverRepo.findById("srv-jf") } returns Either.Right(jfServer)
            every { registry.runtimeForRecord(jfServer) } returns runtimeMock(configured = true)

            val service =
                SelfServiceMediaLinkService(
                    mediaServerRepository = serverRepo,
                    mediaServerRegistry = registry,
                    userRepository = userRepo,
                    accountRepository = accountRepo,
                    providers = listOf(jfProvider),
                    syncServerUsers = { syncCalls.incrementAndGet() },
                    clock = { nowMs.get() },
                    idGenerator = { "att-poll" },
                )

            val started = service.startAttempt(cookiePrincipal, "srv-jf").shouldBeRight()

            // Foreign account gets 404 (no attempt existence leak)
            service.pollAttempt(otherPrincipal, started.attemptId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

            // First poll hits upstream and returns OPENED
            val p1 = service.pollAttempt(cookiePrincipal, started.attemptId).shouldBeRight()
            p1.status shouldBe SelfLinkAttemptStatus.OPENED
            jfProvider.pollCalls.get() shouldBe 1

            // Immediate second poll within 2s is throttled server-side (zero upstream poll call)
            nowMs.addAndGet(500L)
            val p2 = service.pollAttempt(cookiePrincipal, started.attemptId).shouldBeRight()
            p2.status shouldBe SelfLinkAttemptStatus.OPENED
            jfProvider.pollCalls.get() shouldBe 1

            // After 2s, provider verifies dashed UUID -> matches dashless DB externalUserId after on-demand sync!
            nowMs.addAndGet(2_000L)
            nextPoll = SelfLinkProviderPollOutcome.Verified(listOf("a1b2c3d4-e5f6-0708-090a-0b0c0d0e0f10"))
            val matchedUser =
                UserRecord(
                    id = "u-jf-alice",
                    serverId = "srv-jf",
                    externalUserId = "a1b2c3d4e5f60708090a0b0c0d0e0f10",
                    username = "alice_jf",
                    displayName = "Alice JF",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            coEvery { userRepo.findByServer("srv-jf") } returnsMany listOf(Either.Right(emptyList()), Either.Right(listOf(matchedUser)))
            coEvery { accountRepo.findAccountIdsByMediaUserIds(listOf("u-jf-alice")) } returns Either.Right(emptyMap())

            val p3 = service.pollAttempt(cookiePrincipal, started.attemptId).shouldBeRight()
            p3.status shouldBe SelfLinkAttemptStatus.CONFIRM_REQUIRED
            p3.candidate shouldBe SelfLinkCandidate("u-jf-alice", "srv-jf", "alice_jf", "Alice JF")
            p3.candidates shouldHaveSize 1
            syncCalls.get() shouldBe 1

            // Subsequent poll in CONFIRM_REQUIRED returns cached state without touching provider again
            nowMs.addAndGet(5_000L)
            service.pollAttempt(cookiePrincipal, started.attemptId).shouldBeRight().status shouldBe SelfLinkAttemptStatus.CONFIRM_REQUIRED
            jfProvider.pollCalls.get() shouldBe 2

            // Second attempt within 120s cooldown does NOT re-run syncServerUsers even when no user matches
            coEvery { userRepo.findByServer("srv-jf") } returns Either.Right(emptyList())
            service.cancelAttempt(cookiePrincipal, started.attemptId).shouldBeRight()
            val a2 = service.startAttempt(cookiePrincipal, "srv-jf").shouldBeRight()
            val missing = service.pollAttempt(cookiePrincipal, a2.attemptId).shouldBeRight()
            missing.status shouldBe SelfLinkAttemptStatus.NOT_FOUND
            syncCalls.get() shouldBe 1

            // PIN-protected-only exclusion with no active matches keeps FAILED status
            nextPoll =
                SelfLinkProviderPollOutcome.Verified(
                    externalUserIds = listOf("a1b2c3d4-e5f6-0708-090a-0b0c0d0e0f10"),
                    pinProtectedProfilesExcluded = true,
                )
            val aPin = service.startAttempt(cookiePrincipal, "srv-jf").shouldBeRight()
            val pinPoll = service.pollAttempt(cookiePrincipal, aPin.attemptId).shouldBeRight()
            pinPoll.status shouldBe SelfLinkAttemptStatus.FAILED
            pinPoll.message.shouldNotBeNull() shouldContain "PIN-protected"
            nextPoll = SelfLinkProviderPollOutcome.Verified(listOf("a1b2c3d4-e5f6-0708-090a-0b0c0d0e0f10"))

            // Deactivated profile fails closed; another account's ownership (including UNCLAIMED) returns generic CONFLICT
            nowMs.addAndGet(130_000L)
            val deactivated = matchedUser.copy(deactivatedAtMs = 5_000L)
            coEvery { userRepo.findByServer("srv-jf") } returns Either.Right(listOf(deactivated))
            val a3 = service.startAttempt(cookiePrincipal, "srv-jf").shouldBeRight()
            val deactPoll = service.pollAttempt(cookiePrincipal, a3.attemptId).shouldBeRight()
            deactPoll.status shouldBe SelfLinkAttemptStatus.FAILED
            deactPoll.message.shouldNotBeNull() shouldContain "no longer active"

            coEvery { userRepo.findByServer("srv-jf") } returns Either.Right(listOf(matchedUser))
            coEvery { accountRepo.findAccountIdsByMediaUserIds(listOf("u-jf-alice")) } returns
                Either.Right(mapOf("u-jf-alice" to "unclaimed-acc-99"))
            val a4 = service.startAttempt(cookiePrincipal, "srv-jf").shouldBeRight()
            val conflictPoll = service.pollAttempt(cookiePrincipal, a4.attemptId).shouldBeRight()
            conflictPoll.status shouldBe SelfLinkAttemptStatus.CONFLICT
            conflictPoll.message.shouldNotBeNull() shouldNotContain "unclaimed"
            conflictPoll.message.shouldNotBeNull() shouldNotContain "acc-99"
        }

        test("confirmAttempt validates allowlist, single/multi candidates, 0->1 callbacks, and consumes attempt") {
            val nowMs = AtomicLong(20_000_000L)
            val serverRepo = mockk<MediaServerRepository>()
            val registry = mockk<MediaServerRegistry>()
            val userRepo = mockk<UserRepository>()
            val accountRepo = mockk<AuthAccountRepository>()
            val linksChangedCalls = mutableListOf<String>()
            val initialLinksCalls = mutableListOf<String>()

            val u1 = UserRecord("u-1", "srv-plex", "1001", "alice_main", "Alice Main", createdAtMs = 1L, updatedAtMs = 1L)
            val u2 = UserRecord("u-2", "srv-plex", "1002", "alice_kids", "Alice Kids", createdAtMs = 1L, updatedAtMs = 1L)

            val plexProvider =
                FakeVerificationProvider(
                    serverType = "plex",
                    flowType = SelfLinkFlowType.PLEX_PIN_OAUTH,
                    onPoll = {
                        Either.Right(
                            SelfLinkProviderPollOutcome.Verified(
                                externalUserIds = listOf("1", "1001", "1002"), // "1" must be ignored!
                                pinProtectedProfilesExcluded = true,
                            ),
                        )
                    },
                )

            coEvery { accountRepo.findById("acc-alice") } returns Either.Right(activeAccount)
            coEvery { accountRepo.findLinkedMediaUserLinks("acc-alice") } returns Either.Right(emptyList())
            coEvery { accountRepo.findLinkedMediaUserIds("acc-alice") } returns Either.Right(emptySet())
            coEvery { serverRepo.findByIdOrSlug("srv-plex") } returns Either.Right(plexServer)
            coEvery { serverRepo.findById("srv-plex") } returns Either.Right(plexServer)
            every { registry.runtimeForRecord(plexServer) } returns runtimeMock(configured = true)
            coEvery { userRepo.findByServer("srv-plex") } returns Either.Right(listOf(u1, u2))
            coEvery { accountRepo.findAccountIdsByMediaUserIds(any()) } returns Either.Right(emptyMap())

            val service =
                SelfServiceMediaLinkService(
                    mediaServerRepository = serverRepo,
                    mediaServerRegistry = registry,
                    userRepository = userRepo,
                    accountRepository = accountRepo,
                    providers = listOf(plexProvider),
                    onAccountLinksChanged = { linksChangedCalls += it },
                    onInitialLinks = { initialLinksCalls += it },
                    clock = { nowMs.get() },
                    idGenerator = { "att-confirm" },
                )

            val started = service.startAttempt(cookiePrincipal, "srv-plex").shouldBeRight()
            // Confirm before poll -> 409
            service.confirmAttempt(cookiePrincipal, started.attemptId, null)
                .shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()

            val polled = service.pollAttempt(cookiePrincipal, started.attemptId).shouldBeRight()
            polled.status shouldBe SelfLinkAttemptStatus.CONFIRM_REQUIRED
            polled.candidate.shouldBeNull()
            polled.candidates.map { it.mediaUserId } shouldBe listOf("u-2", "u-1")
            polled.pinProtectedProfilesExcluded shouldBe true

            // Missing mediaUserId when multiple candidates -> 400; non-allowlisted mediaUserId -> 403
            service.confirmAttempt(cookiePrincipal, started.attemptId, null)
                .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            service.confirmAttempt(cookiePrincipal, started.attemptId, "u-victim")
                .shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()

            // Valid candidate succeeds, consumes attempt, fires onAccountLinksChanged + onInitialLinks
            coEvery {
                accountRepo.addSelfVerifiedMediaUserLink("acc-alice", "u-1", "srv-plex", nowMs.get())
            } returns Either.Right(SelfVerifiedLinkOutcome.Linked)
            val confirmed = service.confirmAttempt(cookiePrincipal, started.attemptId, "u-1").shouldBeRight()
            confirmed.status shouldBe SelfLinkAttemptStatus.LINKED
            confirmed.mediaUserId shouldBe "u-1"
            confirmed.linkSource shouldBe MediaUserLinkSource.SELF_VERIFIED
            linksChangedCalls shouldBe listOf("acc-alice")
            initialLinksCalls shouldBe listOf("acc-alice")

            // Replay after consumption -> 404
            service.confirmAttempt(cookiePrincipal, started.attemptId, "u-1")
                .shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
        }

        test("pollAttempt and confirmAttempt fail closed on mid-attempt allowSelfLinking disable, lock/disable, and MediaUserUnavailable") {
            val nowMs = AtomicLong(30_000_000L)
            val idSeq = AtomicInteger(0)
            val serverRepo = mockk<MediaServerRepository>()
            val registry = mockk<MediaServerRegistry>()
            val userRepo = mockk<UserRepository>()
            val accountRepo = mockk<AuthAccountRepository>()
            val matchedUser =
                UserRecord(
                    id = "u-jf-alice",
                    serverId = "srv-jf",
                    externalUserId = "aabbccdd11223344556677889900aabb",
                    username = "alice_jf",
                    displayName = "Alice JF",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            val jfProvider =
                FakeVerificationProvider(
                    serverType = "jellyfin",
                    flowType = SelfLinkFlowType.QUICK_CONNECT,
                    onPoll = { Either.Right(SelfLinkProviderPollOutcome.Verified(listOf("aabbccdd-1122-3344-5566-77889900aabb"))) },
                )
            val jfRuntime = runtimeMock(configured = true)
            val disabledJfServer = jfServer.copy(allowSelfLinking = false)

            coEvery { accountRepo.findById("acc-alice") } returns Either.Right(activeAccount)
            coEvery { accountRepo.findLinkedMediaUserLinks("acc-alice") } returns Either.Right(emptyList())
            coEvery { accountRepo.findLinkedMediaUserIds("acc-alice") } returns Either.Right(emptySet())
            coEvery { serverRepo.findByIdOrSlug("srv-jf") } returns Either.Right(jfServer)
            coEvery { serverRepo.findById("srv-jf") } returns Either.Right(jfServer)
            every { registry.runtimeForRecord(jfServer) } returns jfRuntime
            every { registry.runtimeForRecord(disabledJfServer) } returns jfRuntime
            coEvery { userRepo.findByServer("srv-jf") } returns Either.Right(listOf(matchedUser))
            coEvery { accountRepo.findAccountIdsByMediaUserIds(listOf("u-jf-alice")) } returns Either.Right(emptyMap())

            val service =
                SelfServiceMediaLinkService(
                    mediaServerRepository = serverRepo,
                    mediaServerRegistry = registry,
                    userRepository = userRepo,
                    accountRepository = accountRepo,
                    providers = listOf(jfProvider),
                    clock = { nowMs.get() },
                    idGenerator = { "att-toctou-${idSeq.incrementAndGet()}" },
                )

            // 1. allowSelfLinking disabled between /start and /poll -> CANCELED without calling provider.poll, attempt evicted
            val a1 = service.startAttempt(cookiePrincipal, "srv-jf").shouldBeRight()
            coEvery { serverRepo.findById("srv-jf") } returns Either.Right(disabledJfServer)
            val p1 = service.pollAttempt(cookiePrincipal, a1.attemptId).shouldBeRight()
            p1.status shouldBe SelfLinkAttemptStatus.CANCELED
            jfProvider.pollCalls.get() shouldBe 0
            jfProvider.canceledSessions shouldHaveSize 1
            service.pollAttempt(cookiePrincipal, a1.attemptId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            coEvery { serverRepo.findById("srv-jf") } returns Either.Right(jfServer)

            // 2. selfLinkLocked=true between /start and /poll -> 403 Forbidden BEFORE upstream poll, attempt evicted
            val a2 = service.startAttempt(cookiePrincipal, "srv-jf").shouldBeRight()
            coEvery { accountRepo.findById("acc-alice") } returns Either.Right(activeAccount.copy(selfLinkLocked = true))
            service.pollAttempt(cookiePrincipal, a2.attemptId).shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            jfProvider.pollCalls.get() shouldBe 0
            jfProvider.canceledSessions shouldHaveSize 2
            service.pollAttempt(cookiePrincipal, a2.attemptId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

            // 3. account disabled between /start and /poll -> 401 Unauthorized BEFORE upstream poll, attempt evicted
            coEvery { accountRepo.findById("acc-alice") } returns Either.Right(activeAccount)
            val a3 = service.startAttempt(cookiePrincipal, "srv-jf").shouldBeRight()
            coEvery { accountRepo.findById("acc-alice") } returns Either.Right(activeAccount.copy(disabled = true))
            service.pollAttempt(cookiePrincipal, a3.attemptId).shouldBeLeft().shouldBeInstanceOf<MiruError.Unauthorized>()
            jfProvider.pollCalls.get() shouldBe 0
            jfProvider.canceledSessions shouldHaveSize 3
            coEvery { accountRepo.findById("acc-alice") } returns Either.Right(activeAccount)

            // 4. allowSelfLinking disabled between /poll and /confirm -> 409 Conflict, attempt evicted
            val a4 = service.startAttempt(cookiePrincipal, "srv-jf").shouldBeRight()
            service.pollAttempt(cookiePrincipal, a4.attemptId).shouldBeRight().status shouldBe SelfLinkAttemptStatus.CONFIRM_REQUIRED
            coEvery { serverRepo.findById("srv-jf") } returns Either.Right(disabledJfServer)
            service.confirmAttempt(cookiePrincipal, a4.attemptId, null).shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
            service.confirmAttempt(cookiePrincipal, a4.attemptId, null).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            coEvery { serverRepo.findById("srv-jf") } returns Either.Right(jfServer)

            // 5. selfLinkLocked=true between /poll and /confirm -> 403 Forbidden, attempt evicted
            val a5 = service.startAttempt(cookiePrincipal, "srv-jf").shouldBeRight()
            service.pollAttempt(cookiePrincipal, a5.attemptId).shouldBeRight().status shouldBe SelfLinkAttemptStatus.CONFIRM_REQUIRED
            coEvery { accountRepo.findById("acc-alice") } returns Either.Right(activeAccount.copy(selfLinkLocked = true))
            service.confirmAttempt(cookiePrincipal, a5.attemptId, null).shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            service.confirmAttempt(cookiePrincipal, a5.attemptId, null).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            coEvery { accountRepo.findById("acc-alice") } returns Either.Right(activeAccount)

            // 6. MediaUserUnavailable (deactivated/deleted user at confirm) -> 409 Conflict, attempt evicted
            val a6 = service.startAttempt(cookiePrincipal, "srv-jf").shouldBeRight()
            service.pollAttempt(cookiePrincipal, a6.attemptId).shouldBeRight().status shouldBe SelfLinkAttemptStatus.CONFIRM_REQUIRED
            coEvery {
                accountRepo.addSelfVerifiedMediaUserLink("acc-alice", "u-jf-alice", "srv-jf", nowMs.get())
            } returns Either.Right(SelfVerifiedLinkOutcome.MediaUserUnavailable)
            val err = service.confirmAttempt(cookiePrincipal, a6.attemptId, null).shouldBeLeft()
            err.shouldBeInstanceOf<MiruError.Conflict>()
            err.message shouldContain "no longer active"
            service.confirmAttempt(cookiePrincipal, a6.attemptId, null).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
        }

        test("cancelAttemptsForServer cancels only target server attempts and leaves other servers intact") {
            val nowMs = AtomicLong(40_000_000L)
            val idSeq = AtomicInteger(0)
            val serverRepo = mockk<MediaServerRepository>()
            val registry = mockk<MediaServerRegistry>()
            val userRepo = mockk<UserRepository>()
            val accountRepo = mockk<AuthAccountRepository>()
            val jfProvider = FakeVerificationProvider("jellyfin", SelfLinkFlowType.QUICK_CONNECT)
            val plexProvider = FakeVerificationProvider("plex", SelfLinkFlowType.PLEX_PIN_OAUTH)

            coEvery { accountRepo.findById("acc-alice") } returns Either.Right(activeAccount)
            coEvery { accountRepo.findLinkedMediaUserLinks("acc-alice") } returns Either.Right(emptyList())
            coEvery { serverRepo.findByIdOrSlug("srv-jf") } returns Either.Right(jfServer)
            coEvery { serverRepo.findByIdOrSlug("srv-plex") } returns Either.Right(plexServer)
            coEvery { serverRepo.findById("srv-jf") } returns Either.Right(jfServer)
            coEvery { serverRepo.findById("srv-plex") } returns Either.Right(plexServer)
            every { registry.runtimeForRecord(jfServer) } returns runtimeMock(configured = true)
            every { registry.runtimeForRecord(plexServer) } returns runtimeMock(configured = true)

            val service =
                SelfServiceMediaLinkService(
                    mediaServerRepository = serverRepo,
                    mediaServerRegistry = registry,
                    userRepository = userRepo,
                    accountRepository = accountRepo,
                    providers = listOf(jfProvider, plexProvider),
                    clock = { nowMs.get() },
                    idGenerator = { "att-cancel-${idSeq.incrementAndGet()}" },
                )

            val jfAttempt = service.startAttempt(cookiePrincipal, "srv-jf").shouldBeRight()
            val plexAttempt = service.startAttempt(cookiePrincipal, "srv-plex").shouldBeRight()

            service.cancelAttemptsForServer("srv-jf")

            jfProvider.canceledSessions shouldHaveSize 1
            plexProvider.canceledSessions.shouldBeEmpty()
            service.pollAttempt(cookiePrincipal, jfAttempt.attemptId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            service.pollAttempt(cookiePrincipal, plexAttempt.attemptId).shouldBeRight().status shouldBe SelfLinkAttemptStatus.PENDING
        }

        test("Silo device login preserves OPENED across throttled polls and filters partner-owned household profiles") {
            val nowMs = AtomicLong(50_000_000L)
            val idSeq = AtomicInteger(0)
            val serverRepo = mockk<MediaServerRepository>()
            val registry = mockk<MediaServerRegistry>()
            val userRepo = mockk<UserRepository>()
            val accountRepo = mockk<AuthAccountRepository>()
            val siloServer =
                MediaServerRecord(
                    id = "srv-silo",
                    slug = "silo",
                    name = "Vault Silo",
                    serverType = MediaServerProviderCatalog.SILO,
                    machineId = "mach-silo",
                    baseUrl = "http://silo.internal:8080",
                    externalUrl = "https://silo.example.com",
                    allowSelfLinking = true,
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            val profileAlice = UserRecord("u-silo-alice", "srv-silo", "prof-a", "alice", "Alice", createdAtMs = 1L, updatedAtMs = 1L)
            val profilePartner =
                UserRecord("u-silo-partner", "srv-silo", "prof-b", "partner", "Partner", createdAtMs = 1L, updatedAtMs = 1L)

            var pollStep = 0
            val siloProvider =
                FakeVerificationProvider(
                    serverType = MediaServerProviderCatalog.SILO,
                    flowType = SelfLinkFlowType.SILO_DEVICE_LOGIN,
                    onStart = { req ->
                        Either.Right(
                            SelfLinkProviderStartResult(
                                session = FakeProviderSession(req.server.id, MediaServerProviderCatalog.SILO, "silo-sess"),
                                code = "ABCD-EFGH",
                                verificationUrl = "https://silo.example.com/activate?user_code=ABCD-EFGH",
                                expiresAtMs = nowMs.get() + 120_000L,
                                pollIntervalSeconds = 3,
                            ),
                        )
                    },
                    onPoll = {
                        when (pollStep++) {
                            0 -> Either.Right(SelfLinkProviderPollOutcome.Pending(opened = true, pollIntervalSeconds = 3))
                            1 -> Either.Right(SelfLinkProviderPollOutcome.Pending(opened = false, pollIntervalSeconds = 3))
                            2 ->
                                Either.Right(
                                    SelfLinkProviderPollOutcome.Verified(
                                        externalUserIds = listOf("prof-a", "prof-b"),
                                        pinProtectedProfilesExcluded = true,
                                    ),
                                )
                            else ->
                                Either.Right(
                                    SelfLinkProviderPollOutcome.Verified(
                                        externalUserIds = emptyList(),
                                        pinProtectedProfilesExcluded = true,
                                    ),
                                )
                        }
                    },
                )

            coEvery { accountRepo.findById("acc-alice") } returns Either.Right(activeAccount)
            coEvery { accountRepo.findLinkedMediaUserLinks("acc-alice") } returns Either.Right(emptyList())
            coEvery { accountRepo.findLinkedMediaUserIds("acc-alice") } returns Either.Right(emptySet())
            coEvery { serverRepo.findByIdOrSlug("srv-silo") } returns Either.Right(siloServer)
            coEvery { serverRepo.findById("srv-silo") } returns Either.Right(siloServer)
            every { registry.runtimeForRecord(siloServer) } returns runtimeMock(configured = true)
            coEvery { userRepo.findByServer("srv-silo") } returns Either.Right(listOf(profileAlice, profilePartner))
            // Partner's Miru account already owns profilePartner; caller should only receive unowned profileAlice
            coEvery { accountRepo.findAccountIdsByMediaUserIds(any()) } returns
                Either.Right(mapOf("u-silo-partner" to "acc-partner"))

            val service =
                SelfServiceMediaLinkService(
                    mediaServerRepository = serverRepo,
                    mediaServerRegistry = registry,
                    userRepository = userRepo,
                    accountRepository = accountRepo,
                    providers = listOf(siloProvider),
                    clock = { nowMs.get() },
                    idGenerator = { "att-silo-${idSeq.incrementAndGet()}" },
                )

            val started = service.startAttempt(cookiePrincipal, "srv-silo").shouldBeRight()
            started.flowType shouldBe SelfLinkFlowType.SILO_DEVICE_LOGIN
            started.verificationUrl shouldBe "https://silo.example.com/activate?user_code=ABCD-EFGH"

            // First poll transitions PENDING -> OPENED
            val p1 = service.pollAttempt(cookiePrincipal, started.attemptId).shouldBeRight()
            p1.status shouldBe SelfLinkAttemptStatus.OPENED
            p1.pollIntervalSeconds shouldBe 3

            // Throttled poll within 3s preserves OPENED without calling upstream provider again
            nowMs.addAndGet(1_000L)
            val pThrottled = service.pollAttempt(cookiePrincipal, started.attemptId).shouldBeRight()
            pThrottled.status shouldBe SelfLinkAttemptStatus.OPENED
            siloProvider.pollCalls.get() shouldBe 1

            // Subsequent non-throttled Pending(opened=false) poll never regresses OPENED back to PENDING
            nowMs.addAndGet(3_000L)
            val pMonotonic = service.pollAttempt(cookiePrincipal, started.attemptId).shouldBeRight()
            pMonotonic.status shouldBe SelfLinkAttemptStatus.OPENED
            siloProvider.pollCalls.get() shouldBe 2

            // Approved poll with 2 household profiles where partner owns prof-b returns ONLY prof-a (never leaks prof-b or partner)
            nowMs.addAndGet(3_000L)
            val pApproved = service.pollAttempt(cookiePrincipal, started.attemptId).shouldBeRight()
            pApproved.status shouldBe SelfLinkAttemptStatus.CONFIRM_REQUIRED
            pApproved.candidate.shouldNotBeNull().mediaUserId shouldBe "u-silo-alice"
            pApproved.candidates.map { it.mediaUserId } shouldBe listOf("u-silo-alice")
            pApproved.pinProtectedProfilesExcluded shouldBe true

            // Confirming partner's profile ID is rejected with 403 Forbidden; confirming allowed profileAlice succeeds
            service.confirmAttempt(cookiePrincipal, started.attemptId, "u-silo-partner")
                .shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            coEvery {
                accountRepo.addSelfVerifiedMediaUserLink("acc-alice", "u-silo-alice", "srv-silo", nowMs.get())
            } returns Either.Right(SelfVerifiedLinkOutcome.Linked)
            val linked = service.confirmAttempt(cookiePrincipal, started.attemptId, "u-silo-alice").shouldBeRight()
            linked.status shouldBe SelfLinkAttemptStatus.LINKED
            linked.mediaUserId shouldBe "u-silo-alice"

            // PIN-only household returns clear user-facing FAILED message
            val pinOnlyAttempt = service.startAttempt(cookiePrincipal, "srv-silo").shouldBeRight()
            val pinOnlyPoll = service.pollAttempt(cookiePrincipal, pinOnlyAttempt.attemptId).shouldBeRight()
            pinOnlyPoll.status shouldBe SelfLinkAttemptStatus.FAILED
            pinOnlyPoll.message.shouldNotBeNull() shouldContain "PIN-protected"
        }
    })
