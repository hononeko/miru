package app.hononeko.miru.auth

import app.hononeko.miru.adapter.SecretDecryptor
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Domain separation purposes for [CredentialCrypto]. Each purpose derives an independent
 * AES-256 subkey via HKDF-SHA256 (RFC 5869) and binds a purpose/record-scoped GCM AAD so
 * ciphertexts cannot be swapped across tables, columns, or records.
 */
enum class CredentialPurpose(
    val hkdfInfo: String,
    val aadPrefix: String,
) {
    MEDIA_SERVER_TOKEN(
        hkdfInfo = "miru:credential:v2:media_servers.encrypted_token",
        aadPrefix = "media_servers:encrypted_token",
    ),
    WEBHOOK_SIGNING_SECRET(
        hkdfInfo = "miru:credential:v2:webhook_targets.encrypted_signing_secret",
        aadPrefix = "webhook_targets:encrypted_signing_secret",
    ),
    WEBHOOK_AUTH_HEADER(
        hkdfInfo = "miru:credential:v2:webhook_targets.encrypted_auth_header_value",
        aadPrefix = "webhook_targets:encrypted_auth_header_value",
    ),
    OIDC_TRANSACTION_COOKIE(
        hkdfInfo = "miru:credential:v2:oidc.transaction_cookie",
        aadPrefix = "oidc:transaction_cookie",
    ),
    BACKUP_S3_ACCESS_KEY_ID(
        hkdfInfo = "miru:credential:v2:backup_s3_config.encrypted_access_key_id",
        aadPrefix = "backup_s3_config:encrypted_access_key_id",
    ),
    BACKUP_S3_SECRET_ACCESS_KEY(
        hkdfInfo = "miru:credential:v2:backup_s3_config.encrypted_secret_access_key",
        aadPrefix = "backup_s3_config:encrypted_secret_access_key",
    ),
    EXTERNAL_INTEGRATION_SECRET(
        hkdfInfo = "miru:credential:v2:external_integrations.encrypted_secret",
        aadPrefix = "external_integrations:encrypted_secret",
    ),
    WEB_PUSH_VAPID_PRIVATE_KEY(
        hkdfInfo = "miru:credential:v2:web_push_config.encrypted_private_key",
        aadPrefix = "web_push_config:encrypted_private_key",
    ),
    WEB_PUSH_SUBSCRIPTION_KEYS(
        hkdfInfo = "miru:credential:v2:web_push_subscriptions.encrypted_keys",
        aadPrefix = "web_push_subscriptions:encrypted_keys",
    ),
    INBOUND_WEBHOOK_SIGNING_SECRET(
        hkdfInfo = "miru:credential:v2:inbound_webhook_endpoints.encrypted_secret",
        aadPrefix = "inbound_webhook_endpoints:encrypted_secret",
    ),
}

/**
 * AES-256-GCM credential encryption at rest using HKDF-SHA256 purpose-separated subkeys and
 * record-bound AEAD AAD (`v2:<iv>.<ct+tag>`), with backward-compatible decryption for legacy
 * `v1:` ciphertexts derived via SHA-256 without AAD.
 */
object CredentialCrypto {
    const val MIN_KEY_LENGTH = 32
    const val VERSION_V1_PREFIX = "v1:"
    const val VERSION_V2_PREFIX = "v2:"
    private const val AES_ALGORITHM = "AES"
    private const val HMAC_SHA256_ALGORITHM = "HmacSHA256"
    private const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LENGTH_BYTES = 12
    private const val TAG_LENGTH_BITS = 128
    private const val TAG_LENGTH_BYTES = TAG_LENGTH_BITS / 8
    private val HKDF_V2_SALT = "miru:credential-crypto:v2:salt".toByteArray(Charsets.UTF_8)

    private val secureRandom = SecureRandom()
    private val urlEncoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    private val urlDecoder: Base64.Decoder = Base64.getUrlDecoder()

