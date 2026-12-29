package app.hononeko.miru.notification.engine

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.math.BigInteger
import java.net.URI
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-JDK implementation of Web Push VAPID (RFC 8292) and `aes128gcm` message encryption
 * (RFC 8291 / RFC 8188) using P-256 (`secp256r1`), ES256 (`SHA256withECDSAinP1363Format`),
 * ECDH, HKDF-SHA256, and AES-128-GCM. Zero third-party crypto dependencies.
 */
object WebPushCrypto {
    const val MAX_PLAINTEXT_BYTES = 3_800
    const val DEFAULT_VAPID_EXPIRATION_SECONDS = 12L * 60L * 60L
    private const val CURVE_NAME = "secp256r1"
    private const val EC_ALGORITHM = "EC"
    private const val ECDH_ALGORITHM = "ECDH"
    private const val ES256_SIGNATURE_ALGORITHM = "SHA256withECDSAinP1363Format"
    private const val HMAC_SHA256_ALGORITHM = "HmacSHA256"
    private const val AES_ALGORITHM = "AES"
    private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val COORDINATE_BYTES = 32
    private const val UNCOMPRESSED_POINT_BYTES = 65
    private const val UNCOMPRESSED_POINT_PREFIX: Byte = 0x04
    private const val AUTH_SECRET_BYTES = 16
    private const val MAX_P256DH_ENCODED_LENGTH = 128
    private const val MAX_AUTH_ENCODED_LENGTH = 64
    private const val SALT_BYTES = 16
    private const val IKM_BYTES = 32
    private const val CEK_BYTES = 16
    private const val NONCE_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val RECORD_SIZE = 4_096
    private const val FINAL_RECORD_DELIMITER: Byte = 0x02
    private const val CONTENT_CODING_HEADER_BYTES = SALT_BYTES + 4 + 1 + UNCOMPRESSED_POINT_BYTES
    private const val MILLIS_PER_SECOND = 1_000L
    private const val HTTPS_DEFAULT_PORT = 443

    private val WEB_PUSH_INFO_PREFIX = "WebPush: info\u0000".toByteArray(Charsets.US_ASCII)
    private val CEK_INFO = "Content-Encoding: aes128gcm\u0000".toByteArray(Charsets.US_ASCII)
    private val NONCE_INFO = "Content-Encoding: nonce\u0000".toByteArray(Charsets.US_ASCII)
    private val VAPID_HEADER_B64 =
        Base64.getUrlEncoder().withoutPadding().encodeToString("""{"typ":"JWT","alg":"ES256"}""".toByteArray(Charsets.UTF_8))

    private val secureRandom = SecureRandom()
    private val base64UrlEncoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    private val base64UrlDecoder: Base64.Decoder = Base64.getUrlDecoder()
    private val p256Params: ECParameterSpec by lazy {
        val kp = generateEcKeyPair()
        (kp.public as ECPublicKey).params
    }

    data class VapidKeyPair(
        val publicKeyBase64Url: String,
        val privateKeyPkcs8Base64Url: String,
    ) {
        override fun toString(): String = "VapidKeyPair(publicKeyBase64Url=$publicKeyBase64Url, privateKeyPkcs8Base64Url=***)"
    }

    /** Generates a new P-256 VAPID keypair encoded as uncompressed public key + PKCS#8 DER private key. */
    fun generateVapidKeyPair(): VapidKeyPair {
        val pair = generateEcKeyPair()
        val pubBytes = encodeUncompressedPublicKey(pair.public as ECPublicKey)
        val privBytes = pair.private.encoded
        return VapidKeyPair(
            publicKeyBase64Url = base64UrlEncoder.encodeToString(pubBytes),
            privateKeyPkcs8Base64Url = base64UrlEncoder.encodeToString(privBytes),
        )
    }

