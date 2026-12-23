package app.hononeko.miru.auth

import app.hononeko.miru.domain.error.MiruError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf

class CredentialCryptoTest :
    FunSpec({
        val validKey = TestCredentials.encryptionKey()
        val otherKey = TestCredentials.encryptionKey()

        test("encrypts and decrypts round-trip with v2 HKDF-separated AES-GCM envelope and unique IVs") {
            val secretToken = TestCredentials.plexToken()

            val enc1 =
                CredentialCrypto
                    .encrypt(secretToken, validKey, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "mach-1")
                    .shouldBeRight()
            val enc2 =
                CredentialCrypto
                    .encrypt(secretToken, validKey, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "mach-1")
                    .shouldBeRight()

            enc1 shouldStartWith "v2:"
            enc2 shouldStartWith "v2:"
            CredentialCrypto.isEncryptedPayload(enc1) shouldBe true
            enc1 shouldNotBe enc2
            enc1 shouldNotContain secretToken
            enc1 shouldNotContain validKey

            CredentialCrypto
                .decrypt(enc1, validKey, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "mach-1")
                .shouldBeRight() shouldBe secretToken
            CredentialCrypto
                .decrypt(enc2, validKey, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "mach-1")
                .shouldBeRight() shouldBe secretToken
        }

        test("rejects cross-purpose and cross-record ciphertext transplantation via HKDF subkeys and GCM AAD") {
            val mediaToken = TestCredentials.plexToken()
            val encMedia =
                CredentialCrypto
                    .encrypt(mediaToken, validKey, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "mach-1")
                    .shouldBeRight()

            // Transplanting media server ciphertext into webhook auth header, signing secret, or OIDC cookie fails
            CredentialCrypto
                .decrypt(encMedia, validKey, CredentialPurpose.WEBHOOK_AUTH_HEADER, recordId = "mach-1")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.InternalError>()
            CredentialCrypto
                .decrypt(encMedia, validKey, CredentialPurpose.WEBHOOK_SIGNING_SECRET, recordId = "mach-1")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.InternalError>()
            CredentialCrypto
                .decrypt(encMedia, validKey, CredentialPurpose.OIDC_TRANSACTION_COOKIE, recordId = "mach-1")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.InternalError>()

            // Transplanting within the same purpose to a different recordId (or null recordId) fails AAD verification
            CredentialCrypto
                .decrypt(encMedia, validKey, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "mach-2")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.InternalError>()
            CredentialCrypto
                .decrypt(encMedia, validKey, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = null)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.InternalError>()

            // Same recordId across webhook signing secret vs auth header columns fails
            val webhookSigningSecret = TestCredentials.webhookSecret()
            val encSigning =
                CredentialCrypto
                    .encrypt(webhookSigningSecret, validKey, CredentialPurpose.WEBHOOK_SIGNING_SECRET, recordId = "wh-1")
                    .shouldBeRight()
            CredentialCrypto
                .decrypt(encSigning, validKey, CredentialPurpose.WEBHOOK_AUTH_HEADER, recordId = "wh-1")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.InternalError>()

            // External integration secret is isolated by purpose and recordId AAD
            val integrationApiKey = TestCredentials.apiKey(prefix = "seerr")
            val encIntegration =
                CredentialCrypto
                    .encrypt(integrationApiKey, validKey, CredentialPurpose.EXTERNAL_INTEGRATION_SECRET, recordId = "int-1")
                    .shouldBeRight()
            CredentialCrypto
                .decrypt(encIntegration, validKey, CredentialPurpose.EXTERNAL_INTEGRATION_SECRET, recordId = "int-1")
                .shouldBeRight() shouldBe integrationApiKey
            CredentialCrypto
                .decrypt(encIntegration, validKey, CredentialPurpose.EXTERNAL_INTEGRATION_SECRET, recordId = "int-2")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.InternalError>()
            CredentialCrypto
                .decrypt(encIntegration, validKey, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "int-1")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.InternalError>()
        }

        test("maintains backward-compatible decryption for legacy v1 persisted ciphertexts") {
            val legacySecret = TestCredentials.token(prefix = "legacy")
            val legacyEncrypted = CredentialCrypto.encryptLegacyV1(legacySecret, validKey).shouldBeRight()
            legacyEncrypted shouldStartWith "v1:"
            CredentialCrypto.isEncryptedPayload(legacyEncrypted) shouldBe true

            for (purpose in CredentialPurpose.entries) {
                CredentialCrypto
                    .decrypt(legacyEncrypted, validKey, purpose, recordId = "rec-1")
                    .shouldBeRight() shouldBe legacySecret
            }
            CredentialCrypto
                .decrypt(legacyEncrypted, otherKey, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "rec-1")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.InternalError>()
        }

        test("rejects tampered ciphertext or IV without leaking key or plaintext") {
            val secretToken = TestCredentials.plexToken()
            val encrypted =
                CredentialCrypto
                    .encrypt(secretToken, validKey, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "mach-tamper")
                    .shouldBeRight()
            val lastChar = encrypted.last()
            val flipped = if (lastChar == 'A') 'B' else 'A'
            val tamperedCt = encrypted.dropLast(1) + flipped

            val err =
                CredentialCrypto
                    .decrypt(tamperedCt, validKey, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "mach-tamper")
                    .shouldBeLeft()
            err.shouldBeInstanceOf<MiruError.InternalError>()
            err.message shouldNotContain secretToken
            err.message shouldNotContain validKey
        }

        test("fails decryption with wrong encryption key") {
            val secretToken = TestCredentials.plexToken()
            val encrypted =
                CredentialCrypto
                    .encrypt(secretToken, validKey, CredentialPurpose.WEBHOOK_AUTH_HEADER, recordId = "wh-9")
                    .shouldBeRight()

            val err =
                CredentialCrypto
                    .decrypt(encrypted, otherKey, CredentialPurpose.WEBHOOK_AUTH_HEADER, recordId = "wh-9")
                    .shouldBeLeft()
            err.shouldBeInstanceOf<MiruError.InternalError>()
            err.message shouldNotContain secretToken
            err.message shouldNotContain validKey
            err.message shouldNotContain otherKey
        }

        test("validates encryption key length and rejects malformed payloads") {
            CredentialCrypto.isValidKey(null) shouldBe false
            CredentialCrypto.isValidKey("   ") shouldBe false
            CredentialCrypto.isValidKey(" ".repeat(CredentialCrypto.MIN_KEY_LENGTH)) shouldBe false
            CredentialCrypto.isValidKey("too-short-key") shouldBe false
            CredentialCrypto.isValidKey(validKey) shouldBe true
            CredentialCrypto.isEncryptedPayload("v3:abc.def") shouldBe false

            CredentialCrypto
                .encrypt("tok", null, CredentialPurpose.MEDIA_SERVER_TOKEN)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            CredentialCrypto
                .encrypt("tok", "   ", CredentialPurpose.MEDIA_SERVER_TOKEN)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            CredentialCrypto
                .encrypt("tok", "too-short-key", CredentialPurpose.MEDIA_SERVER_TOKEN)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            CredentialCrypto
                .encrypt("", validKey, CredentialPurpose.MEDIA_SERVER_TOKEN)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            CredentialCrypto.decrypt("v3:abc.def", validKey, CredentialPurpose.MEDIA_SERVER_TOKEN).shouldBeLeft()
            CredentialCrypto.decrypt("v2:abc.def", validKey, CredentialPurpose.MEDIA_SERVER_TOKEN).shouldBeLeft()
            CredentialCrypto.decrypt("v1:invalid", validKey, CredentialPurpose.MEDIA_SERVER_TOKEN).shouldBeLeft()
            CredentialCrypto.decrypt("v1:not-base64!.also-bad!", validKey, CredentialPurpose.MEDIA_SERVER_TOKEN).shouldBeLeft()
        }
    })
