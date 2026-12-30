package app.hononeko.miru.service

import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.TokenCrypto
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.logging.kv
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.persistence.model.InboundWebhookEndpointRecord
import app.hononeko.miru.persistence.repository.InboundWebhookRepository
import app.hononeko.miru.webhook.inbound.InboundTriggerSink
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookClassification
import app.hononeko.miru.webhook.inbound.InboundWebhookClassifier
import app.hononeko.miru.webhook.inbound.InboundWebhookHeaders
import app.hononeko.miru.webhook.inbound.InboundWebhookMetricsListener
import app.hononeko.miru.webhook.inbound.InboundWebhookRequestOutcome
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import app.hononeko.miru.webhook.inbound.InboundWebhookTrigger
import app.hononeko.miru.webhook.inbound.TriggerRelayBus
import app.hononeko.miru.webhook.inbound.TriggerSubmissionResult
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import org.slf4j.LoggerFactory
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

private const val MAX_ENDPOINT_NAME_LENGTH = 120
private const val MAX_SOURCE_INSTANCE_ID_LENGTH = 128
private const val MAX_EVENT_LABEL_LENGTH = 64
private const val SECRET_TOKEN_BYTES = 32
private const val SECRET_PREFIX_LENGTH = 12
private const val SECRET_PREFIX_TAG = "miru_wh_"
private const val HMAC_SHA256_ALGORITHM = "HmacSHA256"
private const val HMAC_SIGNATURE_PREFIX = "sha256="
private const val HMAC_REPLAY_WINDOW_SECONDS = 300L
private const val MILLIS_PER_SECOND = 1_000L
private const val RECEIPT_WRITE_THROTTLE_MS = 30_000L
private const val MAX_THROTTLE_ENTRIES = 4_096
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F
private const val UNKNOWN_CLASSIFIER_TAG = "unknown"
private const val UNIFORM_UNAUTHORIZED_MESSAGE = "Invalid webhook credentials"
private const val AUTH_HEADER_TIMESTAMP = "x-miru-timestamp"
private const val AUTH_HEADER_SIGNATURE = "x-miru-signature-256"

private val UUID_REGEX = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
private val SOURCE_TYPE_REGEX = Regex("^[a-z0-9_-]{1,32}$")
private val HEADER_TOKEN_NAME_REGEX = Regex("^[a-z0-9-]{3,64}$")
private val TIMESTAMP_REGEX = Regex("^[0-9]{1,12}$")
private val HEX_64_REGEX = Regex("^[0-9a-fA-F]{64}$")
private val HEX_FORMAT: HexFormat = HexFormat.of()

private val RESERVED_HEADER_TOKEN_NAMES: Set<String> =
    setOf(
        "authorization",
        "cookie",
        "host",
        "content-type",
        "content-length",
        "content-encoding",
        "transfer-encoding",
        "origin",
        "referer",
        "forwarded",
        "proxy-authorization",
        "x-real-ip",
        "x-api-key",
    )

