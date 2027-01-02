package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.logging.kv
import app.hononeko.miru.persistence.model.WebhookDeliveryFilter
import app.hononeko.miru.persistence.model.WebhookDeliveryRecord
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookServerScope
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.WebhookDeliveryRepository
import app.hononeko.miru.persistence.repository.WebhookTargetRepository
import app.hononeko.miru.webhook.WebhookServerPayload
import app.hononeko.miru.webhook.WebhookTestDispatcher
import app.hononeko.miru.webhook.WebhookUrlSafety
import app.hononeko.miru.webhook.buildTestWebhookPayload
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import org.slf4j.LoggerFactory
import java.util.UUID

private const val MAX_TARGET_NAME_LENGTH = 100
private const val MAX_SIGNING_SECRET_LENGTH = 512
private const val MAX_AUTH_HEADER_VALUE_LENGTH = 2048
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F

/**
 * Manages outbound webhook targets (CRUD, validation, encryption at rest), synthetic test deliveries,
 * and paginated delivery logs.
 */
class WebhookService(
    private val targetRepository: WebhookTargetRepository,
    private val deliveryRepository: WebhookDeliveryRepository,
    private val dispatcher: WebhookTestDispatcher,
    private val encryptionKey: String?,
    private val serverInfoProvider: suspend () -> WebhookServerPayload? = { null },
    private val serverInfoByIdProvider: suspend (String) -> WebhookServerPayload? = { serverInfoProvider() },
    private val mediaServerRepository: MediaServerRepository? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val probeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
    private val enabledFeatures: Set<MiruFeature> = MiruFeature.entries.toSet(),
) {
    private val logger = LoggerFactory.getLogger(WebhookService::class.java)

    suspend fun listTargets(principal: MiruPrincipal): Either<MiruError, WebhookTargetsListResult> =
        either {
            principal.requireAdmin().bind()
            val targets = targetRepository.findAll().bind()
            WebhookTargetsListResult(
                targets = targets.map { it.toDto() },
                encryptionKeyConfigured = CredentialCrypto.isValidKey(encryptionKey),
            )
        }

    suspend fun createTarget(
        principal: MiruPrincipal,
        request: CreateWebhookTargetCommand,
    ): Either<MiruError, WebhookTargetItem> =
        either {
            principal.requireAdmin().bind()
            val name = validateName(request.name).bind()
            val url = WebhookUrlSafety.validateUrl(request.url).bind()
            val events = validateSubscribedEvents(request.subscribedEvents).bind()
            validateThresholds(
                cooldownSeconds = request.cooldownSeconds,
                concurrentStreamThreshold = request.concurrentStreamThreshold,
                bufferingSpikeThreshold = request.bufferingSpikeThreshold,
                bufferingWindowSeconds = request.bufferingWindowSeconds,
                bandwidthThresholdMbps = request.bandwidthThresholdMbps,
                staleMediaUnwatchedDays = request.staleMediaUnwatchedDays,
            ).bind()

            val (serverScope, serverIds) = resolveCreateServerScope(request.serverScope, request.serverIds).bind()
            val targetId = idGenerator()
            val encryptedSecret = encryptOptionalSigningSecret(request.signingSecret, targetId).bind()
            val (headerName, encryptedHeaderValue) =
                resolveCreateAuthHeader(request.authHeaderName, request.authHeaderValue, targetId).bind()

            val nowMs = clock()
            val record =
                WebhookTargetRecord(
                    id = targetId,
                    name = name,
                    url = url,
                    enabled = request.enabled,
                    subscribedEvents = events,
                    encryptedSigningSecret = encryptedSecret,
                    authHeaderName = headerName,
                    encryptedAuthHeaderValue = encryptedHeaderValue,
                    cooldownSeconds = request.cooldownSeconds,
                    concurrentStreamThreshold = request.concurrentStreamThreshold,
                    bufferingSpikeThreshold = request.bufferingSpikeThreshold,
                    bufferingWindowSeconds = request.bufferingWindowSeconds,
                    transcode4kOnly = request.transcode4kOnly,
                    transcodeSwOnly = request.transcodeSwOnly,
                    bandwidthThresholdMbps = request.bandwidthThresholdMbps,
                    bandwidthWanOnly = request.bandwidthWanOnly,
                    staleMediaUnwatchedDays = request.staleMediaUnwatchedDays,
                    serverScope = serverScope,
                    serverIds = serverIds,
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs,
                )
            val saved = targetRepository.insert(record).bind()
            logger.info(
                "Created outbound webhook target {} {} {} {}",
                kv("event", "webhook_target_created"),
                kv("actor", principal.username),
                kv("targetId", saved.id),
                kv("url", WebhookUrlSafety.redactUrl(saved.url)),
            )
            saved.toDto()
        }

    suspend fun updateTarget(
        principal: MiruPrincipal,
        id: String,
        request: UpdateWebhookTargetCommand,
    ): Either<MiruError, WebhookTargetItem> =
        either {
            principal.requireAdmin().bind()
            probeRateLimiter.checkAndRecord("webhook-test", principal.accountId).bind()
            val existing =
                targetRepository.findById(id).bind()
                    ?: raise(MiruError.NotFound(resource = "Webhook target", id = id))

            val name = request.name?.let { validateName(it).bind() } ?: existing.name
            val url = request.url?.let { WebhookUrlSafety.validateUrl(it).bind() } ?: existing.url
            val events =
                request.subscribedEvents?.let { validateSubscribedEvents(it, existingEvents = existing.subscribedEvents).bind() }
                    ?: existing.subscribedEvents
            val cooldownSeconds = request.cooldownSeconds ?: existing.cooldownSeconds
            val concurrentStreamThreshold = request.concurrentStreamThreshold ?: existing.concurrentStreamThreshold
            val bufferingSpikeThreshold = request.bufferingSpikeThreshold ?: existing.bufferingSpikeThreshold
            val bufferingWindowSeconds = request.bufferingWindowSeconds ?: existing.bufferingWindowSeconds
            val bandwidthThresholdMbps = request.bandwidthThresholdMbps ?: existing.bandwidthThresholdMbps
            val staleMediaUnwatchedDays = request.staleMediaUnwatchedDays ?: existing.staleMediaUnwatchedDays
            validateThresholds(
                cooldownSeconds = cooldownSeconds,
                concurrentStreamThreshold = concurrentStreamThreshold,
                bufferingSpikeThreshold = bufferingSpikeThreshold,
                bufferingWindowSeconds = bufferingWindowSeconds,
                bandwidthThresholdMbps = bandwidthThresholdMbps,
                staleMediaUnwatchedDays = staleMediaUnwatchedDays,
            ).bind()

            val (serverScope, serverIds) = resolveUpdatedServerScope(existing, request).bind()
            validateCrossOriginCredentialReuse(
                existing = existing,
                targetUrl = url,
                newSigningSecret = request.signingSecret,
                clearSigningSecret = request.clearSigningSecret,
                newAuthHeaderValue = request.authHeaderValue,
                clearAuthHeader = request.clearAuthHeader,
            ).bind()
            val encryptedSecret = resolveUpdatedSigningSecret(existing, request).bind()
            val (headerName, encryptedHeaderValue) = resolveUpdatedAuthHeader(existing, request).bind()

            val updated =
                existing.copy(
                    name = name,
                    url = url,
                    enabled = request.enabled ?: existing.enabled,
                    subscribedEvents = events,
                    encryptedSigningSecret = encryptedSecret,
                    authHeaderName = headerName,
                    encryptedAuthHeaderValue = encryptedHeaderValue,
                    cooldownSeconds = cooldownSeconds,
                    concurrentStreamThreshold = concurrentStreamThreshold,
                    bufferingSpikeThreshold = bufferingSpikeThreshold,
                    bufferingWindowSeconds = bufferingWindowSeconds,
                    transcode4kOnly = request.transcode4kOnly ?: existing.transcode4kOnly,
                    transcodeSwOnly = request.transcodeSwOnly ?: existing.transcodeSwOnly,
                    bandwidthThresholdMbps = bandwidthThresholdMbps,
                    bandwidthWanOnly = request.bandwidthWanOnly ?: existing.bandwidthWanOnly,
                    staleMediaUnwatchedDays = staleMediaUnwatchedDays,
                    serverScope = serverScope,
                    serverIds = serverIds,
                    updatedAtMs = clock(),
                )
            val changed = targetRepository.update(updated).bind()
            ensure(changed) { MiruError.NotFound(resource = "Webhook target", id = id) }

            logger.info(
                "Updated outbound webhook target {} {} {} {}",
                kv("event", "webhook_target_updated"),
                kv("actor", principal.username),
                kv("targetId", updated.id),
                kv("url", WebhookUrlSafety.redactUrl(updated.url)),
            )
            updated.toDto()
        }

    suspend fun deleteTarget(
        principal: MiruPrincipal,
        id: String,
    ): Either<MiruError, Unit> =
        either {
            principal.requireAdmin().bind()
            val deleted = targetRepository.deleteById(id).bind()
            ensure(deleted) { MiruError.NotFound(resource = "Webhook target", id = id) }
            logger.info(
                "Deleted outbound webhook target {} {} {}",
                kv("event", "webhook_target_deleted"),
                kv("actor", principal.username),
                kv("targetId", id),
            )
        }

    suspend fun testTarget(
        principal: MiruPrincipal,
        id: String,
    ): Either<MiruError, WebhookDeliveryItem> =
        either {
            principal.requireAdmin().bind()
            probeRateLimiter.checkAndRecord("webhook-test", principal.accountId).bind()
            val target =
                targetRepository.findById(id).bind()
                    ?: raise(MiruError.NotFound(resource = "Webhook target", id = id))
            val testServer =
                if (target.serverScope == WebhookServerScope.SELECTED) {
                    target.serverIds.firstNotNullOfOrNull { sid -> serverInfoByIdProvider(sid) } ?: serverInfoProvider()
                } else {
                    serverInfoProvider()
                }
            val payload =
                buildTestWebhookPayload(
                    server = testServer,
                    nowMs = clock(),
                    eventId = idGenerator(),
                )
            val delivery = dispatcher.dispatchTest(target = target, payload = payload).bind()
            logger.info(
                "Dispatched test webhook {} {} {} {}",
                kv("event", "webhook_test_dispatched"),
                kv("actor", principal.username),
                kv("targetId", target.id),
                kv("status", delivery.status.name),
            )
            delivery.toDto()
        }

    suspend fun testDraft(
        principal: MiruPrincipal,
        request: TestWebhookDraftCommand,
    ): Either<MiruError, WebhookDeliveryItem> =
        either {
            principal.requireAdmin().bind()
            probeRateLimiter.checkAndRecord("webhook-test", principal.accountId).bind()
            val existing =
                request.targetId?.trim()?.takeIf { it.isNotEmpty() }?.let { tid ->
                    targetRepository.findById(tid).bind()
                        ?: raise(MiruError.NotFound(resource = "Webhook target", id = tid))
                }
            val rawUrl =
                request.url
                    ?: existing?.url
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Destination URL is required",
                            fieldErrors = mapOf("url" to "is required when targetId is not provided"),
                        ),
                    )
            val validUrl = WebhookUrlSafety.validateUrl(rawUrl).bind()
            if (existing != null) {
                validateCrossOriginCredentialReuse(
                    existing = existing,
                    targetUrl = validUrl,
                    newSigningSecret = request.signingSecret,
                    clearSigningSecret = request.clearSigningSecret,
                    newAuthHeaderValue = request.authHeaderValue,
                    clearAuthHeader = request.clearAuthHeader,
                ).bind()
            }
            val validSecret = resolveDraftTestSigningSecret(existing, request).bind()
            val (validAuthName, validAuthValue) = resolveDraftTestAuthHeader(existing, request).bind()
            val targetName =
                request.name?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_TARGET_NAME_LENGTH)
                    ?: existing?.name
                    ?: "Draft Webhook"
            val testServer =
                if (request.serverScope == WebhookServerScope.SELECTED) {
                    request.serverIds.firstNotNullOfOrNull { sid -> serverInfoByIdProvider(sid) }
                        ?: serverInfoProvider()
                } else {
                    serverInfoProvider()
                }
            val payload =
                buildTestWebhookPayload(
                    server = testServer,
                    nowMs = clock(),
                    eventId = idGenerator(),
                )
            val delivery =
                dispatcher
                    .dispatchDraftTest(
                        url = validUrl,
                        targetName = targetName,
                        signingSecret = validSecret,
                        authHeaderName = validAuthName,
                        authHeaderValue = validAuthValue,
                        payload = payload,
                    ).bind()
            logger.info(
                "Dispatched draft test webhook {} {} {}",
                kv("event", "webhook_draft_test_dispatched"),
                kv("actor", principal.username),
                kv("status", delivery.status.name),
            )
            delivery.toDto()
        }

    private fun resolveDraftTestSigningSecret(
        existing: WebhookTargetRecord?,
        request: TestWebhookDraftCommand,
    ): Either<MiruError, String?> =
        either {
            val newSecret = request.signingSecret?.takeIf { it.isNotEmpty() }
            ensure(!(request.clearSigningSecret && newSecret != null)) {
                MiruError.ValidationError(
                    message = "Cannot both set and clear signingSecret",
                    fieldErrors = mapOf("signingSecret" to "cannot be provided when clearSigningSecret is true"),
                )
            }
            when {
                request.clearSigningSecret -> null
                newSecret != null -> validateOptionalSigningSecret(newSecret).bind()
                else ->
                    existing?.encryptedSigningSecret?.let {
                        CredentialCrypto
                            .decrypt(
                                encrypted = it,
                                encryptionKey = encryptionKey,
                                purpose = CredentialPurpose.WEBHOOK_SIGNING_SECRET,
                                recordId = existing.id,
                            ).bind()
                    }
            }
        }

    private fun resolveDraftTestAuthHeader(
        existing: WebhookTargetRecord?,
        request: TestWebhookDraftCommand,
    ): Either<MiruError, Pair<String?, String?>> =
        either {
            val requestedName = request.authHeaderName?.trim()?.takeIf { it.isNotEmpty() }
            val requestedValue = request.authHeaderValue?.takeIf { it.isNotEmpty() }
            ensure(!(request.clearAuthHeader && (requestedName != null || requestedValue != null))) {
                MiruError.ValidationError(
                    message = "Cannot both set and clear auth header",
                    fieldErrors = mapOf("authHeaderName" to "cannot be provided when clearAuthHeader is true"),
                )
            }
            if (request.clearAuthHeader) {
                return@either null to null
            }
            if (requestedName == null && requestedValue == null) {
                val existingValue =
                    existing?.encryptedAuthHeaderValue?.let {
                        CredentialCrypto
                            .decrypt(
                                encrypted = it,
                                encryptionKey = encryptionKey,
                                purpose = CredentialPurpose.WEBHOOK_AUTH_HEADER,
                                recordId = existing.id,
                            ).bind()
                    }
                return@either existing?.authHeaderName to existingValue
            }
            val effectiveName =
                if (requestedName != null) {
                    WebhookUrlSafety.validateAuthHeaderName(requestedName).bind()
                } else {
                    existing?.authHeaderName
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Auth header name is required when auth header value is set",
                                fieldErrors = mapOf("authHeaderName" to "is required when authHeaderValue is provided"),
                            ),
                        )
                }
            val effectiveValue =
                if (requestedValue != null) {
                    validateAuthHeaderValue(requestedValue).bind()
                } else {
                    existing?.encryptedAuthHeaderValue?.let {
                        CredentialCrypto
                            .decrypt(
                                encrypted = it,
                                encryptionKey = encryptionKey,
                                purpose = CredentialPurpose.WEBHOOK_AUTH_HEADER,
                                recordId = existing.id,
                            ).bind()
                    }
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Auth header value is required when auth header name is set",
                                fieldErrors = mapOf("authHeaderValue" to "is required when authHeaderName is provided"),
                            ),
                        )
                }
            effectiveName to effectiveValue
        }

    suspend fun listDeliveries(
        principal: MiruPrincipal,
        filter: WebhookDeliveryFilter,
    ): Either<MiruError, WebhookDeliveriesListResult> =
        either {
            principal.requireAdmin().bind()
            ensure(filter.limit in 1..WebhookDeliveryFilter.MAX_LIMIT) {
                MiruError.ValidationError(
                    message = "Invalid delivery log limit",
                    fieldErrors = mapOf("limit" to "must be between 1 and ${WebhookDeliveryFilter.MAX_LIMIT}"),
                )
            }
            ensure(filter.offset >= 0) {
                MiruError.ValidationError(
                    message = "Invalid delivery log offset",
                    fieldErrors = mapOf("offset" to "must be >= 0"),
                )
            }
            val page = deliveryRepository.query(filter).bind()
            WebhookDeliveriesListResult(
                items = page.items.map { it.toDto() },
                totalCount = page.totalCount,
                limit = page.limit,
                offset = page.offset,
            )
        }

    private fun validateName(raw: String): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = raw.trim()
            ensure(
                trimmed.isNotEmpty() &&
                    trimmed.length <= MAX_TARGET_NAME_LENGTH &&
                    raw.none { it.code < ASCII_SPACE || it.code == ASCII_DEL },
            ) {
                MiruError.ValidationError(
                    message = "Invalid webhook target name",
                    fieldErrors = mapOf("name" to "must be 1..$MAX_TARGET_NAME_LENGTH characters without control characters"),
                )
            }
            trimmed
        }

    private fun validateSubscribedEvents(
        rawEvents: List<String>,
        existingEvents: Collection<WebhookEventType> = emptyList(),
    ): Either<MiruError, List<WebhookEventType>> =
        either {
            ensure(rawEvents.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "At least one webhook event must be subscribed",
                    fieldErrors = mapOf("subscribedEvents" to "must contain at least one event type"),
                )
            }
            val resolved = linkedSetOf<WebhookEventType>()
            val unknown = mutableListOf<String>()
            for (raw in rawEvents) {
                val parsed = WebhookEventType.fromKey(raw)
                if (parsed == null) {
                    unknown += raw
                } else {
                    resolved += parsed
                }
            }
            ensure(unknown.isEmpty()) {
                MiruError.ValidationError(
                    message = "Unknown webhook event type(s): ${unknown.joinToString()}",
                    fieldErrors = mapOf("subscribedEvents" to "must only contain: ${WebhookEventType.allKeys.joinToString()}"),
                )
            }
            val newlyAdded = resolved - existingEvents.toSet()
            for (eventType in newlyAdded) {
                val required = requiredFeatureFor(eventType)
                if (required != null && required !in enabledFeatures) {
                    raise(required.disabledError())
                }
            }
            WebhookEventType.entries.filter { it in resolved }
        }

    private fun requiredFeatureFor(eventType: WebhookEventType): MiruFeature? =
        when (eventType) {
            WebhookEventType.MEDIA_REQUEST_CREATED,
            WebhookEventType.MEDIA_REQUEST_FAILED,
            WebhookEventType.MEDIA_REQUEST_AVAILABLE,
            -> MiruFeature.MEDIA_REQUESTS
            WebhookEventType.MEDIA_ISSUE_REPORTED -> MiruFeature.REPORTED_ISSUES
            else -> null
        }

    private fun validateThresholds(
        cooldownSeconds: Int,
        concurrentStreamThreshold: Int,
        bufferingSpikeThreshold: Int,
        bufferingWindowSeconds: Int,
        bandwidthThresholdMbps: Int,
        staleMediaUnwatchedDays: Int,
    ): Either<MiruError.ValidationError, Unit> =
        either {
            val fieldErrors = linkedMapOf<String, String>()
            if (cooldownSeconds !in WebhookTargetRecord.MIN_COOLDOWN_SECONDS..WebhookTargetRecord.MAX_COOLDOWN_SECONDS) {
                fieldErrors["cooldownSeconds"] =
                    "must be between ${WebhookTargetRecord.MIN_COOLDOWN_SECONDS} and ${WebhookTargetRecord.MAX_COOLDOWN_SECONDS}"
            }
            if (
                concurrentStreamThreshold !in
                WebhookTargetRecord.MIN_CONCURRENT_STREAM_THRESHOLD..WebhookTargetRecord.MAX_CONCURRENT_STREAM_THRESHOLD
            ) {
                fieldErrors["concurrentStreamThreshold"] =
                    "must be between ${WebhookTargetRecord.MIN_CONCURRENT_STREAM_THRESHOLD} " +
                    "and ${WebhookTargetRecord.MAX_CONCURRENT_STREAM_THRESHOLD}"
            }
            if (
                bufferingSpikeThreshold !in
                WebhookTargetRecord.MIN_BUFFERING_SPIKE_THRESHOLD..WebhookTargetRecord.MAX_BUFFERING_SPIKE_THRESHOLD
            ) {
                fieldErrors["bufferingSpikeThreshold"] =
                    "must be between ${WebhookTargetRecord.MIN_BUFFERING_SPIKE_THRESHOLD} " +
                    "and ${WebhookTargetRecord.MAX_BUFFERING_SPIKE_THRESHOLD}"
            }
            if (
                bufferingWindowSeconds !in
                WebhookTargetRecord.MIN_BUFFERING_WINDOW_SECONDS..WebhookTargetRecord.MAX_BUFFERING_WINDOW_SECONDS
            ) {
                fieldErrors["bufferingWindowSeconds"] =
                    "must be between ${WebhookTargetRecord.MIN_BUFFERING_WINDOW_SECONDS} " +
                    "and ${WebhookTargetRecord.MAX_BUFFERING_WINDOW_SECONDS}"
            }
            if (
                bandwidthThresholdMbps !in
                WebhookTargetRecord.MIN_BANDWIDTH_THRESHOLD_MBPS..WebhookTargetRecord.MAX_BANDWIDTH_THRESHOLD_MBPS
            ) {
                fieldErrors["bandwidthThresholdMbps"] =
                    "must be between ${WebhookTargetRecord.MIN_BANDWIDTH_THRESHOLD_MBPS} " +
                    "and ${WebhookTargetRecord.MAX_BANDWIDTH_THRESHOLD_MBPS}"
            }
            if (
                staleMediaUnwatchedDays !in
                WebhookTargetRecord.MIN_STALE_MEDIA_UNWATCHED_DAYS..WebhookTargetRecord.MAX_STALE_MEDIA_UNWATCHED_DAYS
            ) {
                fieldErrors["staleMediaUnwatchedDays"] =
                    "must be between ${WebhookTargetRecord.MIN_STALE_MEDIA_UNWATCHED_DAYS} " +
                    "and ${WebhookTargetRecord.MAX_STALE_MEDIA_UNWATCHED_DAYS}"
            }
            ensure(fieldErrors.isEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid webhook threshold configuration",
                    fieldErrors = fieldErrors,
                )
            }
        }

    private fun validateOptionalSigningSecret(rawSecret: String?): Either<MiruError.ValidationError, String?> =
        either {
            val secret = rawSecret?.takeIf { it.isNotEmpty() } ?: return@either null
            ensure(secret.isNotBlank() && secret.length <= MAX_SIGNING_SECRET_LENGTH && secret.none(::isControlChar)) {
                MiruError.ValidationError(
                    message = "Invalid signing secret",
                    fieldErrors =
                        mapOf("signingSecret" to "must be 1..$MAX_SIGNING_SECRET_LENGTH characters without control characters"),
                )
            }
            secret
        }

    private fun encryptOptionalSigningSecret(
        rawSecret: String?,
        targetId: String,
    ): Either<MiruError, String?> =
        either {
            val secret = validateOptionalSigningSecret(rawSecret).bind() ?: return@either null
            encryptSecretField(
                plaintext = secret,
                fieldName = "signingSecret",
                purpose = CredentialPurpose.WEBHOOK_SIGNING_SECRET,
                recordId = targetId,
            ).bind()
        }

    private fun validateOptionalAuthHeader(
        rawName: String?,
        rawValue: String?,
    ): Either<MiruError.ValidationError, Pair<String?, String?>> =
        either {
            val cleanName = rawName?.trim()?.takeIf { it.isNotEmpty() }
            val cleanValue = rawValue?.takeIf { it.isNotEmpty() }
            if (cleanName == null && cleanValue == null) {
                return@either null to null
            }
            ensure(cleanName != null) {
                MiruError.ValidationError(
                    message = "Auth header name is required when auth header value is set",
                    fieldErrors = mapOf("authHeaderName" to "is required when authHeaderValue is provided"),
                )
            }
            ensure(cleanValue != null && cleanValue.isNotBlank()) {
                MiruError.ValidationError(
                    message = "Auth header value is required when auth header name is set",
                    fieldErrors = mapOf("authHeaderValue" to "is required when authHeaderName is provided"),
                )
            }
            val validName = WebhookUrlSafety.validateAuthHeaderName(cleanName).bind()
            val validValue = validateAuthHeaderValue(cleanValue).bind()
            validName to validValue
        }

    private fun resolveCreateAuthHeader(
        rawName: String?,
        rawValue: String?,
        targetId: String,
    ): Either<MiruError, Pair<String?, String?>> =
        either {
            val (validName, validValue) = validateOptionalAuthHeader(rawName, rawValue).bind()
            if (validName == null || validValue == null) {
                return@either null to null
            }
            val encryptedValue =
                encryptSecretField(
                    plaintext = validValue,
                    fieldName = "authHeaderValue",
                    purpose = CredentialPurpose.WEBHOOK_AUTH_HEADER,
                    recordId = targetId,
                ).bind()
            validName to encryptedValue
        }

    private fun resolveUpdatedSigningSecret(
        existing: WebhookTargetRecord,
        request: UpdateWebhookTargetCommand,
    ): Either<MiruError, String?> =
        either {
            val newSecret = request.signingSecret?.takeIf { it.isNotEmpty() }
            ensure(!(request.clearSigningSecret && newSecret != null)) {
                MiruError.ValidationError(
                    message = "Cannot both set and clear signingSecret",
                    fieldErrors = mapOf("signingSecret" to "cannot be provided when clearSigningSecret is true"),
                )
            }
            when {
                request.clearSigningSecret -> null
                newSecret != null -> encryptOptionalSigningSecret(newSecret, existing.id).bind()
                else -> existing.encryptedSigningSecret
            }
        }

    private fun resolveUpdatedAuthHeader(
        existing: WebhookTargetRecord,
        request: UpdateWebhookTargetCommand,
    ): Either<MiruError, Pair<String?, String?>> =
        either {
            val requestedName = request.authHeaderName?.trim()?.takeIf { it.isNotEmpty() }
            val requestedValue = request.authHeaderValue?.takeIf { it.isNotEmpty() }
            ensure(!(request.clearAuthHeader && (requestedName != null || requestedValue != null))) {
                MiruError.ValidationError(
                    message = "Cannot both set and clear auth header",
                    fieldErrors = mapOf("authHeaderName" to "cannot be provided when clearAuthHeader is true"),
                )
            }
            if (request.clearAuthHeader) {
                return@either null to null
            }
            if (requestedName == null && requestedValue == null) {
                return@either existing.authHeaderName to existing.encryptedAuthHeaderValue
            }
            val effectiveName =
                if (requestedName != null) {
                    WebhookUrlSafety.validateAuthHeaderName(requestedName).bind()
                } else {
                    existing.authHeaderName
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Auth header name is required when auth header value is set",
                                fieldErrors = mapOf("authHeaderName" to "is required when authHeaderValue is provided"),
                            ),
                        )
                }
            val effectiveEncryptedValue =
                if (requestedValue != null) {
                    val validValue = validateAuthHeaderValue(requestedValue).bind()
                    encryptSecretField(
                        plaintext = validValue,
                        fieldName = "authHeaderValue",
                        purpose = CredentialPurpose.WEBHOOK_AUTH_HEADER,
                        recordId = existing.id,
                    ).bind()
                } else {
                    existing.encryptedAuthHeaderValue
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Auth header value is required when configuring a new auth header",
                                fieldErrors = mapOf("authHeaderValue" to "is required when authHeaderName is set"),
                            ),
                        )
                }
            effectiveName to effectiveEncryptedValue
        }

    private fun validateCrossOriginCredentialReuse(
        existing: WebhookTargetRecord,
        targetUrl: String,
        newSigningSecret: String?,
        clearSigningSecret: Boolean,
        newAuthHeaderValue: String?,
        clearAuthHeader: Boolean,
    ): Either<MiruError.ValidationError, Unit> =
        either {
            if (WebhookUrlSafety.isSameOrigin(existing.url, targetUrl)) {
                return@either
            }
            val errors = linkedMapOf<String, String>()
            val hasStoredSecret = !existing.encryptedSigningSecret.isNullOrBlank()
            val suppliedSecret = !newSigningSecret.isNullOrEmpty()
            if (hasStoredSecret && !suppliedSecret && !clearSigningSecret) {
                errors["signingSecret"] = "must be re-entered or cleared when changing the webhook URL origin"
            }
            val hasStoredAuth = !existing.encryptedAuthHeaderValue.isNullOrBlank()
            val suppliedAuth = !newAuthHeaderValue.isNullOrEmpty()
            if (hasStoredAuth && !suppliedAuth && !clearAuthHeader) {
                errors["authHeaderValue"] = "must be re-entered or cleared when changing the webhook URL origin"
            }
            ensure(errors.isEmpty()) {
                MiruError.ValidationError(
                    message = "Stored webhook credentials cannot be reused after changing the destination URL origin",
                    fieldErrors = errors,
                )
            }
        }

    private fun validateAuthHeaderValue(rawValue: String): Either<MiruError.ValidationError, String> =
        either {
            ensure(
                rawValue.isNotBlank() &&
                    rawValue.length <= MAX_AUTH_HEADER_VALUE_LENGTH &&
                    rawValue.all(::isPrintableAscii),
            ) {
                MiruError.ValidationError(
                    message = "Invalid auth header value",
                    fieldErrors =
                        mapOf(
                            "authHeaderValue" to
                                "must be 1..$MAX_AUTH_HEADER_VALUE_LENGTH printable ASCII characters",
                        ),
                )
            }
            rawValue
        }

    private fun encryptSecretField(
        plaintext: String,
        fieldName: String,
        purpose: CredentialPurpose,
        recordId: String,
    ): Either<MiruError, String> =
        either {
            ensure(CredentialCrypto.isValidKey(encryptionKey)) {
                MiruError.ValidationError(
                    message =
                        "MIRU_ENCRYPTION_KEY (at least ${CredentialCrypto.MIN_KEY_LENGTH} characters) is required " +
                            "to store webhook signing secrets or auth headers",
                    fieldErrors =
                        mapOf(
                            fieldName to
                                "MIRU_ENCRYPTION_KEY (>= ${CredentialCrypto.MIN_KEY_LENGTH} chars) must be configured on the server",
                        ),
                )
            }
            CredentialCrypto.encrypt(plaintext, encryptionKey, purpose = purpose, recordId = recordId).bind()
        }

    private suspend fun resolveCreateServerScope(
        serverScope: WebhookServerScope,
        rawServerIds: List<String>,
    ): Either<MiruError, Pair<WebhookServerScope, List<String>>> =
        either {
            val cleaned = cleanServerIds(rawServerIds).bind()
            when (serverScope) {
                WebhookServerScope.ALL -> {
                    ensure(cleaned.isEmpty()) {
                        MiruError.ValidationError(
                            message = "serverIds must be empty when serverScope is ALL",
                            fieldErrors = mapOf("serverIds" to "must be empty when serverScope is ALL"),
                        )
                    }
                    WebhookServerScope.ALL to emptyList()
                }

                WebhookServerScope.SELECTED -> {
                    val validated = validateSelectedServerIds(cleaned).bind()
                    WebhookServerScope.SELECTED to validated
                }
            }
        }

    private suspend fun resolveUpdatedServerScope(
        existing: WebhookTargetRecord,
        request: UpdateWebhookTargetCommand,
    ): Either<MiruError, Pair<WebhookServerScope, List<String>>> =
        either {
            if (request.serverScope == null && request.serverIds == null) {
                return@either existing.serverScope to existing.serverIds
            }
            val effectiveScope = request.serverScope ?: existing.serverScope
            when (effectiveScope) {
                WebhookServerScope.ALL -> {
                    if (request.serverIds != null) {
                        val cleaned = cleanServerIds(request.serverIds).bind()
                        ensure(cleaned.isEmpty()) {
                            MiruError.ValidationError(
                                message = "serverIds must be empty when serverScope is ALL",
                                fieldErrors = mapOf("serverIds" to "must be empty when serverScope is ALL"),
                            )
                        }
                    }
                    WebhookServerScope.ALL to emptyList()
                }

                WebhookServerScope.SELECTED -> {
                    val candidateIds =
                        if (request.serverIds != null) {
                            cleanServerIds(request.serverIds).bind()
                        } else {
                            existing.serverIds
                        }
                    val validated = validateSelectedServerIds(candidateIds, existingServerIds = existing.serverIds).bind()
                    WebhookServerScope.SELECTED to validated
                }
            }
        }

    private fun cleanServerIds(rawServerIds: List<String>): Either<MiruError.ValidationError, List<String>> =
        either {
            val trimmed = rawServerIds.map { it.trim() }
            ensure(trimmed.none { it.isEmpty() || it.any(::isControlChar) }) {
                MiruError.ValidationError(
                    message = "Invalid server ID in serverIds",
                    fieldErrors = mapOf("serverIds" to "must only contain non-blank server IDs without control characters"),
                )
            }
            trimmed.distinct().sorted()
        }

    private suspend fun validateSelectedServerIds(
        cleanedIds: List<String>,
        existingServerIds: Collection<String> = emptyList(),
    ): Either<MiruError, List<String>> =
        either {
            ensure(cleanedIds.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "At least one media server must be selected when serverScope is SELECTED",
                    fieldErrors = mapOf("serverIds" to "must contain at least one media server ID when serverScope is SELECTED"),
                )
            }
            val serverRepo = mediaServerRepository
            if (serverRepo != null) {
                val serversById = serverRepo.findAll().bind().associateBy { it.id }
                val unknown = cleanedIds.filterNot { it in serversById }
                ensure(unknown.isEmpty()) {
                    MiruError.ValidationError(
                        message = "Unknown media server ID(s): ${unknown.joinToString()}",
                        fieldErrors = mapOf("serverIds" to "contains unknown media server ID(s): ${unknown.joinToString()}"),
                    )
                }
                val newlySelected = cleanedIds - existingServerIds.toSet()
                for (serverId in newlySelected) {
                    val server = serversById[serverId] ?: continue
                    val required = MediaServerProviderCatalog.descriptorFor(server.serverType)?.requiredFeature
                    if (required != null && required !in enabledFeatures) {
                        raise(required.disabledError())
                    }
                }
            }
            cleanedIds
        }

    private fun isControlChar(ch: Char): Boolean = ch.code < ASCII_SPACE || ch.code == ASCII_DEL

    private fun isPrintableAscii(ch: Char): Boolean = ch.code in ASCII_SPACE until ASCII_DEL

    private fun WebhookTargetRecord.toDto(): WebhookTargetItem =
        WebhookTargetItem(
            id = id,
            name = name,
            url = WebhookUrlSafety.redactUrl(url),
            enabled = enabled,
            subscribedEvents = subscribedEvents.map { it.eventKey },
            hasSigningSecret = !encryptedSigningSecret.isNullOrBlank(),
            authHeaderName = authHeaderName,
            hasAuthHeader = !encryptedAuthHeaderValue.isNullOrBlank(),
            cooldownSeconds = cooldownSeconds,
            concurrentStreamThreshold = concurrentStreamThreshold,
            bufferingSpikeThreshold = bufferingSpikeThreshold,
            bufferingWindowSeconds = bufferingWindowSeconds,
            transcode4kOnly = transcode4kOnly,
            transcodeSwOnly = transcodeSwOnly,
            bandwidthThresholdMbps = bandwidthThresholdMbps,
            bandwidthWanOnly = bandwidthWanOnly,
            staleMediaUnwatchedDays = staleMediaUnwatchedDays,
            serverScope = serverScope,
            serverIds = serverIds,
            createdAtMs = createdAtMs,
            updatedAtMs = updatedAtMs,
        )

    private fun WebhookDeliveryRecord.toDto(): WebhookDeliveryItem =
        WebhookDeliveryItem(
            id = id,
            targetId = targetId,
            targetName = targetName,
            eventId = eventId,
            eventType = eventType,
            status = status,
            attemptCount = attemptCount,
            httpStatus = httpStatus,
            durationMs = durationMs,
            errorMessage = errorMessage,
            createdAtMs = createdAtMs,
            completedAtMs = completedAtMs,
        )
}
