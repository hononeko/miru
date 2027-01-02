package app.hononeko.miru.adapter

import app.hononeko.miru.auth.TestCredentials
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat

class SiloDeviceLoginModelsTest :
    FunSpec({
        val base64UrlNoPad = Base64.getUrlEncoder().withoutPadding()
        val base64UrlDecoder = Base64.getUrlDecoder()
        val base64UrlTokenPattern = Regex("^[A-Za-z0-9_-]{43}$")

        test("SiloDeviceSessionBinding hashes raw decoded binding_secret bytes with SHA-256 matching Silo wire contract") {
            val zeroBytes = ByteArray(SiloDeviceSessionBinding.RAW_SECRET_BYTE_LENGTH) { 0 }
            val fromZeros = SiloDeviceSessionBinding.fromRawSecret(zeroBytes)

            // Known NIST SHA-256(32 zero bytes)
            val expectedZeroDigest =
                HexFormat.of().parseHex("66687aadf862bd776c8fc18b8e9f8e20089714856ee233b3902a591d0d5f2925")
            val expectedZeroBinding = base64UrlNoPad.encodeToString(expectedZeroDigest)
            val asciiHashedBinding =
                base64UrlNoPad.encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(fromZeros.bindingSecret.toByteArray(Charsets.UTF_8)),
                )

            assertSoftly(fromZeros) {
                bindingSecret shouldMatch base64UrlTokenPattern
                binding shouldMatch base64UrlTokenPattern
                bindingSecret shouldBe "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
                binding shouldBe expectedZeroBinding
                binding shouldNotBe asciiHashedBinding
            }

            // Verify arbitrary deterministic 32-byte secret matches Silo's deviceLoginBindingMatches algorithm
            val sampleRaw = ByteArray(SiloDeviceSessionBinding.RAW_SECRET_BYTE_LENGTH) { idx -> (idx * 7 + 13).toByte() }
            val sample = SiloDeviceSessionBinding.fromRawSecret(sampleRaw)
            val decodedRaw = base64UrlDecoder.decode(sample.bindingSecret)
            decodedRaw.contentEquals(sampleRaw).shouldBeTrue()
            val recomputedBinding =
                base64UrlNoPad.encodeToString(MessageDigest.getInstance("SHA-256").digest(decodedRaw))
            sample.binding shouldBe recomputedBinding
            sample.binding shouldMatch base64UrlTokenPattern
            sample.bindingSecret shouldMatch base64UrlTokenPattern
        }

        test("SiloDeviceSessionBinding.generate produces fresh valid 43-char pairs and fromRawSecret rejects wrong sizes") {
            val first = SiloDeviceSessionBinding.generate()
            val second = SiloDeviceSessionBinding.generate()

            first.bindingSecret shouldMatch base64UrlTokenPattern
            first.binding shouldMatch base64UrlTokenPattern
            second.bindingSecret shouldMatch base64UrlTokenPattern
            second.binding shouldMatch base64UrlTokenPattern
            first.bindingSecret shouldNotBe second.bindingSecret
            first.binding shouldNotBe second.binding

            val decodedFirst = base64UrlDecoder.decode(first.bindingSecret)
            decodedFirst.size shouldBe SiloDeviceSessionBinding.RAW_SECRET_BYTE_LENGTH
            val recomputedFirst =
                base64UrlNoPad.encodeToString(MessageDigest.getInstance("SHA-256").digest(decodedFirst))
            first.binding shouldBe recomputedFirst

            shouldThrow<IllegalArgumentException> { SiloDeviceSessionBinding.fromRawSecret(ByteArray(0)) }
            shouldThrow<IllegalArgumentException> { SiloDeviceSessionBinding.fromRawSecret(ByteArray(31)) }
            shouldThrow<IllegalArgumentException> { SiloDeviceSessionBinding.fromRawSecret(ByteArray(33)) }
        }

        test("SiloDeviceLoginCapability.isAvailable reflects available state case-insensitively") {
            SiloDeviceLoginCapability(state = "available").isAvailable.shouldBeTrue()
            SiloDeviceLoginCapability(state = "AVAILABLE").isAvailable.shouldBeTrue()
            SiloDeviceLoginCapability(state = "not_configured").isAvailable.shouldBeFalse()
            SiloDeviceLoginCapability.NOT_CONFIGURED.isAvailable.shouldBeFalse()
            SiloDeviceLoginCapability.NOT_CONFIGURED.state shouldBe SiloDeviceLoginCapability.STATE_NOT_CONFIGURED
        }

        test("sensitive device login models redact all secrets, codes, and tokens in toString") {
            val binding = SiloDeviceSessionBinding.generate()
            val deviceCode = TestCredentials.token(prefix = "dev", seed = "device-code")
            val userCode = "WXYZ-9876"
            val matchCode = "MATCH-42"
            val accessToken = TestCredentials.token(prefix = "acc", seed = "access-token")
            val refreshToken = TestCredentials.token(prefix = "ref", seed = "refresh-token")
            val profileToken = TestCredentials.token(prefix = "prof", seed = "profile-token")

            binding.toString() shouldNotContain binding.bindingSecret

            val startResult =
                SiloDeviceLoginStartResult(
                    deviceCode = deviceCode,
                    userCode = userCode,
                    verificationUri = "https://silo.example.test/activate",
                    verificationUriComplete = "https://silo.example.test/activate?user_code=$userCode",
                    expiresAtMs = 1_767_350_000_000L,
                    pollIntervalSeconds = 5,
                    matchCode = matchCode,
                )
            startResult.toString().let { rendered ->
                rendered shouldNotContain deviceCode
                rendered shouldNotContain userCode
                rendered shouldNotContain matchCode
            }

            val approved =
                SiloDeviceLoginPollOutcome.Approved(
                    accessToken = accessToken,
                    user = SiloDeviceAccountInfo(id = "u-1", username = "alice", email = "alice@example.test"),
                    profileId = "p-1",
                    refreshToken = refreshToken,
                    profileToken = profileToken,
                    sessionExpiresAtMs = 1_767_360_000_000L,
                )
            approved.toString().let { rendered ->
                rendered shouldNotContain accessToken
                rendered shouldNotContain refreshToken
                rendered shouldNotContain profileToken
            }

            val approvedMinimal =
                SiloDeviceLoginPollOutcome.Approved(
                    accessToken = accessToken,
                    user = null,
                    profileId = null,
                )
            approvedMinimal.toString() shouldNotContain accessToken

            val startResultMinimal =
                SiloDeviceLoginStartResult(
                    deviceCode = deviceCode,
                    userCode = userCode,
                    verificationUri = null,
                    verificationUriComplete = null,
                    expiresAtMs = null,
                    pollIntervalSeconds = null,
                )
            startResultMinimal.toString().let { rendered ->
                rendered shouldNotContain deviceCode
                rendered shouldNotContain userCode
            }
        }

        test("device profile info, poll outcomes, and profile outcomes preserve defaults and fields") {
            val profile = SiloDeviceProfileInfo(id = "p-1", name = "Main")
            assertSoftly(profile) {
                id shouldBe "p-1"
                name shouldBe "Main"
                hasPin.shouldBeFalse()
                isPrimary.shouldBeFalse()
                isChild.shouldBeFalse()
                avatarUrl shouldBe null
            }

            val pending = SiloDeviceLoginPollOutcome.Pending()
            pending.opened.shouldBeFalse()
            pending.pollAfterSeconds shouldBe null
            pending.expiresAtMs shouldBe null

            val terminalOutcomes =
                listOf(
                    SiloDeviceLoginPollOutcome.Denied,
                    SiloDeviceLoginPollOutcome.Canceled,
                    SiloDeviceLoginPollOutcome.Expired,
                    SiloDeviceLoginPollOutcome.Consumed,
                )
            terminalOutcomes.size shouldBe 4

            val loaded: SiloProfilesOutcome = SiloProfilesOutcome.Loaded(listOf(profile))
            loaded.shouldBeInstanceOf<SiloProfilesOutcome.Loaded>().profiles shouldBe listOf(profile)
            val pwChange: SiloProfilesOutcome = SiloProfilesOutcome.PasswordChangeRequired
            pwChange shouldBe SiloProfilesOutcome.PasswordChangeRequired
        }
    })
