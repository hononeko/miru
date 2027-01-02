package app.hononeko.miru.adapter.jellyfin

import app.hononeko.miru.adapter.JellyfinQuickConnectAuthSession
import app.hononeko.miru.adapter.JellyfinQuickConnectClientPort
import app.hononeko.miru.adapter.JellyfinQuickConnectInitiateResult
import app.hononeko.miru.adapter.JellyfinQuickConnectPollOutcome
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
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk

class JellyfinSelfLinkVerificationProviderTest :
    FunSpec({
        val server =
            MediaServerRecord(
                id = "srv-jf-1",
                slug = "jellyfin",
                name = "Home Jellyfin",
                serverType = "jellyfin",
                machineId = "jf-mach-1",
                baseUrl = "http://jellyfin.local:8096",
                allowSelfLinking = true,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )

        test("checkCapabilityWarning returns null when enabled, guidance when disabled, and calm warning when unreachable") {
            val client = mockk<JellyfinQuickConnectClientPort>()
            val provider = JellyfinSelfLinkVerificationProvider(client)

            provider.serverType shouldBe "jellyfin"
            provider.flowType shouldBe SelfLinkFlowType.QUICK_CONNECT
            provider.isAvailable() shouldBe true

            coEvery { client.isQuickConnectEnabled(server.baseUrl) } returns Either.Right(true)
            provider.checkCapabilityWarning(server).shouldBeNull()

            coEvery { client.isQuickConnectEnabled(server.baseUrl) } returns Either.Right(false)
            provider.checkCapabilityWarning(server).shouldNotBeNull() shouldContain "Enable Quick Connect"

            coEvery { client.isQuickConnectEnabled(server.baseUrl) } returns
                Either.Left(MiruError.UpstreamUnavailable("jellyfin", "connection refused"))
            provider.checkCapabilityWarning(server).shouldNotBeNull() shouldContain "Could not verify Quick Connect status"
        }

        test("start fails with 409 Conflict when Quick Connect is disabled upstream") {
            val client = mockk<JellyfinQuickConnectClientPort>()
            coEvery { client.isQuickConnectEnabled(server.baseUrl) } returns Either.Right(false)
            val provider = JellyfinSelfLinkVerificationProvider(client)

            val err =
                provider
                    .start(
                        SelfLinkProviderStartRequest(
                            server = server,
                            accountId = "acc-1",
                            username = "alice",
                            deviceName = "Miru (@alice)",
                        ),
                    ).shouldBeLeft()
            err.shouldBeInstanceOf<MiruError.Conflict>()
            err.message shouldContain "Quick Connect is disabled"
        }

        test("start and poll verify non-admin viewer, redact secrets, mint no API key, and always logout in finally") {
            val client = mockk<JellyfinQuickConnectClientPort>(relaxed = true)
            val secret = TestCredentials.token("jf-qc-secret")
            val tempAccessToken = TestCredentials.token("jf-qc-access")
            val deviceId = "miru-self-link-ephemeral-1"

            coEvery { client.isQuickConnectEnabled(server.baseUrl) } returns Either.Right(true)
            coEvery {
                client.initiateQuickConnect(server.baseUrl, deviceId, deviceName = "Miru (@alice)")
            } returns Either.Right(JellyfinQuickConnectInitiateResult(secret = secret, code = "849201", dateAddedMs = null))

            val provider = JellyfinSelfLinkVerificationProvider(client, idGenerator = { "ephemeral-1" })
            val started =
                provider
                    .start(
                        SelfLinkProviderStartRequest(
                            server = server,
                            accountId = "acc-1",
                            username = "alice",
                            deviceName = "Miru (@alice)",
                        ),
                    ).shouldBeRight()

            started.code shouldBe "849201"
            started.toString() shouldNotContain "849201"
            started.toString() shouldNotContain secret
            started.session.toString() shouldNotContain secret

            // Pending
            coEvery {
                client.checkQuickConnect(server.baseUrl, secret, deviceId, deviceName = "Miru (@alice)")
            } returns Either.Right(JellyfinQuickConnectPollOutcome.Pending)
            provider.poll(started.session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Pending>()

            // Expired
            coEvery {
                client.checkQuickConnect(server.baseUrl, secret, deviceId, deviceName = "Miru (@alice)")
            } returns Either.Right(JellyfinQuickConnectPollOutcome.Expired)
            provider.poll(started.session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Expired>()

            // Authenticated non-admin user -> verifies userId, mints no API key, logs out temporary session
            coEvery {
                client.checkQuickConnect(server.baseUrl, secret, deviceId, deviceName = "Miru (@alice)")
            } returns Either.Right(JellyfinQuickConnectPollOutcome.Authenticated)
            coEvery {
                client.authenticateWithQuickConnect(server.baseUrl, secret, deviceId, deviceName = "Miru (@alice)")
            } returns
                Either.Right(
                    JellyfinQuickConnectAuthSession(
                        accessToken = tempAccessToken,
                        userId = "a1b2c3d4e5f60708090a0b0c0d0e0f10",
                        userName = "alice_jf",
                        isAdministrator = false,
                    ),
                )

            val verified =
                provider
                    .poll(started.session)
                    .shouldBeRight()
                    .shouldBeInstanceOf<SelfLinkProviderPollOutcome.Verified>()
            verified.externalUserIds shouldBe listOf("a1b2c3d4e5f60708090a0b0c0d0e0f10")
            coVerify(exactly = 1) {
                client.logoutSessionBestEffort(server.baseUrl, tempAccessToken, deviceId, deviceName = "Miru (@alice)")
            }
            coVerify(exactly = 0) { client.createApiKey(any(), any(), any(), any()) }

            // Blank userId still triggers logoutSessionBestEffort and returns Failed
            coEvery {
                client.authenticateWithQuickConnect(server.baseUrl, secret, deviceId, deviceName = "Miru (@alice)")
            } returns
                Either.Right(
                    JellyfinQuickConnectAuthSession(
                        accessToken = tempAccessToken,
                        userId = "   ",
                        userName = "alice_jf",
                        isAdministrator = false,
                    ),
                )
            provider.poll(started.session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Failed>()
            coVerify(exactly = 2) {
                client.logoutSessionBestEffort(server.baseUrl, tempAccessToken, deviceId, deviceName = "Miru (@alice)")
            }

            // Auth exchange error returns Failed
            coEvery {
                client.authenticateWithQuickConnect(server.baseUrl, secret, deviceId, deviceName = "Miru (@alice)")
            } returns Either.Left(MiruError.Unauthorized("rejected"))
            provider.poll(started.session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Failed>()

            // Wrong session type fails cleanly with InternalError
            val foreignSession =
                object : SelfLinkProviderSession {
                    override val serverId: String = server.id
                    override val serverType: String = "plex"
                }
            provider.poll(foreignSession).shouldBeLeft().shouldBeInstanceOf<MiruError.InternalError>()
        }

        test("start populates redacted verificationUrl only when externalUrl is valid and never falls back to baseUrl") {
            val client = mockk<JellyfinQuickConnectClientPort>(relaxed = true)
            val secret = TestCredentials.token("jf-qc-url-secret")
            coEvery { client.isQuickConnectEnabled(server.baseUrl) } returns Either.Right(true)
            coEvery {
                client.initiateQuickConnect(server.baseUrl, any(), deviceName = "Miru (@alice)")
            } returns Either.Right(JellyfinQuickConnectInitiateResult(secret = secret, code = "654321", dateAddedMs = null))

            val provider = JellyfinSelfLinkVerificationProvider(client, idGenerator = { "url-1" })

            // Valid externalUrl -> populates verificationUrl with trailing slash stripped and code encoded; toString redacts it
            val withExternal =
                provider
                    .start(
                        SelfLinkProviderStartRequest(
                            server = server.copy(externalUrl = "https://jf.example.com/"),
                            accountId = "acc-1",
                            username = "alice",
                            deviceName = "Miru (@alice)",
                        ),
                    ).shouldBeRight()
            withExternal.verificationUrl shouldBe "https://jf.example.com/web/#/quickconnect?code=654321"
            withExternal.toString() shouldNotContain "jf.example.com"
            withExternal.toString() shouldNotContain "654321"
            withExternal.toString() shouldContain "verificationUrl=***"

            // Null externalUrl -> verificationUrl is null (never falls back to internal baseUrl)
            val withoutExternal =
                provider
                    .start(
                        SelfLinkProviderStartRequest(
                            server = server.copy(externalUrl = null),
                            accountId = "acc-1",
                            username = "alice",
                            deviceName = "Miru (@alice)",
                        ),
                    ).shouldBeRight()
            withoutExternal.verificationUrl.shouldBeNull()

            // Unsafe externalUrl (userinfo / non-http scheme) -> verificationUrl is null
            val unsafeExternal =
                provider
                    .start(
                        SelfLinkProviderStartRequest(
                            server = server.copy(externalUrl = "https://user:pass@jf.example.com"),
                            accountId = "acc-1",
                            username = "alice",
                            deviceName = "Miru (@alice)",
                        ),
                    ).shouldBeRight()
            unsafeExternal.verificationUrl.shouldBeNull()
        }
    })
