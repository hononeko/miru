package app.hononeko.miru.adapter.plex

import app.hononeko.miru.adapter.PlexOAuthClientPort
import app.hononeko.miru.adapter.PlexPinPollResult
import app.hononeko.miru.adapter.PlexPinStart
import app.hononeko.miru.adapter.PlexVerifiedUser
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.auth.selflink.SelfLinkFlowType
import app.hononeko.miru.auth.selflink.SelfLinkProviderPollOutcome
import app.hononeko.miru.auth.selflink.SelfLinkProviderSession
import app.hononeko.miru.auth.selflink.SelfLinkProviderStartRequest
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaServerRecord
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk

class PlexSelfLinkVerificationProviderTest :
    FunSpec({
        val server =
            MediaServerRecord(
                id = "srv-plex-1",
                slug = "plex",
                name = "Home Plex",
                serverType = "plex",
                machineId = "plex-mach-1",
                baseUrl = "http://plex.local:32400",
                allowSelfLinking = true,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )
        val sessionSecret = TestCredentials.sessionSecret(seed = "plex-self-link")

        test("isAvailable reflects plexTvBaseUrl and deriveClientIdentifier is deterministic HMAC per account") {
            val oauthClient = mockk<PlexOAuthClientPort>()
            val available = PlexSelfLinkVerificationProvider(oauthClient, sessionSecret, "https://plex.tv")
            val unavailable = PlexSelfLinkVerificationProvider(oauthClient, sessionSecret, "   ")

            available.serverType shouldBe "plex"
            available.flowType shouldBe SelfLinkFlowType.PLEX_PIN_OAUTH
            available.isAvailable() shouldBe true
            unavailable.isAvailable() shouldBe false

            val cid1 = available.deriveClientIdentifier("acc-alice")
            val cid2 = available.deriveClientIdentifier("acc-alice")
            val cidBob = available.deriveClientIdentifier("acc-bob")
            cid1 shouldBe cid2
            cid1 shouldStartWith "miru-link-"
            cid1.length shouldBe "miru-link-".length + 24
            (cid1 == cidBob) shouldBe false
            cid1 shouldNotContain sessionSecret
            cid1 shouldNotContain "acc-alice"

            // Unavailable provider rejects start
            unavailable
                .start(SelfLinkProviderStartRequest(server, "acc-alice", "alice", "Miru (@alice)"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
        }

        test("start and poll verify Plex.tv user ID, discard authToken, reject local owner id 1, and redact secrets") {
            val oauthClient = mockk<PlexOAuthClientPort>()
            val provider = PlexSelfLinkVerificationProvider(oauthClient, sessionSecret, "https://plex.tv")
            val expectedCid = provider.deriveClientIdentifier("acc-alice")
            val pinCode = TestCredentials.token("plex-pin")
            val authToken = TestCredentials.plexToken("plex-ephemeral")
            val authUrl = "https://app.plex.tv/auth#?clientID=$expectedCid&code=$pinCode"

            coEvery {
                oauthClient.createPin(clientIdentifier = expectedCid, deviceName = "Miru (@alice)")
            } returns Either.Right(PlexPinStart(pinId = 9001L, code = pinCode, authUrl = authUrl, expiresAtMs = 500_000L))

            val started =
                provider
                    .start(SelfLinkProviderStartRequest(server, "acc-alice", "alice", "Miru (@alice)"))
                    .shouldBeRight()
            started.authUrl shouldBe authUrl
            started.expiresAtMs shouldBe 500_000L
            started.toString() shouldNotContain pinCode
            started.toString() shouldNotContain authUrl
            started.session.toString() shouldNotContain pinCode

            // Pending
            coEvery {
                oauthClient.pollPin(9001L, pinCode, expectedCid, deviceName = "Miru (@alice)")
            } returns Either.Right(PlexPinPollResult.Pending(490_000L))
            val pending =
                provider.poll(started.session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Pending>()
            pending.expiresAtMs shouldBe 490_000L

            // Expired
            coEvery {
                oauthClient.pollPin(9001L, pinCode, expectedCid, deviceName = "Miru (@alice)")
            } returns Either.Right(PlexPinPollResult.Expired)
            provider.poll(started.session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Expired>()

            // Authorized -> fetches Plex.tv user ID and discards authToken (never calls fetchResources)
            coEvery {
                oauthClient.pollPin(9001L, pinCode, expectedCid, deviceName = "Miru (@alice)")
            } returns Either.Right(PlexPinPollResult.Authorized(authToken))
            coEvery {
                oauthClient.fetchUser(authToken, expectedCid, deviceName = "Miru (@alice)")
            } returns Either.Right(PlexVerifiedUser(id = 420123L, username = "aliceplex", title = "Alice", email = "a@example.test"))

            val verified =
                provider.poll(started.session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Verified>()
            verified.externalUserIds shouldBe listOf("420123")
            verified.toString() shouldNotContain authToken
            coVerify(exactly = 0) { oauthClient.fetchResources(any(), any()) }

            // Local owner placeholder id == 1L is rejected
            coEvery {
                oauthClient.fetchUser(authToken, expectedCid, deviceName = "Miru (@alice)")
            } returns Either.Right(PlexVerifiedUser(id = 1L, username = "owner", title = "Owner", email = null))
            provider.poll(started.session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Failed>()

            // fetchUser error maps to Failed
            coEvery {
                oauthClient.fetchUser(authToken, expectedCid, deviceName = "Miru (@alice)")
            } returns Either.Left(MiruError.UpstreamUnavailable("plex.tv", "timeout"))
            provider.poll(started.session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Failed>()

            // Foreign session fails cleanly
            val foreignSession =
                object : SelfLinkProviderSession {
                    override val serverId: String = server.id
                    override val serverType: String = "jellyfin"
                }
            provider.poll(foreignSession).shouldBeLeft().shouldBeInstanceOf<MiruError.InternalError>()
        }
    })