    fun isValidKey(encryptionKey: String?): Boolean =
        !encryptionKey.isNullOrBlank() && encryptionKey.length >= MIN_KEY_LENGTH

    fun isEncryptedPayload(raw: String): Boolean =
        raw.startsWith(VERSION_V2_PREFIX) || raw.startsWith(VERSION_V1_PREFIX)

    fun validateKey(encryptionKey: String?): Either<MiruError.ValidationError, String> =
        either {
            val key = encryptionKey?.takeIf { it.isNotBlank() }
            ensure(key != null && key.length >= MIN_KEY_LENGTH) {
                MiruError.ValidationError(
                    message = "MIRU_ENCRYPTION_KEY must be configured and at least $MIN_KEY_LENGTH characters",
                    fieldErrors =
                        mapOf(
                            "encryptionKey" to "MIRU_ENCRYPTION_KEY must be at least $MIN_KEY_LENGTH characters",
                        ),
                )
            }
            key
        }

    fun encrypt(
        plaintext: String,
        encryptionKey: String?,
        purpose: CredentialPurpose,
        recordId: String? = null,
    ): Either<MiruError, String> =
        either {
            val key = validateKey(encryptionKey).bind()
            ensure(plaintext.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Credential plaintext must not be empty",
                    fieldErrors = mapOf("plaintext" to "must not be empty"),
                )
            }

            val iv = ByteArray(IV_LENGTH_BYTES).also { secureRandom.nextBytes(it) }
            val aad = buildAad(purpose, recordId)
            val ciphertextAndTag =
                try {
                    val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
                    cipher.init(Cipher.ENCRYPT_MODE, deriveV2KeySpec(key, purpose), GCMParameterSpec(TAG_LENGTH_BITS, iv))
                    cipher.updateAAD(aad)
                    cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
                } catch (_: GeneralSecurityException) {
                    raise(MiruError.InternalError("Failed to encrypt credential"))
                }