    /** Validates and decodes a subscriber's base64url `p256dh` uncompressed P-256 public key. */
    fun decodeSubscriberPublicKey(
        p256dhBase64Url: String,
        fieldName: String = "keys.p256dh",
    ): Either<MiruError.ValidationError, ECPublicKey> =
        either {
            ensure(p256dhBase64Url.trim().length <= MAX_P256DH_ENCODED_LENGTH) {
                MiruError.ValidationError(
                    message = "Invalid push subscription key",
                    fieldErrors = mapOf(fieldName to "exceeds maximum encoded length"),
                )
            }
            val bytes =
                decodeBase64Url(p256dhBase64Url).getOrElse {
                    raise(
                        MiruError.ValidationError(
                            message = "Invalid push subscription key",
                            fieldErrors = mapOf(fieldName to "must be valid base64url-encoded P-256 public key"),
                        ),
                    )
                }
            decodeUncompressedPublicKey(bytes, fieldName).bind()
        }

    /** Validates and decodes a subscriber's 16-byte base64url `auth` secret. */
    fun decodeSubscriberAuthSecret(
        authBase64Url: String,
        fieldName: String = "keys.auth",
    ): Either<MiruError.ValidationError, ByteArray> =
        either {
            ensure(authBase64Url.trim().length <= MAX_AUTH_ENCODED_LENGTH) {
                MiruError.ValidationError(
                    message = "Invalid push subscription auth secret",
                    fieldErrors = mapOf(fieldName to "exceeds maximum encoded length"),
                )
            }
            val bytes =
                decodeBase64Url(authBase64Url).getOrElse {
                    raise(
                        MiruError.ValidationError(
                            message = "Invalid push subscription auth secret",
                            fieldErrors = mapOf(fieldName to "must be valid base64url"),
                        ),
                    )
                }
            ensure(bytes.size == AUTH_SECRET_BYTES) {
                MiruError.ValidationError(
                    message = "Invalid push subscription auth secret",
                    fieldErrors = mapOf(fieldName to "must decode to exactly $AUTH_SECRET_BYTES bytes"),
                )
            }
            bytes
        }

    /** Reconstructs a VAPID [ECPrivateKey] from its base64url PKCS#8 DER encoding. */
    fun decodeVapidPrivateKey(privateKeyPkcs8Base64Url: String): Either<MiruError.InternalError, ECPrivateKey> =
        either {
            val bytes =
                decodeBase64Url(privateKeyPkcs8Base64Url).getOrElse {
                    raise(MiruError.InternalError("Stored VAPID private key is not valid base64url"))
                }
            Either
                .catch {
                    KeyFactory.getInstance(EC_ALGORITHM).generatePrivate(PKCS8EncodedKeySpec(bytes)) as ECPrivateKey
                }.getOrElse {
                    raise(MiruError.InternalError("Failed to decode stored VAPID private key"))
                }
        }

    /** Builds the RFC 8292 `Authorization: vapid t=<jwt>, k=<pubKey>` header value for [endpointUrl]. */
    fun buildVapidAuthorizationHeader(
        endpointUrl: String,
        subject: String,
        publicKeyBase64Url: String,
        privateKey: ECPrivateKey,
        nowMs: Long = System.currentTimeMillis(),
        expirationSeconds: Long = DEFAULT_VAPID_EXPIRATION_SECONDS,
    ): Either<MiruError, String> =
        either {
            val audience = extractAudienceOrigin(endpointUrl).bind()
            val expSeconds = (nowMs / MILLIS_PER_SECOND) + expirationSeconds
            val claimsJson =
                buildJsonObject {
                    put("aud", audience)
                    put("exp", expSeconds)
                    put("sub", subject)
                }.toString()
            val claimsB64 = base64UrlEncoder.encodeToString(claimsJson.toByteArray(Charsets.UTF_8))
            val signingInput = "$VAPID_HEADER_B64.$claimsB64"
            val signatureBytes =
                try {
                    val sig = Signature.getInstance(ES256_SIGNATURE_ALGORITHM)
                    sig.initSign(privateKey, secureRandom)
                    sig.update(signingInput.toByteArray(Charsets.US_ASCII))
                    sig.sign()
                } catch (_: GeneralSecurityException) {
                    raise(MiruError.InternalError("Failed to sign VAPID authorization token"))
                }
            val sigB64 = base64UrlEncoder.encodeToString(signatureBytes)
            "vapid t=$signingInput.$sigB64, k=$publicKeyBase64Url"
        }

