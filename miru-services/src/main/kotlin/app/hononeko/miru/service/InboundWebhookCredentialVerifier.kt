package app.hononeko.miru.service

import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.TokenCrypto
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.logging.kv
import app.hononeko.miru.persistence.model.InboundWebhookEndpointRecord
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookHmacScheme
import app.hononeko.miru.webhook.inbound.InboundWebhookMetricsListener
import app.hononeko.miru.webhook.inbound.InboundWebhookRequestOutcome
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import org.slf4j.LoggerFactory
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

private const val SECRET_TOKEN_BYTES = 32
private const val SECRET_PREFIX_LENGTH = 12
private const val SECRET_PREFIX_TAG = "miru_wh_"
private const val HMAC_SHA256_ALGORITHM = "HmacSHA256"
private const val HMAC_SIGNATURE_PREFIX = "sha256="
private const val HMAC_REPLAY_WINDOW_SECONDS = 300L
private const val MILLIS_PER_SECOND = 1_000L
private const val AUTH_HEADER_TIMESTAMP = "x-miru-timestamp"
private const val AUTH_HEADER_SIGNATURE = "x-miru-signature-256"
private const val SILO_HEADER_TIMESTAMP = "x-silo-timestamp"
private const val SILO_HEADER_SIGNATURE = "x-silo-signature"

private val TIMESTAMP_REGEX = Regex("^[0-9]{1,12}$")
private val HEX_64_REGEX = Regex("^[0-9a-fA-F]{64}$")
private val HEX_FORMAT: HexFormat = HexFormat.of()

internal data class GeneratedInboundCredentialMaterial(
    val rawSecret: String,
    val secretPrefix: String,
    val secretHash: String?,
    val encryptedSecret: String?,
) {
    override fun toString(): String =
        "GeneratedInboundCredentialMaterial(secretPrefix=$secretPrefix, hasHash=${secretHash != null}, " +
            "hasEncrypted=${encryptedSecret != null})"
}

internal data class InboundAuthVerificationFailure(
    val outcomeCode: String,
    val operatorMessage: String,
)

/**
 * Stateless cryptographic collaborator handling inbound webhook secret issuance and constant-time
 * Bearer, Custom Header, and raw-byte HMAC-SHA256 verification.
 */