            val ivEncoded = urlEncoder.encodeToString(iv)
            val ctEncoded = urlEncoder.encodeToString(ciphertextAndTag)
            "$VERSION_V2_PREFIX$ivEncoded.$ctEncoded"
        }

    internal fun encryptLegacyV1(
        plaintext: String,
        encryptionKey: String?,
    ): Either<MiruError, String> =
        either {
            val key = validateKey(encryptionKey).bind()
            ensure(plaintext.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Credential plaintext must not be empty",
                    fieldErrors = mapOf("plaintext" to "must not be empty"),
                )
            }

            val iv = ByteArray(IV_LENGTH_BYTES).also { secureRandom.nextBytes(it) }
            val ciphertextAndTag =
                try {
                    val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
                    cipher.init(Cipher.ENCRYPT_MODE, deriveLegacyV1KeySpec(key), GCMParameterSpec(TAG_LENGTH_BITS, iv))
                    cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
                } catch (_: GeneralSecurityException) {
                    raise(MiruError.InternalError("Failed to encrypt credential"))
                }

            val ivEncoded = urlEncoder.encodeToString(iv)
            val ctEncoded = urlEncoder.encodeToString(ciphertextAndTag)
            "$VERSION_V1_PREFIX$ivEncoded.$ctEncoded"
        }

    fun decrypt(
        encrypted: String,
        encryptionKey: String?,
        purpose: CredentialPurpose,
        recordId: String? = null,
    ): Either<MiruError, String> =
        either {
            val key = validateKey(encryptionKey).bind()
            val (isV2, payload) =
                when {
                    encrypted.startsWith(VERSION_V2_PREFIX) -> true to encrypted.removePrefix(VERSION_V2_PREFIX)
                    encrypted.startsWith(VERSION_V1_PREFIX) -> false to encrypted.removePrefix(VERSION_V1_PREFIX)
                    else -> raise(MiruError.InternalError("Unsupported encrypted credential format"))
                }

            val dotIndex = payload.indexOf('.')
            ensure(dotIndex > 0 && dotIndex < payload.length - 1 && payload.indexOf('.', dotIndex + 1) == -1) {
                MiruError.InternalError("Malformed encrypted credential payload")
            }

            val iv = decodeBase64Url(payload.substring(0, dotIndex)).bind()
            val ciphertextAndTag = decodeBase64Url(payload.substring(dotIndex + 1)).bind()

            ensure(iv.size == IV_LENGTH_BYTES && ciphertextAndTag.size > TAG_LENGTH_BYTES) {
                MiruError.InternalError("Invalid encrypted credential envelope")
            }

            val plaintextBytes =
                try {
                    val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
                    if (isV2) {
                        cipher.init(Cipher.DECRYPT_MODE, deriveV2KeySpec(key, purpose), GCMParameterSpec(TAG_LENGTH_BITS, iv))
                        cipher.updateAAD(buildAad(purpose, recordId))
                    } else {
                        cipher.init(Cipher.DECRYPT_MODE, deriveLegacyV1KeySpec(key), GCMParameterSpec(TAG_LENGTH_BITS, iv))
                    }
                    cipher.doFinal(ciphertextAndTag)
                } catch (_: GeneralSecurityException) {
                    raise(MiruError.InternalError("Failed to decrypt stored credential"))
                }

            String(plaintextBytes, Charsets.UTF_8)
        }

    private fun decodeBase64Url(raw: String): Either<MiruError.InternalError, ByteArray> =
        try {
            Either.Right(urlDecoder.decode(raw))
        } catch (_: IllegalArgumentException) {
            Either.Left(MiruError.InternalError("Malformed base64url segment in encrypted credential"))
        }

    private fun buildAad(
        purpose: CredentialPurpose,
        recordId: String?,
    ): ByteArray {
        val normalizedId = recordId?.trim()?.takeIf { it.isNotEmpty() }
        val text = if (normalizedId != null) "${purpose.aadPrefix}:$normalizedId" else purpose.aadPrefix
        return text.toByteArray(Charsets.UTF_8)
    }

    private fun deriveV2KeySpec(
        encryptionKey: String,
        purpose: CredentialPurpose,
    ): SecretKeySpec {
        val prk = hmacSha256(key = HKDF_V2_SALT, data = encryptionKey.toByteArray(Charsets.UTF_8))
        val info = purpose.hkdfInfo.toByteArray(Charsets.UTF_8)
        val expandInput = ByteArray(info.size + 1)
        System.arraycopy(info, 0, expandInput, 0, info.size)
        expandInput[info.size] = 1
        val okm = hmacSha256(key = prk, data = expandInput)
        return SecretKeySpec(okm, AES_ALGORITHM)
    }

    private fun hmacSha256(
        key: ByteArray,
        data: ByteArray,
    ): ByteArray {
        val mac = Mac.getInstance(HMAC_SHA256_ALGORITHM)
        mac.init(SecretKeySpec(key, HMAC_SHA256_ALGORITHM))
        return mac.doFinal(data)
    }

    private fun deriveLegacyV1KeySpec(encryptionKey: String): SecretKeySpec {
        val keyBytes = MessageDigest.getInstance("SHA-256").digest(encryptionKey.toByteArray(Charsets.UTF_8))
        return SecretKeySpec(keyBytes, AES_ALGORITHM)
    }
}

/** Creates a [SecretDecryptor] bound to [CredentialPurpose.MEDIA_SERVER_TOKEN] for [ServerInstanceRuntime]. */
fun mediaServerSecretDecryptor(encryptionKey: String?): SecretDecryptor =
    SecretDecryptor { encrypted, recordId ->
        CredentialCrypto.decrypt(
            encrypted = encrypted,
            encryptionKey = encryptionKey,
            purpose = CredentialPurpose.MEDIA_SERVER_TOKEN,
            recordId = recordId,
        )
    }