    /** Encrypts [plaintext] per RFC 8291 (`aes128gcm`) for the subscriber's (`p256dh`, `auth`) keys. */
    fun encryptPayload(
        plaintext: ByteArray,
        subscriberPublicKey: ECPublicKey,
        subscriberAuthSecret: ByteArray,
    ): Either<MiruError, ByteArray> {
        val ephemeral = generateEcKeyPair()
        val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
        return encryptPayloadDeterministic(
            plaintext = plaintext,
            subscriberPublicKey = subscriberPublicKey,
            subscriberAuthSecret = subscriberAuthSecret,
            ephemeralKeyPair = ephemeral,
            salt = salt,
        )
    }

    internal fun encryptPayloadDeterministic(
        plaintext: ByteArray,
        subscriberPublicKey: ECPublicKey,
        subscriberAuthSecret: ByteArray,
        ephemeralKeyPair: KeyPair,
        salt: ByteArray,
    ): Either<MiruError, ByteArray> =
        either {
            ensure(plaintext.size <= MAX_PLAINTEXT_BYTES) {
                MiruError.ValidationError(
                    message = "Web Push payload exceeds $MAX_PLAINTEXT_BYTES bytes",
                    fieldErrors = mapOf("payload" to "must not exceed $MAX_PLAINTEXT_BYTES bytes"),
                )
            }
            ensure(subscriberAuthSecret.size == AUTH_SECRET_BYTES) {
                MiruError.InternalError("Subscriber auth secret must be $AUTH_SECRET_BYTES bytes")
            }
            ensure(salt.size == SALT_BYTES) {
                MiruError.InternalError("Web Push salt must be $SALT_BYTES bytes")
            }

            val uaPublicBytes = encodeUncompressedPublicKey(subscriberPublicKey)
            val asPublicBytes = encodeUncompressedPublicKey(ephemeralKeyPair.public as ECPublicKey)
            val ecdhSecret = computeEcdhSecret(ephemeralKeyPair.private as ECPrivateKey, subscriberPublicKey).bind()

            val (cek, nonce) = deriveContentKeys(ecdhSecret, subscriberAuthSecret, uaPublicBytes, asPublicBytes, salt)
            val recordPlaintext = ByteArray(plaintext.size + 1)
            System.arraycopy(plaintext, 0, recordPlaintext, 0, plaintext.size)
            recordPlaintext[plaintext.size] = FINAL_RECORD_DELIMITER

            val ciphertext =
                try {
                    val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
                    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(cek, AES_ALGORITHM), GCMParameterSpec(GCM_TAG_BITS, nonce))
                    cipher.doFinal(recordPlaintext)
                } catch (_: GeneralSecurityException) {
                    raise(MiruError.InternalError("Failed to encrypt Web Push payload"))
                }