internal class InboundWebhookCredentialVerifier(
    private val encryptionKey: String?,
    private val metricsListener: InboundWebhookMetricsListener,
) {
    private val logger = LoggerFactory.getLogger(InboundWebhookCredentialVerifier::class.java)

    val isEncryptionKeyConfigured: Boolean
        get() = CredentialCrypto.isValidKey(encryptionKey)

    fun generateMaterial(
        authMode: InboundWebhookAuthMode,
        endpointId: String,
        customSecret: String? = null,
    ): Either<MiruError, GeneratedInboundCredentialMaterial> =
        either {
            val rawSecret = customSecret ?: "$SECRET_PREFIX_TAG${TokenCrypto.generateToken(SECRET_TOKEN_BYTES)}"
            val secretPrefix = rawSecret.take(SECRET_PREFIX_LENGTH)
            when (authMode) {
                InboundWebhookAuthMode.BEARER_TOKEN,
                InboundWebhookAuthMode.HEADER_TOKEN,
                ->
                    GeneratedInboundCredentialMaterial(
                        rawSecret = rawSecret,
                        secretPrefix = secretPrefix,
                        secretHash = TokenCrypto.sha256Hex(rawSecret),
                        encryptedSecret = null,
                    )

                InboundWebhookAuthMode.HMAC_SHA256 -> {
                    ensure(isEncryptionKeyConfigured) {
                        MiruError.ValidationError(
                            message =
                                "MIRU_ENCRYPTION_KEY (at least ${CredentialCrypto.MIN_KEY_LENGTH} characters) is required " +
                                    "for HMAC-SHA256 inbound webhooks",
                            fieldErrors =
                                mapOf(
                                    "authMode" to
                                        "MIRU_ENCRYPTION_KEY (>= ${CredentialCrypto.MIN_KEY_LENGTH} chars) must be configured " +
                                        "for hmac_sha256; use bearer_token or header_token otherwise",
                                ),
                        )
                    }
                    val encrypted =
                        CredentialCrypto
                            .encrypt(
                                plaintext = rawSecret,
                                encryptionKey = encryptionKey,
                                purpose = CredentialPurpose.INBOUND_WEBHOOK_SIGNING_SECRET,
                                recordId = endpointId,
                            ).bind()
                    GeneratedInboundCredentialMaterial(
                        rawSecret = rawSecret,
                        secretPrefix = secretPrefix,
                        secretHash = null,
                        encryptedSecret = encrypted,
                    )
                }
            }
        }

    @Suppress("LongParameterList")
    fun verify(
        endpoint: InboundWebhookEndpointRecord,
        rawHeaders: Map<String, List<String>>,
        rawBody: ByteArray,
        receivedAtMs: Long,
        classifierTag: String,
        hmacRequestTarget: String? = null,
    ): Either<InboundAuthVerificationFailure, Unit> =
        when (endpoint.authMode) {
            InboundWebhookAuthMode.BEARER_TOKEN -> verifyBearerToken(endpoint, rawHeaders)
            InboundWebhookAuthMode.HEADER_TOKEN -> verifyHeaderToken(endpoint, rawHeaders)
            InboundWebhookAuthMode.HMAC_SHA256 ->
                when (endpoint.hmacScheme) {
                    InboundWebhookHmacScheme.MIRU_V1 ->
                        verifyMiruHmacSha256(endpoint, rawHeaders, rawBody, receivedAtMs, classifierTag, hmacRequestTarget)

                    InboundWebhookHmacScheme.SILO_V1 ->
                        verifySiloHmacSha256(endpoint, rawHeaders, rawBody, receivedAtMs, classifierTag, hmacRequestTarget)
                }
        }

    private fun verifyBearerToken(
        endpoint: InboundWebhookEndpointRecord,
        rawHeaders: Map<String, List<String>>,
    ): Either<InboundAuthVerificationFailure, Unit> {
        val expectedHash =
            endpoint.secretHash ?: return unauthorizedFailure(
                "invalid_credentials",
                "Webhook secret configuration is missing.",
            )
        val authValues = getHeaderValuesCaseInsensitive(rawHeaders, "authorization")
        if (authValues.size != 1) {
            return unauthorizedFailure(
                "missing_auth_header",
                "Missing or duplicate Authorization header. Include 'Authorization: Bearer <secret>'.",
            )
        }
        val headerValue = authValues.single().trim()
        val bearerPrefix = "Bearer "
        if (!headerValue.startsWith(bearerPrefix, ignoreCase = true)) {
            return unauthorizedFailure(
                "invalid_auth_scheme",
                "Authorization header must start with 'Bearer ' followed by the webhook secret.",
            )
        }
        val token = headerValue.substring(bearerPrefix.length).trim()
        if (token.isEmpty()) {
            return unauthorizedFailure(
                "invalid_credentials",
                "Authorization header included 'Bearer' without a secret token.",
            )
        }
        return verifySha256ConstantTime(
            expectedHexHash = expectedHash,
            providedToken = token,
            mismatchMessage = "Bearer token did not match this webhook's secret.",
        )
    }

    private fun verifyHeaderToken(
        endpoint: InboundWebhookEndpointRecord,
        rawHeaders: Map<String, List<String>>,
    ): Either<InboundAuthVerificationFailure, Unit> {
        val expectedHash =
            endpoint.secretHash ?: return unauthorizedFailure(
                "invalid_credentials",
                "Webhook secret configuration is missing.",
            )
        val headerName =
            endpoint.authHeaderName ?: return unauthorizedFailure(
                "invalid_credentials",
                "Custom auth header configuration is missing.",
            )
        val values = getHeaderValuesCaseInsensitive(rawHeaders, headerName)
        if (values.size != 1) {
            return unauthorizedFailure(
                "missing_auth_header",
                "Missing or duplicate '$headerName' header.",
            )
        }
        val token = values.single().trim()
        if (token.isEmpty()) {
            return unauthorizedFailure(
                "invalid_credentials",
                "Header '$headerName' was empty.",
            )
        }
        return verifySha256ConstantTime(
            expectedHexHash = expectedHash,
            providedToken = token,
            mismatchMessage = "Token in '$headerName' header did not match this webhook's secret.",
        )
    }

    @Suppress("LongParameterList")
    private fun verifyMiruHmacSha256(
        endpoint: InboundWebhookEndpointRecord,
        rawHeaders: Map<String, List<String>>,
        rawBody: ByteArray,
        receivedAtMs: Long,
        classifierTag: String,
        hmacRequestTarget: String?,
    ): Either<InboundAuthVerificationFailure, Unit> {
        val encrypted =
            endpoint.encryptedSecret ?: return unauthorizedFailure(
                "invalid_credentials",
                "HMAC signing secret configuration is missing.",
            )
        val tsValues = getHeaderValuesCaseInsensitive(rawHeaders, AUTH_HEADER_TIMESTAMP)
        val sigValues = getHeaderValuesCaseInsensitive(rawHeaders, AUTH_HEADER_SIGNATURE)
        if (tsValues.size != 1 || sigValues.size != 1) {
            return unauthorizedFailure(
                "missing_hmac_headers",
                "Missing or duplicate X-Miru-Timestamp or X-Miru-Signature-256 headers.",
            )
        }

        val tsText = tsValues.single().trim()
        val timestampSeconds = if (TIMESTAMP_REGEX.matches(tsText)) tsText.toLongOrNull() else null
        val nowSeconds = receivedAtMs / MILLIS_PER_SECOND
        if (timestampSeconds == null || abs(nowSeconds - timestampSeconds) > HMAC_REPLAY_WINDOW_SECONDS) {
            return unauthorizedFailure(
                "invalid_hmac_timestamp",
                "X-Miru-Timestamp must be Unix seconds within ±5 minutes of server time.",
            )
        }

        val providedBytes = parseHmacSignatureBytes(sigValues.single().trim())
            ?: return unauthorizedFailure(
                "malformed_hmac_signature",
                "X-Miru-Signature-256 must use the 'sha256=<64-hex>' format.",
            )

        return verifyDecryptedRawBodyHmac(
            endpoint = endpoint,
            encryptedSecret = encrypted,
            tsText = tsText,
            rawBody = rawBody,
            providedBytes = providedBytes,
            classifierTag = classifierTag,
            hmacRequestTarget = hmacRequestTarget,
        )
    }

    @Suppress("LongParameterList")
    private fun verifySiloHmacSha256(
        endpoint: InboundWebhookEndpointRecord,
        rawHeaders: Map<String, List<String>>,
        rawBody: ByteArray,
        receivedAtMs: Long,
        classifierTag: String,
        hmacRequestTarget: String?,
    ): Either<InboundAuthVerificationFailure, Unit> {
        val encrypted =
            endpoint.encryptedSecret ?: return unauthorizedFailure(
                "invalid_credentials",
                "HMAC signing secret configuration is missing.",
            )
        val sigValues = getHeaderValuesCaseInsensitive(rawHeaders, SILO_HEADER_SIGNATURE)
        if (sigValues.size != 1) {
            return unauthorizedFailure(
                "missing_hmac_headers",
                "Missing or duplicate X-Silo-Signature header.",
            )
        }

        val parsed =
            parseSiloSignatureHeader(sigValues.single())
                ?: return unauthorizedFailure(
                    "malformed_hmac_signature",
                    "X-Silo-Signature must use the 't=<epoch>,v1=<64-hex>' format.",
                )

        val tsHeaderValues = getHeaderValuesCaseInsensitive(rawHeaders, SILO_HEADER_TIMESTAMP)
        if (tsHeaderValues.size > 1) {
            return unauthorizedFailure(
                "missing_hmac_headers",
                "Duplicate X-Silo-Timestamp headers are not allowed.",
            )
        }
        val headerTs = tsHeaderValues.singleOrNull()?.trim()
        if (headerTs != null && headerTs != parsed.timestampText) {
            return unauthorizedFailure(
                "invalid_hmac_timestamp",
                "X-Silo-Timestamp did not match the timestamp inside X-Silo-Signature.",
            )
        }

        val nowSeconds = receivedAtMs / MILLIS_PER_SECOND
        if (abs(nowSeconds - parsed.timestampSeconds) > HMAC_REPLAY_WINDOW_SECONDS) {
            return unauthorizedFailure(
                "invalid_hmac_timestamp",
                "X-Silo-Signature timestamp must be Unix seconds within ±5 minutes of server time.",
            )
        }

        return verifyDecryptedRawBodyHmac(
            endpoint = endpoint,
            encryptedSecret = encrypted,
            tsText = parsed.timestampText,
            rawBody = rawBody,
            providedBytes = parsed.signatureBytes,
            classifierTag = classifierTag,
            hmacRequestTarget = hmacRequestTarget,
        )
    }

    @Suppress("LongParameterList")
    private fun verifyDecryptedRawBodyHmac(
        endpoint: InboundWebhookEndpointRecord,
        encryptedSecret: String,
        tsText: String,
        rawBody: ByteArray,
        providedBytes: ByteArray,
        classifierTag: String,
        hmacRequestTarget: String?,
    ): Either<InboundAuthVerificationFailure, Unit> {
        val plaintextSecret =
            CredentialCrypto
                .decrypt(
                    encrypted = encryptedSecret,
                    encryptionKey = encryptionKey,
                    purpose = CredentialPurpose.INBOUND_WEBHOOK_SIGNING_SECRET,
                    recordId = endpoint.id,
                ).fold(
                    ifLeft = {
                        logger.error(
                            "Failed to decrypt HMAC signing secret for inbound webhook endpoint {} " +
                                "(verify MIRU_ENCRYPTION_KEY is configured and unchanged)",
                            kv("endpointId", endpoint.id),
                        )
                        metricsListener.onRequest(classifierTag, InboundWebhookRequestOutcome.DECRYPT_ERROR)
                        return Either.Left(
                            InboundAuthVerificationFailure(
                                outcomeCode = "decrypt_error",
                                operatorMessage =
                                    "Could not decrypt the HMAC signing secret. Verify MIRU_ENCRYPTION_KEY is " +
                                        "configured and unchanged.",
                            ),
                        )
                    },
                    ifRight = { it },
                )

        val expectedBytes = computeRawBodyHmacSha256(plaintextSecret, tsText, rawBody, hmacRequestTarget)
            ?: return unauthorizedFailure(
                "invalid_credentials",
                "HMAC-SHA256 verification failed on the server.",
            )
        return if (MessageDigest.isEqual(expectedBytes, providedBytes)) {
            Either.Right(Unit)
        } else {
            unauthorizedFailure(
                "invalid_credentials",
                "HMAC-SHA256 signature did not match the raw request body and timestamp.",
            )
        }
    }

    private data class ParsedSiloSignature(
        val timestampText: String,
        val timestampSeconds: Long,
        val signatureBytes: ByteArray,
    )

    private fun parseSiloSignatureHeader(raw: String): ParsedSiloSignature? {
        var tsText: String? = null
        var v1Hex: String? = null
        for (segment in raw.split(',')) {
            val part = segment.trim()
            if (part.isEmpty()) continue
            val eqIdx = part.indexOf('=')
            if (eqIdx <= 0) return null
            val key = part.substring(0, eqIdx).trim()
            val value = part.substring(eqIdx + 1).trim()
            when (key) {
                "t" -> {
                    if (tsText != null) return null
                    tsText = value
                }

                "v1" -> {
                    if (v1Hex != null) return null
                    v1Hex = value
                }
            }
        }
        val validTs = tsText?.takeIf { TIMESTAMP_REGEX.matches(it) } ?: return null
        val tsSec = validTs.toLongOrNull() ?: return null
        val validHex = v1Hex?.takeIf { HEX_64_REGEX.matches(it) } ?: return null
        val sigBytes = Either.catch { HEX_FORMAT.parseHex(validHex) }.getOrNull() ?: return null
        return ParsedSiloSignature(timestampText = validTs, timestampSeconds = tsSec, signatureBytes = sigBytes)
    }

    private fun parseHmacSignatureBytes(sigText: String): ByteArray? {
        if (!sigText.startsWith(HMAC_SIGNATURE_PREFIX)) return null
        val hexSig = sigText.removePrefix(HMAC_SIGNATURE_PREFIX)
        if (!HEX_64_REGEX.matches(hexSig)) return null
        return Either.catch { HEX_FORMAT.parseHex(hexSig) }.getOrNull()
    }

    private fun verifySha256ConstantTime(
        expectedHexHash: String,
        providedToken: String,
        mismatchMessage: String,
    ): Either<InboundAuthVerificationFailure, Unit> {
        val providedHash = TokenCrypto.sha256Hex(providedToken)
        val matched =
            MessageDigest.isEqual(
                expectedHexHash.toByteArray(Charsets.US_ASCII),
                providedHash.toByteArray(Charsets.US_ASCII),
            )
        return if (matched) {
            Either.Right(Unit)
        } else {
            unauthorizedFailure("invalid_credentials", mismatchMessage)
        }
    }

    private fun unauthorizedFailure(
        outcomeCode: String,
        operatorMessage: String,
    ): Either<InboundAuthVerificationFailure, Unit> {
        metricsListener.onRequest(
            InboundWebhookMetricsListener.UNKNOWN_CLASSIFIER,
            InboundWebhookRequestOutcome.UNAUTHORIZED,
        )
        return Either.Left(InboundAuthVerificationFailure(outcomeCode = outcomeCode, operatorMessage = operatorMessage))
    }

    private fun computeRawBodyHmacSha256(
        secret: String,
        timestampText: String,
        rawBody: ByteArray,
        hmacRequestTarget: String? = null,
    ): ByteArray? =
        try {
            val mac = Mac.getInstance(HMAC_SHA256_ALGORITHM)
            mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), HMAC_SHA256_ALGORITHM))
            mac.update("$timestampText.".toByteArray(Charsets.US_ASCII))
            if (!hmacRequestTarget.isNullOrEmpty()) {
                mac.update("$hmacRequestTarget.".toByteArray(Charsets.UTF_8))
            }
            mac.doFinal(rawBody)
        } catch (_: GeneralSecurityException) {
            null
        }

    private fun getHeaderValuesCaseInsensitive(
        rawHeaders: Map<String, List<String>>,
        targetLowerName: String,
    ): List<String> {
        val result = mutableListOf<String>()
        for ((name, values) in rawHeaders) {
            if (name.equals(targetLowerName, ignoreCase = true)) {
                result.addAll(values)
            }
        }
        return result
    }
}
