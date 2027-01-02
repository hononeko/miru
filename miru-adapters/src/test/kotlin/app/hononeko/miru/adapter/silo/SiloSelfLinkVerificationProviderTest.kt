package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.SILO_DEVICE_LOGIN_DEFAULT_PLATFORM
import app.hononeko.miru.adapter.SiloDeviceAccountInfo
import app.hononeko.miru.adapter.SiloDeviceLoginCapability
import app.hononeko.miru.adapter.SiloDeviceLoginClientPort
import app.hononeko.miru.adapter.SiloDeviceLoginPollOutcome
import app.hononeko.miru.adapter.SiloDeviceLoginStartResult
import app.hononeko.miru.adapter.SiloDeviceProfileInfo
import app.hononeko.miru.adapter.SiloDeviceSessionBinding
import app.hononeko.miru.adapter.SiloProfilesOutcome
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
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException

class SiloSelfLinkVerificationProviderTest :
    FunSpec({
        val server =
            MediaServerRecord(
                id = "srv-silo-1",
                slug = "silo",
                name = "Vault Silo",
                serverType = "silo",
                machineId = "silo-mach-1",
                baseUrl = "http://silo.internal:8080",
                externalUrl = "https://silo.example.com",
                allowSelfLinking = true,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )

        val fixedBinding =
            SiloDeviceSessionBinding.fromRawSecret(
                ByteArray(SiloDeviceSessionBinding.RAW_SECRET_BYTE_LENGTH) { idx -> (idx + 1).toByte() },
            )

        fun startReq(target: MediaServerRecord = server) =
            SelfLinkProviderStartRequest(
                server = target,
                accountId = "acc-1",
                username = "alice",
                deviceName = "Miru (@alice)",
            )

        test("checkCapabilityWarning returns null when available, guidance when disabled, and calm warning when unreachable") {
            val client = mockk<SiloDeviceLoginClientPort>()
            val provider = SiloSelfLinkVerificationProvider(client)

            provider.serverType shouldBe "silo"
            provider.flowType shouldBe SelfLinkFlowType.SILO_DEVICE_LOGIN
            provider.isAvailable().shouldBeTrue()

            coEvery { client.getCapability(server.baseUrl) } returns
                Either.Right(SiloDeviceLoginCapability(state = "available", cancel = true, openedSignal = true, sessionBinding = true))
            provider.checkCapabilityWarning(server).shouldBeNull()

            coEvery { client.getCapability(server.baseUrl) } returns
                Either.Right(SiloDeviceLoginCapability.NOT_CONFIGURED)
            provider.checkCapabilityWarning(server).shouldNotBeNull() shouldContain "Device Login"

            coEvery { client.getCapability(server.baseUrl) } returns
                Either.Left(MiruError.UpstreamUnavailable("silo", "connection refused"))
            provider.checkCapabilityWarning(server).shouldNotBeNull() shouldContain "Could not verify Device Login status"
        }

        test("start rejects unavailable capability, toggles session binding, clamps poll interval, and enforces verificationUrl origin") {
            val client = mockk<SiloDeviceLoginClientPort>(relaxed = true)
            val deviceCode = TestCredentials.token(prefix = "dev", seed = "silo-provider-start")
            val provider = SiloSelfLinkVerificationProvider(client, bindingGenerator = { fixedBinding })

            // Unavailable capability -> 409 Conflict
            coEvery { client.getCapability(server.baseUrl) } returns Either.Right(SiloDeviceLoginCapability.NOT_CONFIGURED)
            provider.start(startReq()).shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()

            // Available with session_binding=true and matching externalUrl origin (including default :443 port)
            coEvery { client.getCapability(server.baseUrl) } returns
                Either.Right(SiloDeviceLoginCapability(state = "available", cancel = true, openedSignal = true, sessionBinding = true))
            coEvery {
                client.startDeviceLogin(
                    baseUrl = server.baseUrl,
                    deviceName = "Miru (@alice)",
                    devicePlatform = SILO_DEVICE_LOGIN_DEFAULT_PLATFORM,
                    binding = fixedBinding.binding,
                )
            } returns
                Either.Right(
                    SiloDeviceLoginStartResult(
                        deviceCode = deviceCode,
                        userCode = "ABCD-EFGH",
                        verificationUri = "https://silo.example.com/activate",
                        verificationUriComplete = "https://silo.example.com:443/activate?user_code=ABCD-EFGH",
                        expiresAtMs = 99_000L,
                        pollIntervalSeconds = 1,
                    ),
                )

            val startedBound = provider.start(startReq()).shouldBeRight()
            assertSoftly(startedBound) {
                code shouldBe "ABCD-EFGH"
                verificationUrl shouldBe "https://silo.example.com:443/activate?user_code=ABCD-EFGH"
                expiresAtMs shouldBe 99_000L
                pollIntervalSeconds shouldBe 2 // clamped up from 1
            }
            startedBound.toString().let { rendered ->
                rendered shouldNotContain "ABCD-EFGH"
                rendered shouldNotContain deviceCode
                rendered shouldNotContain fixedBinding.bindingSecret
            }
            startedBound.session.toString().let { rendered ->
                rendered shouldNotContain deviceCode
                rendered shouldNotContain fixedBinding.bindingSecret
            }

            // cancelBestEffort invokes upstream cancel when capability.cancel == true
            provider.cancelBestEffort(startedBound.session)
            coVerify(exactly = 1) { client.cancelBestEffort(server.baseUrl, deviceCode) }

            // session_binding=false omits binding & binding_secret, cancel=false skips upstream cancel, interval > 10 clamped to 10
            coEvery { client.getCapability(server.baseUrl) } returns
                Either.Right(SiloDeviceLoginCapability(state = "available", cancel = false, openedSignal = false, sessionBinding = false))
            coEvery {
                client.startDeviceLogin(
                    baseUrl = server.baseUrl,
                    deviceName = "Miru (@alice)",
                    devicePlatform = SILO_DEVICE_LOGIN_DEFAULT_PLATFORM,
                    binding = null,
                )
            } returns
                Either.Right(
                    SiloDeviceLoginStartResult(
                        deviceCode = deviceCode,
                        userCode = "WXYZ-1234",
                        verificationUri = "https://silo.example.com/activate",
                        verificationUriComplete = null,
                        expiresAtMs = null,
                        pollIntervalSeconds = 30,
                    ),
                )

            val startedUnbound = provider.start(startReq()).shouldBeRight()
            startedUnbound.verificationUrl shouldBe "https://silo.example.com/activate"
            startedUnbound.pollIntervalSeconds shouldBe 10 // clamped down from 30
            provider.cancelBestEffort(startedUnbound.session)
            coVerify(exactly = 1) { client.cancelBestEffort(any(), any()) } // not called again!

            // Poll on unbound session passes bindingSecret = null
            coEvery { client.pollDeviceLogin(server.baseUrl, deviceCode, null) } returns
                Either.Right(SiloDeviceLoginPollOutcome.Pending(opened = false, pollAfterSeconds = null, expiresAtMs = null))
            provider.poll(startedUnbound.session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Pending>()

            // verificationUrl origin validation: null externalUrl, baseUrl mismatch, attacker host, userinfo, control chars, javascript:
            val unsafeCandidates =
                listOf(
                    server.copy(externalUrl = null) to "https://silo.example.com/activate",
                    server.copy(externalUrl = "   ") to "https://silo.example.com/activate",
                    server to "http://silo.internal:8080/activate",
                    server to "https://evil.example.com/activate",
                    server to "https://user:pass@silo.example.com/activate",
                    server to "https://silo.example.com/activate\nLocation: evil",
                    server to "javascript:alert(1)",
                )
            for ((targetServer, candidateUrl) in unsafeCandidates) {
                coEvery { client.getCapability(targetServer.baseUrl) } returns
                    Either.Right(SiloDeviceLoginCapability(state = "available", sessionBinding = false))
                coEvery {
                    client.startDeviceLogin(
                        baseUrl = targetServer.baseUrl,
                        deviceName = "Miru (@alice)",
                        devicePlatform = SILO_DEVICE_LOGIN_DEFAULT_PLATFORM,
                        binding = null,
                    )
                } returns
                    Either.Right(
                        SiloDeviceLoginStartResult(
                            deviceCode = deviceCode,
                            userCode = "SAFE-0001",
                            verificationUri = candidateUrl,
                            verificationUriComplete = candidateUrl,
                            expiresAtMs = null,
                            pollIntervalSeconds = null,
                        ),
                    )
                val res = provider.start(startReq(targetServer)).shouldBeRight()
                res.verificationUrl.shouldBeNull()
                res.pollIntervalSeconds shouldBe 3 // default when upstream omits interval
            }

            // Fallback from rejected/off-origin or oversized verificationUriComplete to safe same-origin verificationUri
            val rejectedCompletes =
                listOf(
                    "https://evil.example.com/activate?user_code=FALL-1234",
                    "https://silo.example.com/activate?" + "a".repeat(2_050),
                )
            for (badComplete in rejectedCompletes) {
                coEvery { client.getCapability(server.baseUrl) } returns
                    Either.Right(SiloDeviceLoginCapability(state = "available", sessionBinding = false))
                coEvery {
                    client.startDeviceLogin(
                        baseUrl = server.baseUrl,
                        deviceName = "Miru (@alice)",
                        devicePlatform = SILO_DEVICE_LOGIN_DEFAULT_PLATFORM,
                        binding = null,
                    )
                } returns
                    Either.Right(
                        SiloDeviceLoginStartResult(
                            deviceCode = deviceCode,
                            userCode = "FALL-1234",
                            verificationUri = "https://silo.example.com/activate",
                            verificationUriComplete = badComplete,
                            expiresAtMs = null,
                            pollIntervalSeconds = 3,
                        ),
                    )
                val fallbackRes = provider.start(startReq()).shouldBeRight()
                fallbackRes.verificationUrl shouldBe "https://silo.example.com/activate"
            }
        }

        test("poll maps pending/opened/terminal outcomes and rejects foreign session types") {
            val client = mockk<SiloDeviceLoginClientPort>(relaxed = true)
            val deviceCode = TestCredentials.token(prefix = "dev", seed = "silo-poll-outcomes")
            val provider = SiloSelfLinkVerificationProvider(client, bindingGenerator = { fixedBinding })

            coEvery { client.getCapability(server.baseUrl) } returns
                Either.Right(SiloDeviceLoginCapability(state = "available", sessionBinding = true))
            coEvery {
                client.startDeviceLogin(server.baseUrl, "Miru (@alice)", SILO_DEVICE_LOGIN_DEFAULT_PLATFORM, fixedBinding.binding)
            } returns
                Either.Right(
                    SiloDeviceLoginStartResult(
                        deviceCode = deviceCode,
                        userCode = "POLL-0001",
                        verificationUri = null,
                        verificationUriComplete = null,
                        expiresAtMs = 50_000L,
                        pollIntervalSeconds = 3,
                    ),
                )
            val session = provider.start(startReq()).shouldBeRight().session

            // Pending with opened=true and clamped poll_after
            coEvery { client.pollDeviceLogin(server.baseUrl, deviceCode, fixedBinding.bindingSecret) } returns
                Either.Right(SiloDeviceLoginPollOutcome.Pending(opened = true, pollAfterSeconds = 20, expiresAtMs = 45_000L))
            val pending = provider.poll(session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Pending>()
            assertSoftly(pending) {
                opened.shouldBeTrue()
                pollIntervalSeconds shouldBe 10
                expiresAtMs shouldBe 45_000L
            }

            // Denied
            coEvery { client.pollDeviceLogin(server.baseUrl, deviceCode, fixedBinding.bindingSecret) } returns
                Either.Right(SiloDeviceLoginPollOutcome.Denied)
            provider.poll(session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Denied>()

            // Canceled
            coEvery { client.pollDeviceLogin(server.baseUrl, deviceCode, fixedBinding.bindingSecret) } returns
                Either.Right(SiloDeviceLoginPollOutcome.Canceled)
            provider.poll(session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Canceled>()

            // Expired & Consumed
            coEvery { client.pollDeviceLogin(server.baseUrl, deviceCode, fixedBinding.bindingSecret) } returns
                Either.Right(SiloDeviceLoginPollOutcome.Expired)
            provider.poll(session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Expired>()

            coEvery { client.pollDeviceLogin(server.baseUrl, deviceCode, fixedBinding.bindingSecret) } returns
                Either.Right(SiloDeviceLoginPollOutcome.Consumed)
            provider.poll(session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Expired>()

            // Foreign session rejected on poll and ignored on cancelBestEffort
            val foreignSession =
                object : SelfLinkProviderSession {
                    override val serverId: String = server.id
                    override val serverType: String = "jellyfin"
                }
            provider.poll(foreignSession).shouldBeLeft().shouldBeInstanceOf<MiruError.InternalError>()
            provider.cancelBestEffort(foreignSession)
        }

        test("poll handles approved profiles (0/1/multi/PIN/profileId/password_change_required) and ALWAYS calls logoutBestEffort") {
            val client = mockk<SiloDeviceLoginClientPort>(relaxed = true)
            val deviceCode = TestCredentials.token(prefix = "dev", seed = "silo-approved")
            val accessToken = TestCredentials.token(prefix = "acc", seed = "silo-approved-access")
            val provider = SiloSelfLinkVerificationProvider(client, bindingGenerator = { fixedBinding })
            val alice = SiloDeviceAccountInfo(id = "acc-silo-1", username = "alice")

            coEvery { client.getCapability(server.baseUrl) } returns
                Either.Right(SiloDeviceLoginCapability(state = "available", sessionBinding = true))
            coEvery {
                client.startDeviceLogin(server.baseUrl, "Miru (@alice)", SILO_DEVICE_LOGIN_DEFAULT_PLATFORM, fixedBinding.binding)
            } returns
                Either.Right(
                    SiloDeviceLoginStartResult(
                        deviceCode = deviceCode,
                        userCode = "APPR-0001",
                        verificationUri = null,
                        verificationUriComplete = null,
                        expiresAtMs = null,
                        pollIntervalSeconds = 3,
                    ),
                )
            val session = provider.start(startReq()).shouldBeRight().session

            // 1. profileId bound shortcut skips /profiles and logs out
            coEvery { client.pollDeviceLogin(server.baseUrl, deviceCode, fixedBinding.bindingSecret) } returns
                Either.Right(SiloDeviceLoginPollOutcome.Approved(accessToken = accessToken, user = alice, profileId = "prof-bound"))
            val boundRes = provider.poll(session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Verified>()
            boundRes.externalUserIds shouldContainExactly listOf("prof-bound")
            boundRes.pinProtectedProfilesExcluded.shouldBeFalse()
            coVerify(exactly = 1) { client.logoutBestEffort(server.baseUrl, accessToken) }
            coVerify(exactly = 0) { client.listProfiles(any(), any()) }

            // 2. 0 profiles -> falls back to account.id (matching SiloMapper.mapUsersAndProfiles)
            coEvery { client.pollDeviceLogin(server.baseUrl, deviceCode, fixedBinding.bindingSecret) } returns
                Either.Right(SiloDeviceLoginPollOutcome.Approved(accessToken = accessToken, user = alice, profileId = null))
            coEvery { client.listProfiles(server.baseUrl, accessToken) } returns
                Either.Right(SiloProfilesOutcome.Loaded(emptyList()))
            val zeroProfiles = provider.poll(session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Verified>()
            zeroProfiles.externalUserIds shouldContainExactly listOf("acc-silo-1")
            zeroProfiles.pinProtectedProfilesExcluded.shouldBeFalse()

            // 3. 1 non-PIN profile -> verified single profile
            coEvery { client.listProfiles(server.baseUrl, accessToken) } returns
                Either.Right(SiloProfilesOutcome.Loaded(listOf(SiloDeviceProfileInfo(id = "prof-1", name = "Alice", hasPin = false))))
            val singleNonPin = provider.poll(session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Verified>()
            singleNonPin.externalUserIds shouldContainExactly listOf("prof-1")
            singleNonPin.pinProtectedProfilesExcluded.shouldBeFalse()

            // 4. 1 PIN-protected profile -> excluded (empty externalUserIds + pinProtectedProfilesExcluded=true)
            coEvery { client.listProfiles(server.baseUrl, accessToken) } returns
                Either.Right(SiloProfilesOutcome.Loaded(listOf(SiloDeviceProfileInfo(id = "prof-pin", name = "Admin", hasPin = true))))
            val singlePin = provider.poll(session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Verified>()
            singlePin.externalUserIds.shouldBeEmpty()
            singlePin.pinProtectedProfilesExcluded.shouldBeTrue()

            // 5. Multi-profile household (2 non-PIN + 1 PIN) -> returns eligible non-PIN IDs with pinProtectedProfilesExcluded=true
            coEvery { client.listProfiles(server.baseUrl, accessToken) } returns
                Either.Right(
                    SiloProfilesOutcome.Loaded(
                        listOf(
                            SiloDeviceProfileInfo(id = "prof-a", name = "Alice", hasPin = false, isPrimary = true),
                            SiloDeviceProfileInfo(id = "prof-b", name = "Kids", hasPin = false, isChild = true),
                            SiloDeviceProfileInfo(id = "prof-c", name = "Parents", hasPin = true),
                        ),
                    ),
                )
            val multiHousehold = provider.poll(session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Verified>()
            multiHousehold.externalUserIds shouldContainExactly listOf("prof-a", "prof-b")
            multiHousehold.pinProtectedProfilesExcluded.shouldBeTrue()

            // 6. password_change_required via 403 on /profiles -> Failed + logout
            coEvery { client.listProfiles(server.baseUrl, accessToken) } returns
                Either.Right(SiloProfilesOutcome.PasswordChangeRequired)
            val pw403 = provider.poll(session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Failed>()
            pw403.message shouldContain "password change"

            // 7. listProfiles upstream error -> Failed + logout
            coEvery { client.listProfiles(server.baseUrl, accessToken) } returns
                Either.Left(MiruError.UpstreamUnavailable("silo", "500"))
            provider.poll(session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Failed>()

            // 8. password_change_required on tokens.user -> Failed + logout without calling /profiles
            coEvery { client.pollDeviceLogin(server.baseUrl, deviceCode, fixedBinding.bindingSecret) } returns
                Either.Right(
                    SiloDeviceLoginPollOutcome.Approved(
                        accessToken = accessToken,
                        user = alice.copy(passwordChangeRequired = true),
                        profileId = null,
                    ),
                )
            val pwUser = provider.poll(session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Failed>()
            pwUser.message shouldContain "password change"

            // 9. Missing tokens.user falls back to /account/me; password_change_required and error both call logout
            coEvery { client.pollDeviceLogin(server.baseUrl, deviceCode, fixedBinding.bindingSecret) } returns
                Either.Right(SiloDeviceLoginPollOutcome.Approved(accessToken = accessToken, user = null, profileId = null))
            coEvery { client.getCurrentAccount(server.baseUrl, accessToken) } returns
                Either.Right(alice.copy(passwordChangeRequired = true))
            val pwMe = provider.poll(session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Failed>()
            pwMe.message shouldContain "password change"

            coEvery { client.getCurrentAccount(server.baseUrl, accessToken) } returns
                Either.Left(MiruError.UpstreamUnavailable("silo", "timeout"))
            provider.poll(session).shouldBeRight().shouldBeInstanceOf<SelfLinkProviderPollOutcome.Failed>()

            // 10. Coroutine cancellation during profile inspection still invokes logoutBestEffort via NonCancellable
            coEvery { client.pollDeviceLogin(server.baseUrl, deviceCode, fixedBinding.bindingSecret) } returns
                Either.Right(SiloDeviceLoginPollOutcome.Approved(accessToken = accessToken, user = alice, profileId = null))
            coEvery { client.listProfiles(server.baseUrl, accessToken) } throws CancellationException("client disconnected")
            shouldThrow<CancellationException> {
                provider.poll(session)
            }

            // Verify logoutBestEffort was invoked on EVERY SINGLE ONE of the 11 approved polls above
            coVerify(exactly = 11) { client.logoutBestEffort(server.baseUrl, accessToken) }
        }
    })