            ByteBuffer
                .allocate(CONTENT_CODING_HEADER_BYTES + ciphertext.size)
                .put(salt)
                .putInt(RECORD_SIZE)
                .put(UNCOMPRESSED_POINT_BYTES.toByte())
                .put(asPublicBytes)
                .put(ciphertext)
                .array()
        }

    internal fun decryptPayloadForTest(
        encryptedBody: ByteArray,
        subscriberKeyPair: KeyPair,
        subscriberAuthSecret: ByteArray,
    ): Either<MiruError, ByteArray> =
        either {
            ensure(encryptedBody.size > CONTENT_CODING_HEADER_BYTES) {
                MiruError.InternalError("Encrypted Web Push body is too short")
            }
            val buffer = ByteBuffer.wrap(encryptedBody)
            val salt = ByteArray(SALT_BYTES).also { buffer.get(it) }
            val recordSize = buffer.int
            val keyIdLen = buffer.get().toInt() and 0xFF
            ensure(recordSize > 0 && keyIdLen == UNCOMPRESSED_POINT_BYTES) {
                MiruError.InternalError("Invalid aes128gcm content-coding header")
            }
            val asPublicBytes = ByteArray(UNCOMPRESSED_POINT_BYTES).also { buffer.get(it) }
            val ciphertext = ByteArray(buffer.remaining()).also { buffer.get(it) }

            val asPublicKey = decodeUncompressedPublicKey(asPublicBytes, "asPublic").bind()
            val uaPublicBytes = encodeUncompressedPublicKey(subscriberKeyPair.public as ECPublicKey)
            val ecdhSecret = computeEcdhSecret(subscriberKeyPair.private as ECPrivateKey, asPublicKey).bind()
            val (cek, nonce) = deriveContentKeys(ecdhSecret, subscriberAuthSecret, uaPublicBytes, asPublicBytes, salt)

            val padded =
                try {
                    val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
                    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(cek, AES_ALGORITHM), GCMParameterSpec(GCM_TAG_BITS, nonce))
                    cipher.doFinal(ciphertext)
                } catch (_: GeneralSecurityException) {
                    raise(MiruError.InternalError("Failed to decrypt Web Push payload"))
                }

            var delimiterIdx = padded.lastIndex
            while (delimiterIdx >= 0 && padded[delimiterIdx] == 0.toByte()) {
                delimiterIdx--
            }
            ensure(delimiterIdx >= 0 && padded[delimiterIdx] == FINAL_RECORD_DELIMITER) {
                MiruError.InternalError("Missing RFC 8188 final record delimiter")
            }
            padded.copyOfRange(0, delimiterIdx)
        }

    internal fun encodeUncompressedPublicKey(publicKey: ECPublicKey): ByteArray {
        val point = publicKey.w
        val x = bigIntegerToFixedUnsignedBytes(point.affineX, COORDINATE_BYTES)
        val y = bigIntegerToFixedUnsignedBytes(point.affineY, COORDINATE_BYTES)
        val out = ByteArray(UNCOMPRESSED_POINT_BYTES)
        out[0] = UNCOMPRESSED_POINT_PREFIX
        System.arraycopy(x, 0, out, 1, COORDINATE_BYTES)
        System.arraycopy(y, 0, out, 1 + COORDINATE_BYTES, COORDINATE_BYTES)
        return out
    }

    internal fun generateEcKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance(EC_ALGORITHM)
        generator.initialize(ECGenParameterSpec(CURVE_NAME), secureRandom)
        return generator.generateKeyPair()
    }

    private fun decodeUncompressedPublicKey(
        bytes: ByteArray,
        fieldName: String,
    ): Either<MiruError.ValidationError, ECPublicKey> =
        either {
            ensure(bytes.size == UNCOMPRESSED_POINT_BYTES && bytes[0] == UNCOMPRESSED_POINT_PREFIX) {
                MiruError.ValidationError(
                    message = "Invalid push subscription public key",
                    fieldErrors = mapOf(fieldName to "must be a 65-byte uncompressed P-256 public key"),
                )
            }
            val x = BigInteger(1, bytes.copyOfRange(1, 1 + COORDINATE_BYTES))
            val y = BigInteger(1, bytes.copyOfRange(1 + COORDINATE_BYTES, UNCOMPRESSED_POINT_BYTES))
            ensure(isPointOnP256Curve(x, y)) {
                MiruError.ValidationError(
                    message = "Invalid push subscription public key",
                    fieldErrors = mapOf(fieldName to "point does not lie on the P-256 curve"),
                )
            }
            Either
                .catch {
                    KeyFactory.getInstance(EC_ALGORITHM).generatePublic(ECPublicKeySpec(ECPoint(x, y), p256Params)) as ECPublicKey
                }.getOrElse {
                    raise(
                        MiruError.ValidationError(
                            message = "Invalid push subscription public key",
                            fieldErrors = mapOf(fieldName to "could not be parsed as a P-256 public key"),
                        ),
                    )
                }
        }

    private fun isPointOnP256Curve(
        x: BigInteger,
        y: BigInteger,
    ): Boolean {
        val curve = p256Params.curve
        val field = curve.field as? ECFieldFp ?: return false
        val p = field.p
        val xInRange = x.signum() >= 0 && x < p
        val yInRange = y.signum() >= 0 && y < p
        if (!xInRange || !yInRange) return false
        val lhs = y.multiply(y).mod(p)
        val rhs = x.pow(3).add(curve.a.multiply(x)).add(curve.b).mod(p)
        return lhs == rhs
    }

    private fun computeEcdhSecret(
        privateKey: ECPrivateKey,
        peerPublicKey: ECPublicKey,
    ): Either<MiruError.InternalError, ByteArray> =
        try {
            val agreement = KeyAgreement.getInstance(ECDH_ALGORITHM)
            agreement.init(privateKey)
            agreement.doPhase(peerPublicKey, true)
            Either.Right(agreement.generateSecret())
        } catch (_: GeneralSecurityException) {
            Either.Left(MiruError.InternalError("Failed to compute ECDH shared secret for Web Push"))
        }

    private fun deriveContentKeys(
        ecdhSecret: ByteArray,
        authSecret: ByteArray,
        uaPublicBytes: ByteArray,
        asPublicBytes: ByteArray,
        salt: ByteArray,
    ): Pair<ByteArray, ByteArray> {
        val prkKey = hmacSha256(key = authSecret, data = ecdhSecret)
        val keyInfo =
            ByteBuffer
                .allocate(WEB_PUSH_INFO_PREFIX.size + uaPublicBytes.size + asPublicBytes.size)
                .put(WEB_PUSH_INFO_PREFIX)
                .put(uaPublicBytes)
                .put(asPublicBytes)
                .array()
        val ikm = hkdfExpandSingleBlock(prkKey, keyInfo, IKM_BYTES)
        val prk = hmacSha256(key = salt, data = ikm)
        val cek = hkdfExpandSingleBlock(prk, CEK_INFO, CEK_BYTES)
        val nonce = hkdfExpandSingleBlock(prk, NONCE_INFO, NONCE_BYTES)
        return cek to nonce
    }

    private fun hkdfExpandSingleBlock(
        prk: ByteArray,
        info: ByteArray,
        length: Int,
    ): ByteArray {
        val input = ByteArray(info.size + 1)
        System.arraycopy(info, 0, input, 0, info.size)
        input[info.size] = 1
        return hmacSha256(key = prk, data = input).copyOf(length)
    }

    private fun hmacSha256(
        key: ByteArray,
        data: ByteArray,
    ): ByteArray {
        val mac = Mac.getInstance(HMAC_SHA256_ALGORITHM)
        mac.init(SecretKeySpec(key, HMAC_SHA256_ALGORITHM))
        return mac.doFinal(data)
    }

    private fun extractAudienceOrigin(endpointUrl: String): Either<MiruError.ValidationError, String> =
        either {
            val uri =
                Either.catch { URI(endpointUrl) }.getOrNull()
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Invalid push endpoint URL",
                            fieldErrors = mapOf("endpoint" to "must be a valid HTTPS URL"),
                        ),
                    )
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() }
            ensure(scheme == "https" && host != null) {
                MiruError.ValidationError(
                    message = "Invalid push endpoint URL",
                    fieldErrors = mapOf("endpoint" to "must be a valid HTTPS URL"),
                )
            }
            if (uri.port != -1 && uri.port != HTTPS_DEFAULT_PORT) {
                "$scheme://$host:${uri.port}"
            } else {
                "$scheme://$host"
            }
        }

    private fun decodeBase64Url(raw: String): Either<Unit, ByteArray> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return Either.Left(Unit)
        return try {
            Either.Right(base64UrlDecoder.decode(trimmed))
        } catch (_: IllegalArgumentException) {
            Either.Left(Unit)
        }
    }

    private fun bigIntegerToFixedUnsignedBytes(
        value: BigInteger,
        size: Int,
    ): ByteArray {
        val raw = value.toByteArray()
        val result = ByteArray(size)
        if (raw.size == size) {
            System.arraycopy(raw, 0, result, 0, size)
        } else if (raw.size == size + 1 && raw[0] == 0.toByte()) {
            System.arraycopy(raw, 1, result, 0, size)
        } else if (raw.size < size) {
            System.arraycopy(raw, 0, result, size - raw.size, raw.size)
        } else {
            System.arraycopy(raw, raw.size - size, result, 0, size)
        }
        return result
    }

    private inline fun <L, R> Either<L, R>.getOrElse(onLeft: (L) -> R): R =
        fold(ifLeft = onLeft, ifRight = { it })
}
