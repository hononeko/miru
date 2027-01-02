package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.canonical.CanonicalExternalUrl
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.logging.kv
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.persistence.model.InboundWebhookEndpointRecord
import app.hononeko.miru.persistence.model.InboundWebhookReceiptFilter
import app.hononeko.miru.persistence.model.InboundWebhookReceiptPage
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
import java.util.Locale
import java.util.UUID

private const val RECEIPT_WRITE_THROTTLE_MS = 30_000L
private const val FAILURE_LOG_THROTTLE_MS = 5_000L
private const val RETRY_AFTER_UNAVAILABLE_SECONDS = 2L
private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_SERVICE_UNAVAILABLE = 503

/**
 * Provider-agnostic inbound webhook receiver service orchestrating admin endpoint CRUD,
 * credential verification ([InboundWebhookCredentialVerifier]), secret-stripped payload
 * classification, topic intersection, receipt telemetry ([InboundWebhookReceiptRecorder]),
 * and local vs PostgreSQL HA follower trigger dispatch.
 */
@Suppress("LongParameterList")
class InboundWebhookService(
    private val repository: InboundWebhookRepository,
    private val triggerSink: InboundTriggerSink,
    private val triggerRelayBus: TriggerRelayBus = TriggerRelayBus.Noop,
    private val leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    encryptionKey: String? = null,
    classifiers: List<InboundWebhookClassifier> = listOf(GenericInboundWebhookClassifier()),
    private val metricsListener: InboundWebhookMetricsListener = InboundWebhookMetricsListener.Noop,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    receiptThrottleMs: Long = RECEIPT_WRITE_THROTTLE_MS,
    private val enabledTopics: Set<InboundWebhookTopic> = InboundWebhookTopic.entries.toSet(),
    private val seerrIntegrationEnabled: Boolean = true,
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
    private val credentialVerifier =
        InboundWebhookCredentialVerifier(
            encryptionKey = encryptionKey,
            metricsListener = metricsListener,
        )
    private val receiptRecorder =
        InboundWebhookReceiptRecorder(
            repository = repository,
            receiptThrottleMs = receiptThrottleMs,
            failureLogThrottleMs = FAILURE_LOG_THROTTLE_MS,
            idGenerator = idGenerator,
        )

    // ---- Admin CRUD ----

    suspend fun listEndpoints(principal: MiruPrincipal): Either<MiruError, InboundWebhookListResult> =
        either {
            principal.requireAdmin().bind()
            val endpoints = repository.findAll().bind()
            InboundWebhookListResult(
                endpoints = endpoints.map { it.toItem() },
                encryptionKeyConfigured = credentialVerifier.isEncryptionKeyConfigured,
                availableClassifiers = classifiersByKey.keys.sorted(),
            )
        }

    suspend fun listReceipts(
        principal: MiruPrincipal,
        filter: InboundWebhookReceiptFilter,
    ): Either<MiruError, InboundWebhookReceiptPage> =
        either {
            principal.requireAdmin().bind()
            repository.queryReceipts(filter).bind()
        }

    suspend fun createEndpoint(
        principal: MiruPrincipal,
        command: CreateInboundWebhookCommand,
    ): Either<MiruError, CreatedInboundWebhookResult> =
        either {
            principal.requireAdmin().bind()
            val name = validateInboundEndpointName(command.name).bind()
            val classifierKey = validateInboundClassifierKey(command.classifierKey, classifiersByKey.keys).bind()
            val (sourceType, sourceInstanceId) =
                validateInboundSourceBinding(command.sourceType, command.sourceInstanceId).bind()
            ensureSourceEnabled(sourceType).bind()
            val allowedTopics = validateInboundAllowedTopics(command.allowedTopics).bind()
            ensureTopicsEnabled(allowedTopics).bind()
            val hmacScheme = validateInboundHmacSchemeForMode(command.authMode, command.hmacScheme).bind()
            val normalizedHeaderName = validateInboundAuthHeaderForMode(command.authMode, command.authHeaderName).bind()
            val customSecret = validateInboundCustomSecret(command.authMode, command.signingSecret).bind()

            val endpointId = idGenerator()
            val material = credentialVerifier.generateMaterial(command.authMode, endpointId, customSecret).bind()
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
                    hmacScheme = hmacScheme,
                    authHeaderName = normalizedHeaderName,
                    secretHash = material.secretHash,
                    encryptedSecret = material.encryptedSecret,
                    secretPrefix = material.secretPrefix,
                    externalWebhookId = command.externalWebhookId?.trim()?.takeIf { it.isNotEmpty() },
                    receiverBaseUrl = validateOptionalReceiverBaseUrl(command.receiverBaseUrl).bind(),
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
            CreatedInboundWebhookResult(endpoint = saved.toItem(), secret = material.rawSecret)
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

            val name = command.name?.let { validateInboundEndpointName(it).bind() } ?: existing.name
            val classifierKey =
                command.classifierKey?.let { requested ->
                    val normalized = requested.trim().lowercase(Locale.ROOT)
                    if (normalized == existing.classifierKey) {
                        existing.classifierKey
                    } else {
                        validateInboundClassifierKey(requested, classifiersByKey.keys).bind()
                    }
                } ?: existing.classifierKey
            val allowedTopics =
                command.allowedTopics?.let { requested ->
                    val validated = validateInboundAllowedTopics(requested).bind()
                    ensureTopicsEnabled(validated - existing.allowedTopics).bind()
                    validated
                } ?: existing.allowedTopics
            val authHeaderName =
                if (command.authHeaderName != null) {
                    ensure(existing.authMode == InboundWebhookAuthMode.HEADER_TOKEN) {
                        MiruError.ValidationError(
                            message = "authHeaderName is only supported for header_token endpoints",
                            fieldErrors = mapOf("authHeaderName" to "cannot be set for ${existing.authMode.wireValue} endpoints"),
                        )
                    }
                    validateInboundHeaderTokenName(command.authHeaderName).bind()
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
        customSecret: String? = null,
    ): Either<MiruError, RotatedInboundWebhookSecretResult> =
        either {
            principal.requireAdmin().bind()
            val existing =
                repository.findById(id).bind()
                    ?: raise(MiruError.NotFound(resource = "Inbound webhook endpoint", id = id))
            val validatedCustomSecret = validateInboundCustomSecret(existing.authMode, customSecret).bind()

            val material = credentialVerifier.generateMaterial(existing.authMode, existing.id, validatedCustomSecret).bind()
            val rotated =
                repository
                    .rotateSecret(
                        id = existing.id,
                        secretHash = material.secretHash,
                        encryptedSecret = material.encryptedSecret,
                        secretPrefix = material.secretPrefix,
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
            RotatedInboundWebhookSecretResult(endpoint = rotated.toItem(), secret = material.rawSecret)
        }

    val isEncryptionKeyConfigured: Boolean
        get() = credentialVerifier.isEncryptionKeyConfigured

    fun generateEndpointId(): String = idGenerator()

    suspend fun findEndpointsBySource(
        principal: MiruPrincipal,
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError, List<InboundWebhookEndpointItem>> =
        either {
            principal.requireAdmin().bind()
            findEndpointsBySourceInternal(sourceType, sourceInstanceId).bind()
        }

    /** Internal lookup used by server lifecycle hooks without a user principal. */
    suspend fun findEndpointsBySourceInternal(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError, List<InboundWebhookEndpointItem>> =
        either {
            repository
                .findBySource(sourceType.trim().lowercase(Locale.ROOT), sourceInstanceId.trim())
                .bind()
                .map { it.toItem() }
        }

    /**
     * Updates an existing managed inbound webhook endpoint's topics, upstream channel metadata,
     * registered base URL, and signing secret in place so its [endpointId] and receipt history
     * remain intact.
     */
    @Suppress("LongParameterList")
    suspend fun replaceManagedEndpointConfigAndSecret(
        principal: MiruPrincipal,
        endpointId: String,
        allowedTopics: List<InboundWebhookTopic>,
        signingSecret: String,
        externalWebhookId: String,
        receiverBaseUrl: String,
    ): Either<MiruError, InboundWebhookEndpointItem> =
        either {
            principal.requireAdmin().bind()
            val existing =
                repository.findById(endpointId).bind()
                    ?: raise(MiruError.NotFound(resource = "Inbound webhook endpoint", id = endpointId))
            val validatedTopics = validateInboundAllowedTopics(allowedTopics).bind()
            ensureTopicsEnabled(validatedTopics - existing.allowedTopics).bind()
            val validatedSecret = validateInboundCustomSecret(existing.authMode, signingSecret).bind()
            val material = credentialVerifier.generateMaterial(existing.authMode, existing.id, validatedSecret).bind()
            val nowMs = clock()

            val updatedRecord =
                existing.copy(
                    allowedTopics = validatedTopics,
                    externalWebhookId = externalWebhookId.trim().takeIf { it.isNotEmpty() },
                    receiverBaseUrl = validateOptionalReceiverBaseUrl(receiverBaseUrl).bind(),
                    enabled = true,
                    updatedAtMs = nowMs,
                )
            val changed = repository.update(updatedRecord).bind()
            ensure(changed) { MiruError.NotFound(resource = "Inbound webhook endpoint", id = endpointId) }
            val rotated =
                repository
                    .rotateSecret(
                        id = existing.id,
                        secretHash = material.secretHash,
                        encryptedSecret = material.encryptedSecret,
                        secretPrefix = material.secretPrefix,
                        updatedAtMs = nowMs,
                    ).bind()
                    ?: raise(MiruError.NotFound(resource = "Inbound webhook endpoint", id = endpointId))

            logger.info(
                "Reconfigured managed inbound webhook endpoint {} {} {} {}",
                kv("event", "inbound_webhook_reconfigured"),
                kv("actor", principal.username),
                kv("endpointId", rotated.id),
                kv("externalWebhookId", rotated.externalWebhookId),
            )
            rotated.toItem()
        }

    /**
     * Updates an existing managed inbound webhook endpoint's topics, upstream metadata, registered
     * base URL, and rotates its secret in place, returning the previous record snapshot so callers
     * can atomically roll back local state if an upstream write fails.
     */
    @Suppress("LongParameterList")
    suspend fun reconfigureEndpointWithFreshSecret(
        principal: MiruPrincipal,
        endpointId: String,
        allowedTopics: List<InboundWebhookTopic>,
        externalWebhookId: String?,
        receiverBaseUrl: String?,
        classifierKey: String? = null,
        enabled: Boolean = true,
    ): Either<MiruError, ReconfiguredEndpointWithRollback> =
        either {
            principal.requireAdmin().bind()
            val existing =
                repository.findById(endpointId).bind()
                    ?: raise(MiruError.NotFound(resource = "Inbound webhook endpoint", id = endpointId))
            val validatedTopics = validateInboundAllowedTopics(allowedTopics).bind()
            ensureTopicsEnabled(validatedTopics - existing.allowedTopics).bind()
            val validatedBaseUrl = validateOptionalReceiverBaseUrl(receiverBaseUrl).bind()
            val resolvedClassifier =
                if (classifierKey != null) {
                    validateInboundClassifierKey(classifierKey, classifiersByKey.keys).bind()
                } else {
                    existing.classifierKey
                }
            val material = credentialVerifier.generateMaterial(existing.authMode, existing.id, customSecret = null).bind()
            val nowMs = clock()

            val updatedRecord =
                existing.copy(
                    classifierKey = resolvedClassifier,
                    allowedTopics = validatedTopics,
                    secretHash = material.secretHash,
                    encryptedSecret = material.encryptedSecret,
                    secretPrefix = material.secretPrefix,
                    externalWebhookId = externalWebhookId?.trim()?.takeIf { it.isNotEmpty() },
                    receiverBaseUrl = validatedBaseUrl,
                    enabled = enabled,
                    updatedAtMs = nowMs,
                )
            val rotated =
                repository.updateWithSecret(updatedRecord).bind()
                    ?: raise(MiruError.NotFound(resource = "Inbound webhook endpoint", id = endpointId))

            logger.info(
                "Reconfigured inbound webhook endpoint with fresh secret {} {} {} {}",
                kv("event", "inbound_webhook_reconfigured"),
                kv("actor", principal.username),
                kv("endpointId", rotated.id),
                kv("externalWebhookId", rotated.externalWebhookId),
            )
            ReconfiguredEndpointWithRollback(
                rotated = RotatedInboundWebhookSecretResult(endpoint = rotated.toItem(), secret = material.rawSecret),
                previousRecord = existing,
            )
        }

    /** Restores a previously snapshotted endpoint record atomically after a failed upstream pairing step. */
    suspend fun restoreEndpointSnapshot(previousRecord: InboundWebhookEndpointRecord): Either<MiruError, Unit> =
        either {
            repository.updateWithSecret(previousRecord).map {}.bind()
        }

    /** Rebinds inbound webhook endpoints from an old source instance ID (e.g. `env:seerr`) to a newly persisted ID. */
    suspend fun rebindSourceInstanceInternal(
        sourceType: String,
        fromInstanceId: String,
        toInstanceId: String,
    ): Either<MiruError, Int> =
        either {
            val normalizedType = sourceType.trim().lowercase(Locale.ROOT)
            val fromId = fromInstanceId.trim()
            val toId = toInstanceId.trim()
            if (fromId == toId) return@either 0
            val existing = repository.findBySource(normalizedType, fromId).bind()
            val nowMs = clock()
            var moved = 0
            for (record in existing) {
                if (repository.update(record.copy(sourceInstanceId = toId, updatedAtMs = nowMs)).bind()) {
                    moved += 1
                }
            }
            moved
        }

    /**
     * Persists an inbound webhook endpoint using a caller-reserved [endpointId] (used by upstream
     * auto-configuration flows that must register the receiver URL upstream before storing the
     * upstream-generated signing secret).
     */
    suspend fun createManagedEndpointWithId(
        principal: MiruPrincipal,
        endpointId: String,
        command: CreateInboundWebhookCommand,
    ): Either<MiruError, InboundWebhookEndpointItem> =
        either {
            principal.requireAdmin().bind()
            ensure(isValidInboundEndpointId(endpointId)) {
                MiruError.ValidationError("Invalid reserved inbound webhook endpoint ID")
            }
            val name = validateInboundEndpointName(command.name).bind()
            val classifierKey = validateInboundClassifierKey(command.classifierKey, classifiersByKey.keys).bind()
            val (sourceType, sourceInstanceId) =
                validateInboundSourceBinding(command.sourceType, command.sourceInstanceId).bind()
            ensureSourceEnabled(sourceType).bind()
            val allowedTopics = validateInboundAllowedTopics(command.allowedTopics).bind()
            ensureTopicsEnabled(allowedTopics).bind()
            val hmacScheme = validateInboundHmacSchemeForMode(command.authMode, command.hmacScheme).bind()
            val normalizedHeaderName = validateInboundAuthHeaderForMode(command.authMode, command.authHeaderName).bind()
            val customSecret = validateInboundCustomSecret(command.authMode, command.signingSecret).bind()

            val material = credentialVerifier.generateMaterial(command.authMode, endpointId, customSecret).bind()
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
                    hmacScheme = hmacScheme,
                    authHeaderName = normalizedHeaderName,
                    secretHash = material.secretHash,
                    encryptedSecret = material.encryptedSecret,
                    secretPrefix = material.secretPrefix,
                    externalWebhookId = command.externalWebhookId?.trim()?.takeIf { it.isNotEmpty() },
                    receiverBaseUrl = validateOptionalReceiverBaseUrl(command.receiverBaseUrl).bind(),
                    enabled = command.enabled,
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs,
                )
            val saved = repository.insert(record).bind()
            logger.info(
                "Created managed inbound webhook endpoint {} {} {} {} {}",
                kv("event", "inbound_webhook_created"),
                kv("actor", principal.username),
                kv("endpointId", saved.id),
                kv("authMode", saved.authMode.wireValue),
                kv("classifier", saved.classifierKey),
            )
            saved.toItem()
        }

    suspend fun deleteEndpoint(
        principal: MiruPrincipal,
        id: String,
    ): Either<MiruError, Unit> =
        either {
            principal.requireAdmin().bind()
            val deleted = repository.deleteById(id).bind()
            ensure(deleted) { MiruError.NotFound(resource = "Inbound webhook endpoint", id = id) }
            receiptRecorder.evict(id)
            logger.info(
                "Deleted inbound webhook endpoint {} {} {}",
                kv("event", "inbound_webhook_deleted"),
                kv("actor", principal.username),
                kv("endpointId", id),
            )
        }

    /** Removes a single inbound webhook endpoint during server lifecycle teardown without a user principal. */
    suspend fun deleteEndpointInternal(id: String): Either<MiruError, Boolean> =
        either {
            val deleted = repository.deleteById(id).bind()
            if (deleted) {
                receiptRecorder.evict(id)
            }
            deleted
        }

    /** Removes all inbound webhook endpoints bound to a deleted media server or integration source. */
    suspend fun deleteEndpointsBySource(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError, Int> =
        either {
            val normalizedType = sourceType.trim().lowercase(Locale.ROOT)
            val normalizedId = sourceInstanceId.trim()
            val existing = repository.findBySource(normalizedType, normalizedId).bind()
            val deleted = repository.deleteBySource(normalizedType, normalizedId).bind()
            existing.forEach { receiptRecorder.evict(it.id) }
            deleted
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
        hmacRequestTarget: String? = null,
    ): Either<MiruError, VerifiedInboundWebhook> =
        either {
            val receivedAtMs = clock()
            if (!isValidInboundEndpointId(endpointId)) {
                metricsListener.onRequest(
                    InboundWebhookMetricsListener.UNKNOWN_CLASSIFIER,
                    InboundWebhookRequestOutcome.UNAUTHORIZED,
                )
                raise(MiruError.Unauthorized(UNIFORM_UNAUTHORIZED_MESSAGE))
            }

            val endpoint =
                repository
                    .findById(endpointId)
                    .mapLeft {
                        MiruError.ServiceUnavailable(
                            message = "Inbound webhook endpoint lookup is temporarily unavailable; please retry shortly",
                            retryAfterSeconds = RETRY_AFTER_UNAVAILABLE_SECONDS,
                        )
                    }.bind()

            if (endpoint == null) {
                metricsListener.onRequest(
                    InboundWebhookMetricsListener.UNKNOWN_CLASSIFIER,
                    InboundWebhookRequestOutcome.UNAUTHORIZED,
                )
                raise(MiruError.Unauthorized(UNIFORM_UNAUTHORIZED_MESSAGE))
            }

            if (!endpoint.enabled) {
                metricsListener.onRequest(
                    InboundWebhookMetricsListener.UNKNOWN_CLASSIFIER,
                    InboundWebhookRequestOutcome.UNAUTHORIZED,
                )
                receiptRecorder.recordFailureThrottled(
                    endpoint = endpoint,
                    receivedAtMs = receivedAtMs,
                    httpStatus = HTTP_UNAUTHORIZED,
                    outcomeCode = "disabled",
                    errorMessage = "Webhook is disabled. Enable it to accept incoming deliveries.",
                )
                raise(MiruError.Unauthorized(UNIFORM_UNAUTHORIZED_MESSAGE))
            }

            val classifierTag = resolveClassifierTag(endpoint.classifierKey)
            credentialVerifier.verify(endpoint, rawHeaders, rawBody, receivedAtMs, classifierTag, hmacRequestTarget).onLeft { failure ->
                receiptRecorder.recordFailureThrottled(
                    endpoint = endpoint,
                    receivedAtMs = receivedAtMs,
                    httpStatus = HTTP_UNAUTHORIZED,
                    outcomeCode = failure.outcomeCode,
                    errorMessage = failure.operatorMessage,
                )
                raise(MiruError.Unauthorized(UNIFORM_UNAUTHORIZED_MESSAGE))
            }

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
            val isSeerrBound =
                endpoint.classifierKey.equals(SeerrInboundWebhookClassifier.CLASSIFIER_KEY, ignoreCase = true) ||
                    endpoint.sourceType.equals(SeerrInboundWebhookClassifier.CLASSIFIER_KEY, ignoreCase = true)
            if (!seerrIntegrationEnabled && isSeerrBound) {
                return@either recordIgnoredOutcome(
                    verified = verified,
                    eventLabel = "seerr_integration_disabled",
                    outcomeCode = "seerr_integration_disabled",
                )
            }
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
            val eventLabel = sanitizeInboundEventLabel(classification.eventLabel)

            when (classification) {
                is InboundWebhookClassification.TestPing -> {
                    receiptRecorder.recordTestPing(endpoint, verified.receivedAtMs, eventLabel)
                    metricsListener.onRequest(verified.classifierTag, InboundWebhookRequestOutcome.TEST_PING)
                    InboundWebhookProcessResult(
                        outcome = InboundWebhookReceiptOutcome.TEST_PING,
                        endpointId = endpoint.id,
                        topics = emptyList(),
                        relayed = false,
                    )
                }

                is InboundWebhookClassification.Ignore -> {
                    receiptRecorder.recordIgnored(endpoint, verified.receivedAtMs, eventLabel)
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

    suspend fun recordPostAuthRateLimited(verified: VerifiedInboundWebhook) {
        receiptRecorder.recordFailureThrottled(
            endpoint = verified.endpoint,
            receivedAtMs = verified.receivedAtMs,
            httpStatus = HTTP_TOO_MANY_REQUESTS,
            outcomeCode = "rate_limited",
            errorMessage = "Per-webhook rate limit exceeded (too many requests per minute).",
        )
    }

    suspend fun recordPreAuthEndpointFailure(
        endpointId: String,
        httpStatus: Int,
        outcomeCode: String,
        operatorMessage: String,
    ) {
        if (!isValidInboundEndpointId(endpointId)) return
        val receivedAtMs = clock()
        if (!receiptRecorder.tryReservePreAuthFailureSlot(endpointId, receivedAtMs)) return
        val endpoint = repository.findById(endpointId).getOrNull()
        if (endpoint == null) {
            receiptRecorder.releaseReservedFailureSlot(endpointId, receivedAtMs)
            return
        }
        receiptRecorder.recordReservedFailure(
            endpoint = endpoint,
            receivedAtMs = receivedAtMs,
            httpStatus = httpStatus,
            outcomeCode = outcomeCode,
            errorMessage = operatorMessage,
        )
    }

    private suspend fun dispatchTopics(
        verified: VerifiedInboundWebhook,
        effectiveTopics: List<InboundWebhookTopic>,
        eventLabel: String?,
    ): Either<MiruError, InboundWebhookProcessResult> =
        either {
            val endpoint = verified.endpoint
            val activeTopics = effectiveTopics.filter { it in enabledTopics }
            if (activeTopics.isEmpty()) {
                val outcomeCode = if (effectiveTopics.isNotEmpty()) "feature_disabled" else "ignored"
                return@either recordIgnoredOutcome(verified, eventLabel, outcomeCode = outcomeCode)
            }

            val triggers =
                activeTopics.map { topic ->
                    InboundWebhookTrigger(
                        endpointId = endpoint.id,
                        topic = topic,
                        sourceType = endpoint.sourceType,
                        sourceInstanceId = endpoint.sourceInstanceId,
                        receivedAtMs = verified.receivedAtMs,
                    )
                }

            if (leadershipState.isLeader) {
                val acceptedTopics = ArrayList<InboundWebhookTopic>(triggers.size)
                for (trigger in triggers) {
                    when (triggerSink.submit(trigger)) {
                        TriggerSubmissionResult.NOT_RUNNING -> {
                            receiptRecorder.recordFailureThrottled(
                                endpoint = endpoint,
                                receivedAtMs = verified.receivedAtMs,
                                httpStatus = HTTP_SERVICE_UNAVAILABLE,
                                outcomeCode = "coordinator_unavailable",
                                errorMessage = "Trigger coordinator is starting or stopping; retry shortly.",
                            )
                            raise(
                                MiruError.ServiceUnavailable(
                                    message =
                                        "Inbound webhook trigger coordinator is starting or stopping; please retry shortly",
                                    retryAfterSeconds = RETRY_AFTER_UNAVAILABLE_SECONDS,
                                ),
                            )
                        }

                        TriggerSubmissionResult.NO_HANDLER -> Unit
                        else -> acceptedTopics += trigger.topic
                    }
                }
                if (acceptedTopics.isEmpty()) {
                    return@either recordIgnoredOutcome(verified, eventLabel, outcomeCode = "feature_disabled")
                }
                receiptRecorder.recordAccepted(endpoint, verified.receivedAtMs, eventLabel, acceptedTopics, relayed = false)
                metricsListener.onRequest(verified.classifierTag, InboundWebhookRequestOutcome.ACCEPTED)
                InboundWebhookProcessResult(
                    outcome = InboundWebhookReceiptOutcome.ACCEPTED,
                    endpointId = endpoint.id,
                    topics = acceptedTopics,
                    relayed = false,
                )
            } else {
                for (trigger in triggers) {
                    triggerRelayBus.publish(trigger).fold(
                        ifLeft = { err ->
                            metricsListener.onRequest(verified.classifierTag, InboundWebhookRequestOutcome.RELAY_FAILED)
                            receiptRecorder.recordFailureThrottled(
                                endpoint = endpoint,
                                receivedAtMs = verified.receivedAtMs,
                                httpStatus = HTTP_SERVICE_UNAVAILABLE,
                                outcomeCode = "relay_failed",
                                errorMessage = "Failed to relay trigger to the active leader node over PostgreSQL.",
                            )
                            raise(err)
                        },
                        ifRight = {},
                    )
                }
                receiptRecorder.recordAccepted(endpoint, verified.receivedAtMs, eventLabel, activeTopics, relayed = true)
                metricsListener.onRequest(verified.classifierTag, InboundWebhookRequestOutcome.RELAYED)
                InboundWebhookProcessResult(
                    outcome = InboundWebhookReceiptOutcome.ACCEPTED,
                    endpointId = endpoint.id,
                    topics = activeTopics,
                    relayed = true,
                )
            }
        }

    private suspend fun recordIgnoredOutcome(
        verified: VerifiedInboundWebhook,
        eventLabel: String?,
        outcomeCode: String = "ignored",
    ): InboundWebhookProcessResult {
        receiptRecorder.recordIgnored(verified.endpoint, verified.receivedAtMs, eventLabel, outcomeCode = outcomeCode)
        metricsListener.onRequest(verified.classifierTag, InboundWebhookRequestOutcome.IGNORED)
        return InboundWebhookProcessResult(
            outcome = InboundWebhookReceiptOutcome.IGNORED,
            endpointId = verified.endpoint.id,
            topics = emptyList(),
            relayed = false,
        )
    }

    private fun ensureTopicsEnabled(topics: Collection<InboundWebhookTopic>): Either<MiruError, Unit> =
        either {
            val disabled = topics.filterNot { it in enabledTopics }
            if (disabled.isNotEmpty()) {
                val label = disabled.joinToString(", ") { it.wireValue }
                raise(MiruError.Conflict("Inbound webhook topic(s) disabled by server configuration: $label"))
            }
        }

    private fun ensureSourceEnabled(sourceType: String?): Either<MiruError, Unit> =
        either {
            if (!seerrIntegrationEnabled &&
                sourceType.equals(SeerrInboundWebhookClassifier.CLASSIFIER_KEY, ignoreCase = true)
            ) {
                raise(MiruError.Conflict("Seerr integration is disabled by server configuration"))
            }
        }

    private fun resolveClassifierTag(classifierKey: String): String =
        if (classifierKey in classifiersByKey) classifierKey else InboundWebhookMetricsListener.UNKNOWN_CLASSIFIER

    private fun InboundWebhookEndpointRecord.toItem(): InboundWebhookEndpointItem =
        InboundWebhookEndpointItem(
            id = id,
            name = name,
            classifierKey = classifierKey,
            sourceType = sourceType,
            sourceInstanceId = sourceInstanceId,
            allowedTopics = allowedTopics.sortedBy { it.wireValue },
            authMode = authMode,
            hmacScheme = hmacScheme,
            authHeaderName = authHeaderName,
            secretPrefix = secretPrefix,
            hasSecret = true,
            externalWebhookId = externalWebhookId,
            receiverBaseUrl = receiverBaseUrl,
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
        const val UNIFORM_UNAUTHORIZED_MESSAGE: String = "Invalid webhook credentials"
    }
}

private fun validateOptionalReceiverBaseUrl(raw: String?): Either<MiruError.ValidationError, String?> =
    either {
        val trimmed = raw?.trim()?.takeIf(String::isNotEmpty) ?: return@either null
        CanonicalExternalUrl.normalizeBaseUrl(trimmed)
            ?: raise(
                MiruError.ValidationError(
                    message = "receiverBaseUrl must be a valid http(s) URL",
                    fieldErrors = mapOf("receiverBaseUrl" to "must be a valid http(s) URL"),
                ),
            )
    }