/**
 * Provider-agnostic inbound webhook receiver service managing endpoint CRUD, one-time secret
 * generation/rotation, constant-time credential & raw-byte HMAC verification, secret-stripped
 * payload classification, topic intersection, throttled monotonic receipt writes, and local vs
 * PostgreSQL HA follower trigger dispatch.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class InboundWebhookService(
    private val repository: InboundWebhookRepository,
    private val triggerSink: InboundTriggerSink,
    private val triggerRelayBus: TriggerRelayBus = TriggerRelayBus.Noop,
    private val leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    private val encryptionKey: String? = null,
    classifiers: List<InboundWebhookClassifier> = listOf(GenericInboundWebhookClassifier()),
    private val metricsListener: InboundWebhookMetricsListener = InboundWebhookMetricsListener.Noop,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val receiptThrottleMs: Long = RECEIPT_WRITE_THROTTLE_MS,
) {
    private val logger = LoggerFactory.getLogger(InboundWebhookService::class.java)
    private val genericClassifier: InboundWebhookClassifier =
        classifiers.firstOrNull { it.classifierKey == GenericInboundWebhookClassifier.CLASSIFIER_KEY }
            ?: GenericInboundWebhookClassifier()
    private val classifiersByKey: Map<String, InboundWebhookClassifier> =
        buildMap {
            put(genericClassifier.classifierKey, genericClassifier)
            for (classifier in classifiers) {
                val key = classifier.classifierKey.trim().lowercase(Locale.ROOT)
                require(key.isNotEmpty()) { "InboundWebhookClassifier.classifierKey must not be blank" }
                put(key, classifier)
            }
        }
    private val lastReceiptWriteAtMs = ConcurrentHashMap<String, Long>()

    // ---- Admin CRUD ----

    suspend fun listEndpoints(principal: MiruPrincipal): Either<MiruError, InboundWebhookListResult> =
        either {
            principal.requireAdmin().bind()
            val endpoints = repository.findAll().bind()
            InboundWebhookListResult(
                endpoints = endpoints.map { it.toItem() },
                encryptionKeyConfigured = CredentialCrypto.isValidKey(encryptionKey),
                availableClassifiers = classifiersByKey.keys.sorted(),
            )
        }

    suspend fun createEndpoint(
        principal: MiruPrincipal,
        command: CreateInboundWebhookCommand,
    ): Either<MiruError, CreatedInboundWebhookResult> =
        either {
            principal.requireAdmin().bind()
            val name = validateName(command.name).bind()
            val classifierKey = validateClassifierKey(command.classifierKey).bind()
            val (sourceType, sourceInstanceId) = validateSourceBinding(command.sourceType, command.sourceInstanceId).bind()
            val allowedTopics = validateAllowedTopics(command.allowedTopics).bind()
            val normalizedHeaderName = validateAuthHeaderForMode(command.authMode, command.authHeaderName).bind()

            val endpointId = idGenerator()
            val (rawSecret, secretPrefix, secretHash, encryptedSecret) =
                generateCredentialMaterial(command.authMode, endpointId).bind()

            val nowMs = clock()
            val record =
                InboundWebhookEndpointRecord(
                    id = endpointId,
                    name = name,
                    classifierKey = classifierKey,
                    sourceType = sourceType,
                    sourceInstanceId = sourceInstanceId,
                    allowedTopics = allowedTopics,
                    authMode = command.authMode,
                    authHeaderName = normalizedHeaderName,
                    secretHash = secretHash,
                    encryptedSecret = encryptedSecret,
                    secretPrefix = secretPrefix,
                    enabled = command.enabled,
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs,
                )
            val saved = repository.insert(record).bind()
            logger.info(
                "Created inbound webhook endpoint {} {} {} {} {}",
                kv("event", "inbound_webhook_created"),
                kv("actor", principal.username),
                kv("endpointId", saved.id),
                kv("authMode", saved.authMode.wireValue),
                kv("classifier", saved.classifierKey),
            )
            CreatedInboundWebhookResult(endpoint = saved.toItem(), secret = rawSecret)
        }

    suspend fun updateEndpoint(
        principal: MiruPrincipal,
        id: String,
        command: UpdateInboundWebhookCommand,
    ): Either<MiruError, InboundWebhookEndpointItem> =
        either {
            principal.requireAdmin().bind()
            val existing =
                repository.findById(id).bind()
                    ?: raise(MiruError.NotFound(resource = "Inbound webhook endpoint", id = id))

            val name = command.name?.let { validateName(it).bind() } ?: existing.name
            val classifierKey = command.classifierKey?.let { validateClassifierKey(it).bind() } ?: existing.classifierKey
            val allowedTopics = command.allowedTopics?.let { validateAllowedTopics(it).bind() } ?: existing.allowedTopics
            val authHeaderName =
                if (command.authHeaderName != null) {
                    ensure(existing.authMode == InboundWebhookAuthMode.HEADER_TOKEN) {
                        MiruError.ValidationError(
                            message = "authHeaderName is only supported for header_token endpoints",
                            fieldErrors = mapOf("authHeaderName" to "cannot be set for ${existing.authMode.wireValue} endpoints"),
                        )
                    }
                    validateHeaderTokenName(command.authHeaderName).bind()
                } else {
                    existing.authHeaderName
                }

            val updated =
                existing.copy(
                    name = name,
                    classifierKey = classifierKey,
                    allowedTopics = allowedTopics,
                    authHeaderName = authHeaderName,
                    enabled = command.enabled ?: existing.enabled,
                    updatedAtMs = clock(),
                )
            val changed = repository.update(updated).bind()
            ensure(changed) { MiruError.NotFound(resource = "Inbound webhook endpoint", id = id) }
            logger.info(
                "Updated inbound webhook endpoint {} {} {} {}",
                kv("event", "inbound_webhook_updated"),
                kv("actor", principal.username),
                kv("endpointId", updated.id),
                kv("enabled", updated.enabled),
            )
            updated.toItem()
        }

    suspend fun rotateSecret(
        principal: MiruPrincipal,
        id: String,
    ): Either<MiruError, RotatedInboundWebhookSecretResult> =
        either {
            principal.requireAdmin().bind()
            val existing =
                repository.findById(id).bind()
                    ?: raise(MiruError.NotFound(resource = "Inbound webhook endpoint", id = id))

            val (rawSecret, secretPrefix, secretHash, encryptedSecret) =
                generateCredentialMaterial(existing.authMode, existing.id).bind()

            val rotated =
                repository
                    .rotateSecret(
                        id = existing.id,
                        secretHash = secretHash,
                        encryptedSecret = encryptedSecret,
                        secretPrefix = secretPrefix,
                        updatedAtMs = clock(),
                    ).bind()
                    ?: raise(MiruError.NotFound(resource = "Inbound webhook endpoint", id = id))

            logger.info(
                "Rotated inbound webhook endpoint secret {} {} {} {}",
                kv("event", "inbound_webhook_secret_rotated"),
                kv("actor", principal.username),
                kv("endpointId", rotated.id),
                kv("authMode", rotated.authMode.wireValue),
            )
            RotatedInboundWebhookSecretResult(endpoint = rotated.toItem(), secret = rawSecret)
        }

    suspend fun deleteEndpoint(
        principal: MiruPrincipal,
        id: String,
    ): Either<MiruError, Unit> =
        either {
            principal.requireAdmin().bind()
            val deleted = repository.deleteById(id).bind()
            ensure(deleted) { MiruError.NotFound(resource = "Inbound webhook endpoint", id = id) }
            lastReceiptWriteAtMs.remove(id)
            logger.info(
                "Deleted inbound webhook endpoint {} {} {}",
                kv("event", "inbound_webhook_deleted"),
                kv("actor", principal.username),
                kv("endpointId", id),
            )
        }

    // ---- Inbound Verification & Dispatch ----

    /**
     * Authenticates an incoming webhook request in constant time before post-auth rate limiting
     * or payload classification.
     *
     * Returns uniform `401 Unauthorized` on malformed UUID, unknown ID, disabled endpoint,
     * missing/duplicate headers, invalid token/signature, replay timestamp outside `±300 s`, or
     * decryption error (logging an operator-visible `ERROR` + `decrypt_error` metric on decrypt failure).
     */
    suspend fun authenticate(
        endpointId: String,
        rawHeaders: Map<String, List<String>>,
        rawBody: ByteArray,
    ): Either<MiruError, VerifiedInboundWebhook> =
        either {
            val receivedAtMs = clock()
            if (!UUID_REGEX.matches(endpointId)) {
                metricsListener.onRequest(UNKNOWN_CLASSIFIER_TAG, InboundWebhookRequestOutcome.UNAUTHORIZED)
                raise(MiruError.Unauthorized(UNIFORM_UNAUTHORIZED_MESSAGE))
            }

            val endpoint =
                repository
                    .findById(endpointId)
                    .mapLeft {
                        MiruError.ServiceUnavailable(
                            message = "Inbound webhook endpoint lookup is temporarily unavailable; please retry shortly",
                            retryAfterSeconds = 2L,
                        )
                    }.bind()

            if (endpoint == null || !endpoint.enabled) {
                metricsListener.onRequest(UNKNOWN_CLASSIFIER_TAG, InboundWebhookRequestOutcome.UNAUTHORIZED)
                raise(MiruError.Unauthorized(UNIFORM_UNAUTHORIZED_MESSAGE))
            }

            val classifierTag = resolveClassifierTag(endpoint.classifierKey)
            val verification = verifyCredentials(endpoint, rawHeaders, rawBody, receivedAtMs, classifierTag)
            verification.bind()

            val sanitizedHeaders =
                InboundWebhookHeaders.fromSanitized(
                    rawHeaders = rawHeaders,
                    extraBlockedHeaderNames = setOfNotNull(endpoint.authHeaderName),
                )
            VerifiedInboundWebhook(
                endpoint = endpoint,
                sanitizedHeaders = sanitizedHeaders,
                rawBody = rawBody,
                receivedAtMs = receivedAtMs,
                classifierTag = classifierTag,
            )
        }

    /**
     * Classifies a verified webhook request with secret-stripped headers, intersects classified
     * topics with `endpoint.allowedTopics`, updates receipt telemetry, and dispatches locally
     * (leader) or relays over PostgreSQL `NOTIFY` (follower).
     */
    suspend fun processVerified(verified: VerifiedInboundWebhook): Either<MiruError, InboundWebhookProcessResult> =
        either {
            val endpoint = verified.endpoint
            val classifier = classifiersByKey[endpoint.classifierKey] ?: genericClassifier
            val classification =
                Either
                    .catch { classifier.classify(verified.sanitizedHeaders, verified.rawBody) }
                    .fold(
                        ifLeft = { err ->
                            logger.warn(
                                "Inbound webhook classifier '{}' threw for endpoint {}: {}",
                                classifier.classifierKey,
                                endpoint.id,
                                err.message ?: err::class.simpleName,
                            )
                            InboundWebhookClassification.FallbackAll(eventLabel = null)
                        },
                        ifRight = { it },
                    )
            val eventLabel = sanitizeEventLabel(classification.eventLabel)

            when (classification) {
                is InboundWebhookClassification.TestPing -> {
                    recordTestPingReceipt(endpoint.id, verified.receivedAtMs, eventLabel)
                    metricsListener.onRequest(verified.classifierTag, InboundWebhookRequestOutcome.TEST_PING)
                    InboundWebhookProcessResult(
                        outcome = InboundWebhookReceiptOutcome.TEST_PING,
                        endpointId = endpoint.id,
                        topics = emptyList(),
                        relayed = false,
                    )
                }

                is InboundWebhookClassification.Ignore -> {
                    recordThrottledReceipt(endpoint.id, verified.receivedAtMs, eventLabel)
                    metricsListener.onRequest(verified.classifierTag, InboundWebhookRequestOutcome.IGNORED)
                    InboundWebhookProcessResult(
                        outcome = InboundWebhookReceiptOutcome.IGNORED,
                        endpointId = endpoint.id,
                        topics = emptyList(),
                        relayed = false,
                    )
                }

                is InboundWebhookClassification.Trigger -> {
                    val effectiveTopics =
                        (classification.topics intersect endpoint.allowedTopics).sortedBy { it.wireValue }
                    dispatchTopics(verified, effectiveTopics, eventLabel).bind()
                }

                is InboundWebhookClassification.FallbackAll -> {
                    val effectiveTopics = endpoint.allowedTopics.sortedBy { it.wireValue }
                    dispatchTopics(verified, effectiveTopics, eventLabel).bind()
                }
            }
        }

    fun recordIngressMetric(
        classifierTag: String,
        outcome: InboundWebhookRequestOutcome,
    ) {
        metricsListener.onRequest(classifierTag, outcome)
    }

    // ---- Internal Verification & Dispatch Helpers ----

    private suspend fun dispatchTopics(
        verified: VerifiedInboundWebhook,
        effectiveTopics: List<InboundWebhookTopic>,
        eventLabel: String?,
    ): Either<MiruError, InboundWebhookProcessResult> =
        either {
            val endpoint = verified.endpoint
            if (effectiveTopics.isEmpty()) {
                recordThrottledReceipt(endpoint.id, verified.receivedAtMs, eventLabel)
                metricsListener.onRequest(verified.classifierTag, InboundWebhookRequestOutcome.IGNORED)
                return@either InboundWebhookProcessResult(
                    outcome = InboundWebhookReceiptOutcome.IGNORED,
                    endpointId = endpoint.id,
                    topics = emptyList(),
                    relayed = false,
                )
            }

            val triggers =
                effectiveTopics.map { topic ->
                    InboundWebhookTrigger(
                        endpointId = endpoint.id,
                        topic = topic,
                        sourceType = endpoint.sourceType,
                        sourceInstanceId = endpoint.sourceInstanceId,
                        receivedAtMs = verified.receivedAtMs,
                    )
                }

            if (leadershipState.isLeader) {
                for (trigger in triggers) {
                    if (triggerSink.submit(trigger) == TriggerSubmissionResult.NOT_RUNNING) {
                        raise(
                            MiruError.ServiceUnavailable(
                                message =
                                    "Inbound webhook trigger coordinator is starting or stopping; please retry shortly",
                                retryAfterSeconds = 2L,
                            ),
                        )
                    }
                }
                recordThrottledReceipt(endpoint.id, verified.receivedAtMs, eventLabel)
                metricsListener.onRequest(verified.classifierTag, InboundWebhookRequestOutcome.ACCEPTED)
                InboundWebhookProcessResult(
                    outcome = InboundWebhookReceiptOutcome.ACCEPTED,
                    endpointId = endpoint.id,
                    topics = effectiveTopics,
                    relayed = false,
                )
            } else {
                for (trigger in triggers) {
                    triggerRelayBus.publish(trigger).fold(
                        ifLeft = { err ->
                            metricsListener.onRequest(verified.classifierTag, InboundWebhookRequestOutcome.RELAY_FAILED)
                            raise(err)
                        },
                        ifRight = {},
                    )
                }
                recordThrottledReceipt(endpoint.id, verified.receivedAtMs, eventLabel)
                metricsListener.onRequest(verified.classifierTag, InboundWebhookRequestOutcome.RELAYED)
                InboundWebhookProcessResult(
                    outcome = InboundWebhookReceiptOutcome.ACCEPTED,
                    endpointId = endpoint.id,
                    topics = effectiveTopics,
                    relayed = true,
                )
            }
        }

    private fun verifyCredentials(
        endpoint: InboundWebhookEndpointRecord,
        rawHeaders: Map<String, List<String>>,
        rawBody: ByteArray,
        receivedAtMs: Long,
        classifierTag: String,
    ): Either<MiruError.Unauthorized, Unit> =
        when (endpoint.authMode) {
            InboundWebhookAuthMode.BEARER_TOKEN -> verifyBearerToken(endpoint, rawHeaders)
            InboundWebhookAuthMode.HEADER_TOKEN -> verifyHeaderToken(endpoint, rawHeaders)
            InboundWebhookAuthMode.HMAC_SHA256 -> verifyHmacSha256(endpoint, rawHeaders, rawBody, receivedAtMs, classifierTag)
        }

    private fun verifyBearerToken(
        endpoint: InboundWebhookEndpointRecord,
        rawHeaders: Map<String, List<String>>,
    ): Either<MiruError.Unauthorized, Unit> {
        val expectedHash = endpoint.secretHash ?: return unauthorizedFailure()
        val authValues = getHeaderValuesCaseInsensitive(rawHeaders, "authorization")
        if (authValues.size != 1) return unauthorizedFailure()
        val headerValue = authValues.single().trim()
        val bearerPrefix = "Bearer "
        if (!headerValue.startsWith(bearerPrefix, ignoreCase = true)) return unauthorizedFailure()
        val token = headerValue.substring(bearerPrefix.length).trim()
        if (token.isEmpty()) return unauthorizedFailure()
        return verifySha256ConstantTime(expectedHash, token)
    }

    private fun verifyHeaderToken(
        endpoint: InboundWebhookEndpointRecord,
        rawHeaders: Map<String, List<String>>,
    ): Either<MiruError.Unauthorized, Unit> {
        val expectedHash = endpoint.secretHash ?: return unauthorizedFailure()
        val headerName = endpoint.authHeaderName ?: return unauthorizedFailure()
        val values = getHeaderValuesCaseInsensitive(rawHeaders, headerName)
        if (values.size != 1) return unauthorizedFailure()
        val token = values.single().trim()
        if (token.isEmpty()) return unauthorizedFailure()
        return verifySha256ConstantTime(expectedHash, token)
    }

    private fun verifyHmacSha256(
        endpoint: InboundWebhookEndpointRecord,
        rawHeaders: Map<String, List<String>>,
        rawBody: ByteArray,
        receivedAtMs: Long,
        classifierTag: String,
    ): Either<MiruError.Unauthorized, Unit> {
        val encrypted = endpoint.encryptedSecret ?: return unauthorizedFailure()
        val tsValues = getHeaderValuesCaseInsensitive(rawHeaders, AUTH_HEADER_TIMESTAMP)
        val sigValues = getHeaderValuesCaseInsensitive(rawHeaders, AUTH_HEADER_SIGNATURE)
        if (tsValues.size != 1 || sigValues.size != 1) return unauthorizedFailure()

        val tsText = tsValues.single().trim()
        if (!TIMESTAMP_REGEX.matches(tsText)) return unauthorizedFailure()
        val timestampSeconds = tsText.toLongOrNull() ?: return unauthorizedFailure()
        val nowSeconds = receivedAtMs / MILLIS_PER_SECOND
        if (abs(nowSeconds - timestampSeconds) > HMAC_REPLAY_WINDOW_SECONDS) return unauthorizedFailure()

        val sigText = sigValues.single().trim()
        if (!sigText.startsWith(HMAC_SIGNATURE_PREFIX)) return unauthorizedFailure()
        val hexSig = sigText.removePrefix(HMAC_SIGNATURE_PREFIX)
        if (!HEX_64_REGEX.matches(hexSig)) return unauthorizedFailure()
        val providedBytes = Either.catch { HEX_FORMAT.parseHex(hexSig) }.getOrNull() ?: return unauthorizedFailure()

        val plaintextSecret =
            CredentialCrypto
                .decrypt(
                    encrypted = encrypted,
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
                        return Either.Left(MiruError.Unauthorized(UNIFORM_UNAUTHORIZED_MESSAGE))
                    },
                    ifRight = { it },
                )

        val expectedBytes = computeRawBodyHmacSha256(plaintextSecret, tsText, rawBody) ?: return unauthorizedFailure()
        return if (MessageDigest.isEqual(expectedBytes, providedBytes)) {
            Either.Right(Unit)
        } else {
            unauthorizedFailure()
        }
    }

    private fun verifySha256ConstantTime(
        expectedHexHash: String,
        providedToken: String,
    ): Either<MiruError.Unauthorized, Unit> {
        val providedHash = TokenCrypto.sha256Hex(providedToken)
        val matched =
            MessageDigest.isEqual(
                expectedHexHash.toByteArray(Charsets.US_ASCII),
                providedHash.toByteArray(Charsets.US_ASCII),
            )
        return if (matched) Either.Right(Unit) else unauthorizedFailure()
    }

    private fun unauthorizedFailure(): Either<MiruError.Unauthorized, Unit> {
        metricsListener.onRequest(UNKNOWN_CLASSIFIER_TAG, InboundWebhookRequestOutcome.UNAUTHORIZED)
        return Either.Left(MiruError.Unauthorized(UNIFORM_UNAUTHORIZED_MESSAGE))
    }

    private fun computeRawBodyHmacSha256(
        secret: String,
        timestampText: String,
        rawBody: ByteArray,
    ): ByteArray? =
        try {
            val mac = Mac.getInstance(HMAC_SHA256_ALGORITHM)
            mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), HMAC_SHA256_ALGORITHM))
            mac.update("$timestampText.".toByteArray(Charsets.US_ASCII))
            mac.doFinal(rawBody)
        } catch (_: GeneralSecurityException) {
            null
        }

    private suspend fun recordTestPingReceipt(
        endpointId: String,
        receivedAtMs: Long,
        eventLabel: String?,
    ) {
        repository.recordReceiptUnconditional(endpointId, receivedAtMs, eventLabel).fold(
            ifLeft = { err ->
                logger.warn("Failed recording TestPing receipt for inbound webhook {}: {}", endpointId, err.message)
            },
            ifRight = {
                recordThrottleWatermark(endpointId, receivedAtMs)
            },
        )
    }

    private suspend fun recordThrottledReceipt(
        endpointId: String,
        receivedAtMs: Long,
        eventLabel: String?,
    ) {
        if (!tryAcquireReceiptWriteSlot(endpointId, receivedAtMs)) return
        repository.recordReceiptMonotonic(endpointId, receivedAtMs, eventLabel).onLeft { err ->
            logger.warn("Failed recording monotonic receipt for inbound webhook {}: {}", endpointId, err.message)
            // Roll back throttle slot only if it still matches this attempt so the next request can retry.
            lastReceiptWriteAtMs.remove(endpointId, receivedAtMs)
        }
    }

    private fun tryAcquireReceiptWriteSlot(
        endpointId: String,
        nowMs: Long,
    ): Boolean {
        if (lastReceiptWriteAtMs.size >= MAX_THROTTLE_ENTRIES && !lastReceiptWriteAtMs.containsKey(endpointId)) {
            lastReceiptWriteAtMs.clear()
        }
        var acquired = false
        lastReceiptWriteAtMs.compute(endpointId) { _, prev ->
            if (prev == null || nowMs - prev >= receiptThrottleMs) {
                acquired = true
                nowMs
            } else {
                prev
            }
        }
        return acquired
    }

    private fun recordThrottleWatermark(
        endpointId: String,
        nowMs: Long,
    ) {
        if (lastReceiptWriteAtMs.size >= MAX_THROTTLE_ENTRIES && !lastReceiptWriteAtMs.containsKey(endpointId)) {
            lastReceiptWriteAtMs.clear()
        }
        lastReceiptWriteAtMs.compute(endpointId) { _, prev ->
            if (prev == null || nowMs > prev) nowMs else prev
        }
    }

    // ---- Credential Generation & Validation Helpers ----

    private data class GeneratedCredentialMaterial(
        val rawSecret: String,
        val secretPrefix: String,
        val secretHash: String?,
        val encryptedSecret: String?,
    )

    private fun generateCredentialMaterial(
        authMode: InboundWebhookAuthMode,
        endpointId: String,
    ): Either<MiruError, GeneratedCredentialMaterial> =
        either {
            val rawSecret = "$SECRET_PREFIX_TAG${TokenCrypto.generateToken(SECRET_TOKEN_BYTES)}"
            val secretPrefix = rawSecret.take(SECRET_PREFIX_LENGTH)
            when (authMode) {
                InboundWebhookAuthMode.BEARER_TOKEN,
                InboundWebhookAuthMode.HEADER_TOKEN,
                ->
                    GeneratedCredentialMaterial(
                        rawSecret = rawSecret,
                        secretPrefix = secretPrefix,
                        secretHash = TokenCrypto.sha256Hex(rawSecret),
                        encryptedSecret = null,
                    )

                InboundWebhookAuthMode.HMAC_SHA256 -> {
                    ensure(CredentialCrypto.isValidKey(encryptionKey)) {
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
                    GeneratedCredentialMaterial(
                        rawSecret = rawSecret,
                        secretPrefix = secretPrefix,
                        secretHash = null,
                        encryptedSecret = encrypted,
                    )
                }
            }
        }

    private fun validateName(raw: String): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = raw.trim()
            ensure(
                trimmed.isNotEmpty() &&
                    trimmed.length <= MAX_ENDPOINT_NAME_LENGTH &&
                    raw.none(::isControlChar),
            ) {
                MiruError.ValidationError(
                    message = "Invalid inbound webhook endpoint name",
                    fieldErrors = mapOf("name" to "must be 1..$MAX_ENDPOINT_NAME_LENGTH characters without control characters"),
                )
            }
            trimmed
        }

    private fun validateClassifierKey(raw: String): Either<MiruError.ValidationError, String> =
        either {
            val normalized = raw.trim().lowercase(Locale.ROOT)
            ensure(normalized in classifiersByKey) {
                MiruError.ValidationError(
                    message = "Unknown inbound webhook classifier '$raw'",
                    fieldErrors = mapOf("classifierKey" to "must be one of: ${classifiersByKey.keys.sorted().joinToString()}"),
                )
            }
            normalized
        }

    private fun validateSourceBinding(
        rawSourceType: String?,
        rawSourceInstanceId: String?,
    ): Either<MiruError.ValidationError, Pair<String?, String?>> =
        either {
            val sourceType = rawSourceType?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
            val sourceInstanceId = rawSourceInstanceId?.trim()?.takeIf { it.isNotEmpty() }
            if (sourceType == null && sourceInstanceId == null) {
                return@either null to null
            }
            ensure(sourceType != null && sourceInstanceId != null) {
                val missingField = if (sourceType == null) "sourceType" else "sourceInstanceId"
                MiruError.ValidationError(
                    message = "sourceType and sourceInstanceId must either both be set or both be omitted",
                    fieldErrors = mapOf(missingField to "must be provided together with its paired source field"),
                )
            }
            ensure(SOURCE_TYPE_REGEX.matches(sourceType)) {
                MiruError.ValidationError(
                    message = "Invalid sourceType '$sourceType'",
                    fieldErrors = mapOf("sourceType" to "must match ^[a-z0-9_-]{1,32}$"),
                )
            }
            ensure(sourceInstanceId.length <= MAX_SOURCE_INSTANCE_ID_LENGTH && sourceInstanceId.none(::isControlChar)) {
                MiruError.ValidationError(
                    message = "Invalid sourceInstanceId",
                    fieldErrors =
                        mapOf(
                            "sourceInstanceId" to
                                "must be 1..$MAX_SOURCE_INSTANCE_ID_LENGTH characters without control characters",
                        ),
                )
            }
            sourceType to sourceInstanceId
        }

    private fun validateAllowedTopics(rawTopics: List<InboundWebhookTopic>): Either<MiruError.ValidationError, Set<InboundWebhookTopic>> =
        either {
            ensure(rawTopics.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "At least one allowed topic is required",
                    fieldErrors = mapOf("allowedTopics" to "must contain at least one topic"),
                )
            }
            rawTopics.toCollection(LinkedHashSet())
        }

    private fun validateAuthHeaderForMode(
        authMode: InboundWebhookAuthMode,
        rawHeaderName: String?,
    ): Either<MiruError.ValidationError, String?> =
        either {
            val cleaned = rawHeaderName?.trim()?.takeIf { it.isNotEmpty() }
            when (authMode) {
                InboundWebhookAuthMode.HEADER_TOKEN -> {
                    ensure(cleaned != null) {
                        MiruError.ValidationError(
                            message = "authHeaderName is required for header_token auth mode",
                            fieldErrors = mapOf("authHeaderName" to "is required when authMode is header_token"),
                        )
                    }
                    validateHeaderTokenName(cleaned).bind()
                }

                InboundWebhookAuthMode.BEARER_TOKEN,
                InboundWebhookAuthMode.HMAC_SHA256,
                -> {
                    ensure(cleaned == null) {
                        MiruError.ValidationError(
                            message = "authHeaderName must not be set for ${authMode.wireValue} auth mode",
                            fieldErrors = mapOf("authHeaderName" to "only allowed when authMode is header_token"),
                        )
                    }
                    null
                }
            }
        }

    private fun validateHeaderTokenName(raw: String): Either<MiruError.ValidationError, String> =
        either {
            val normalized = raw.trim().lowercase(Locale.ROOT)
            ensure(HEADER_TOKEN_NAME_REGEX.matches(normalized)) {
                MiruError.ValidationError(
                    message = "Invalid authHeaderName '$raw'",
                    fieldErrors = mapOf("authHeaderName" to "must match ^[a-z0-9-]{3,64}$ (ASCII letters, digits, hyphens)"),
                )
            }
            ensure(!isReservedHeaderName(normalized)) {
                MiruError.ValidationError(
                    message = "Header name '$normalized' is reserved and cannot be used for header_token auth",
                    fieldErrors = mapOf("authHeaderName" to "header '$normalized' is reserved"),
                )
            }
            normalized
        }

    private fun isReservedHeaderName(normalizedLower: String): Boolean =
        normalizedLower in RESERVED_HEADER_TOKEN_NAMES ||
            normalizedLower.startsWith("x-forwarded-") ||
            normalizedLower.startsWith("x-miru-")

    private fun resolveClassifierTag(classifierKey: String): String =
        if (classifierKey in classifiersByKey) classifierKey else UNKNOWN_CLASSIFIER_TAG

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

    private fun sanitizeEventLabel(raw: String?): String? {
        if (raw == null) return null
        val cleaned =
            raw
                .trim()
                .filterNot(::isControlChar)
                .take(MAX_EVENT_LABEL_LENGTH)
                .trim()
        return cleaned.takeIf { it.isNotEmpty() }
    }

    private fun isControlChar(ch: Char): Boolean = ch.code < ASCII_SPACE || ch.code == ASCII_DEL

    private fun InboundWebhookEndpointRecord.toItem(): InboundWebhookEndpointItem =
        InboundWebhookEndpointItem(
            id = id,
            name = name,
            classifierKey = classifierKey,
            sourceType = sourceType,
            sourceInstanceId = sourceInstanceId,
            allowedTopics = allowedTopics.sortedBy { it.wireValue },
            authMode = authMode,
            authHeaderName = authHeaderName,
            secretPrefix = secretPrefix,
            hasSecret = true,
            enabled = enabled,
            receiverPath = "$INBOUND_RECEIVER_PATH_PREFIX$id",
            lastReceivedAtMs = lastReceivedAtMs,
            lastEventLabel = lastEventLabel,
            createdAtMs = createdAtMs,
            updatedAtMs = updatedAtMs,
        )

    companion object {
        const val INBOUND_RECEIVER_PATH_PREFIX: String = "/api/v1/webhooks/inbound/"
        const val MAX_RAW_BODY_BYTES: Long = 16L * 1024L
    }
}
