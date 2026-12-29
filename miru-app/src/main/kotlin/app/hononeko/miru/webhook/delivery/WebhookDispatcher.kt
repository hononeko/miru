package app.hononeko.miru.webhook.delivery

import app.hononeko.miru.adapter.http.HardenedHttpClientFactory
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.OutboundIpPolicy
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.logging.kv
import app.hononeko.miru.persistence.model.WebhookDeliveryRecord
import app.hononeko.miru.persistence.model.WebhookDeliveryStatus
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.persistence.port.withBackgroundWritePriority
import app.hononeko.miru.persistence.repository.WebhookDeliveryRepository
import app.hononeko.miru.webhook.engine.WebhookDeliverySink
import app.hononeko.miru.webhook.WebhookPayload
import app.hononeko.miru.webhook.WebhookTestDispatcher
import app.hononeko.miru.webhook.WebhookUrlSafety
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.slf4j.LoggerFactory
import java.net.URI
import java.util.UUID

private const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000L
private const val DEFAULT_REQUEST_TIMEOUT_MS = 10_000L
private const val MAX_RESPONSE_SNIPPET_BYTES = 1_024
private const val HTTP_OK_MIN = 200
private const val HTTP_OK_MAX = 299
private const val HTTP_REDIRECT_MIN = 300
private const val HTTP_REDIRECT_MAX = 399
private const val HTTP_REQUEST_TIMEOUT = 408
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_SERVER_ERROR_MIN = 500
private const val HTTP_SERVER_ERROR_MAX = 599
private const val HEADER_EVENT = "X-Miru-Event"
private const val HEADER_DELIVERY = "X-Miru-Delivery"
private const val HEADER_SIGNATURE = "X-Miru-Signature-256"

fun createWebhookHttpClient(
    engine: HttpClientEngine? = null,
    dnsResolver: DnsResolver = SystemDnsResolver,
    policy: OutboundIpPolicy = OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK,
    connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
): HttpClient =
    HardenedHttpClientFactory.createKtorClient(
        engine = engine,
        policy = policy,
        dnsResolver = dnsResolver,
        targetLabel = "Webhook target",
        fieldName = "url",
        provider = "webhook",
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = requestTimeoutMs,
        writeTimeoutMs = requestTimeoutMs,
    ) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = connectTimeoutMs
            requestTimeoutMillis = requestTimeoutMs
        }
    }

/**
 * Asynchronous non-blocking outbound webhook dispatcher with bounded queue, concurrency cap,
 * HMAC-SHA256 payload signing, SSRF host resolution validation, exponential backoff retries,
 * and persistent delivery logging.
 */
class WebhookDispatcher(
    httpClientProvider: (() -> HttpClient)? = null,
    private val deliveryRepository: WebhookDeliveryRepository,
    private val encryptionKey: String?,
    private val appVersion: String,
    private val scope: CoroutineScope,
    private val dnsResolver: DnsResolver = SystemDnsResolver,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val retryDelaysMs: List<Long> = DEFAULT_RETRY_DELAYS_MS,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    maxConcurrentDeliveries: Int = DEFAULT_MAX_CONCURRENT_DELIVERIES,
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
    private val maxRetainedDeliveries: Int = DEFAULT_MAX_RETAINED_DELIVERIES,
    private val httpPoster: WebhookHttpPoster =
        httpClientProvider?.let(::HttpClientWebhookPoster) ?: OkHttpWebhookHttpPoster(),
) : WebhookDeliverySink, WebhookTestDispatcher {
    private data class DispatchJob(
        val target: WebhookTargetRecord,
        val payload: WebhookPayload,
    )

    private data class DecryptedSecrets(
        val signingSecret: String?,
        val authHeaderName: String?,
        val authHeaderValue: String?,
    ) {
        fun allSecrets(): List<String> = listOfNotNull(signingSecret, authHeaderValue)
    }

    private data class AttemptResult(
        val succeeded: Boolean,
        val retryable: Boolean,
        val httpStatus: Int? = null,
        val durationMs: Int? = null,
        val errorMessage: String? = null,
    )

    private val logger = LoggerFactory.getLogger(WebhookDispatcher::class.java)
    private val lock = Any()
    private val semaphore = Semaphore(maxConcurrentDeliveries.coerceAtLeast(1))
    private val queue = Channel<DispatchJob>(capacity = queueCapacity.coerceAtLeast(1))
    private var workerJob: Job? = null

    fun start(): Job =
        synchronized(lock) {
            workerJob?.takeIf { it.isActive }
                ?: scope
                    .launch(CoroutineName("webhook-dispatcher-worker")) {
                        runWorker()
                    }.also { workerJob = it }
        }

    suspend fun stop() {
        val current = synchronized(lock) { workerJob.also { workerJob = null } }
        current?.cancelAndJoin()
    }

    /**
     * Enqueues a webhook delivery without blocking the caller. Returns `false` if the bounded queue is full.
     */
    override fun enqueue(
        target: WebhookTargetRecord,
        payload: WebhookPayload,
    ): Boolean {
        val sent = queue.trySend(DispatchJob(target = target, payload = payload)).isSuccess
        if (!sent) {
            logger.warn(
                "Webhook delivery queue full; dropping event {} {} {}",
                kv("targetId", target.id),
                kv("targetName", target.name),
                kv("event", payload.event),
            )
        }
        return sent
    }

    /**
     * Executes a single synchronous test delivery (no retry delay) and persists the delivery log row.
     */
    override suspend fun dispatchTest(
        target: WebhookTargetRecord,
        payload: WebhookPayload,
    ): Either<MiruError, WebhookDeliveryRecord> =
        either {
            semaphore.withPermit {
                deliverInternal(target = target, payload = payload, maxAttempts = 1)
            }
        }

    /**
     * Executes a single synchronous test delivery for an unsaved webhook draft without persisting
     * a delivery log row.
     */
    override suspend fun dispatchDraftTest(
        url: String,
        targetName: String,
        signingSecret: String?,
        authHeaderName: String?,
        authHeaderValue: String?,
        payload: WebhookPayload,
    ): Either<MiruError, WebhookDeliveryRecord> =
        either {
            semaphore.withPermit {
                val deliveryId = idGenerator()
                val createdAtMs = clock()
                val draftTarget =
                    WebhookTargetRecord(
                        id = "draft",
                        name = targetName,
                        url = url,
                        enabled = true,
                        subscribedEvents = emptyList(),
                        createdAtMs = createdAtMs,
                        updatedAtMs = createdAtMs,
                    )
                val decrypted =
                    DecryptedSecrets(
                        signingSecret = signingSecret,
                        authHeaderName = authHeaderName,
                        authHeaderValue = authHeaderValue,
                    )
                val bodyString = MiruJson.encodeToString(payload)
                val signatureHeader =
                    signingSecret?.let { WebhookUrlSafety.signPayload(it, bodyString.toByteArray(Charsets.UTF_8)) }
                val result =
                    executeSingleAttempt(
                        target = draftTarget,
                        deliveryId = deliveryId,
                        eventType = payload.event,
                        bodyString = bodyString,
                        signatureHeader = signatureHeader,
                        decrypted = decrypted,
                    )
                buildDeliveryRecord(
                    deliveryId = deliveryId,
                    target = draftTarget,
                    payload = payload,
                    status = if (result.succeeded) WebhookDeliveryStatus.DELIVERED else WebhookDeliveryStatus.FAILED,
                    attemptCount = 1,
                    httpStatus = result.httpStatus,
                    durationMs = result.durationMs,
                    errorMessage = if (result.succeeded) null else result.errorMessage,
                    createdAtMs = createdAtMs,
                    completedAtMs = clock(),
                )
            }
        }

    private suspend fun runWorker() {
        supervisorScope {
            while (true) {
                // A slot before a job, so that jobs wait in the bounded queue and not in coroutines
                semaphore.acquire()
                val job =
                    try {
                        queue.receive()
                    } catch (t: Throwable) {
                        semaphore.release()
                        throw t
                    }
                launch(CoroutineName("webhook-delivery")) { deliverLogged(job) }
                    .invokeOnCompletion { semaphore.release() }
            }
        }
    }

    private suspend fun deliverLogged(job: DispatchJob) {
        try {
            deliverInternal(
                target = job.target,
                payload = job.payload,
                maxAttempts = retryDelaysMs.size + 1,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(
                "Unexpected webhook delivery failure {} {} {}",
                kv("targetId", job.target.id),
                kv("event", job.payload.event),
                kv("reason", WebhookUrlSafety.sanitizeErrorMessage(e.message)),
            )
        }
    }

    internal suspend fun deliverInternal(
        target: WebhookTargetRecord,
        payload: WebhookPayload,
        maxAttempts: Int = retryDelaysMs.size + 1,
    ): WebhookDeliveryRecord {
        val deliveryId = idGenerator()
        val createdAtMs = clock()
        val effectiveMaxAttempts = maxAttempts.coerceAtLeast(1)

        val decrypted =
            decryptTargetSecrets(target).fold(
                ifLeft = { error ->
                    val failed =
                        buildDeliveryRecord(
                            deliveryId = deliveryId,
                            target = target,
                            payload = payload,
                            status = WebhookDeliveryStatus.FAILED,
                            attemptCount = 1,
                            httpStatus = null,
                            durationMs = 0,
                            errorMessage = WebhookUrlSafety.sanitizeErrorMessage(error.message),
                            createdAtMs = createdAtMs,
                            completedAtMs = clock(),
                        )
                    persistFinalDelivery(failed, alreadyInserted = false)
                    return failed
                },
                ifRight = { it },
            )

        val bodyString = MiruJson.encodeToString(payload)
        val signatureHeader = decrypted.signingSecret?.let { WebhookUrlSafety.signPayload(it, bodyString.toByteArray(Charsets.UTF_8)) }

        var inserted = false
        var lastResult = AttemptResult(succeeded = false, retryable = false, errorMessage = "No attempts executed")

        for (attempt in 1..effectiveMaxAttempts) {
            if (attempt > 1) {
                val backoffMs = retryDelaysMs.getOrElse(attempt - 2) { retryDelaysMs.lastOrNull() ?: 0L }
                if (backoffMs > 0L) delayFn(backoffMs)
            }

            lastResult =
                executeSingleAttempt(
                    target = target,
                    deliveryId = deliveryId,
                    eventType = payload.event,
                    bodyString = bodyString,
                    signatureHeader = signatureHeader,
                    decrypted = decrypted,
                )

            if (lastResult.succeeded) {
                val delivered =
                    buildDeliveryRecord(
                        deliveryId = deliveryId,
                        target = target,
                        payload = payload,
                        status = WebhookDeliveryStatus.DELIVERED,
                        attemptCount = attempt,
                        httpStatus = lastResult.httpStatus,
                        durationMs = lastResult.durationMs,
                        errorMessage = null,
                        createdAtMs = createdAtMs,
                        completedAtMs = clock(),
                    )
                persistFinalDelivery(delivered, alreadyInserted = inserted)
                return delivered
            }

            if (lastResult.retryable && attempt < effectiveMaxAttempts) {
                val retrying =
                    buildDeliveryRecord(
                        deliveryId = deliveryId,
                        target = target,
                        payload = payload,
                        status = WebhookDeliveryStatus.RETRYING,
                        attemptCount = attempt,
                        httpStatus = lastResult.httpStatus,
                        durationMs = lastResult.durationMs,
                        errorMessage = lastResult.errorMessage,
                        createdAtMs = createdAtMs,
                        completedAtMs = null,
                    )
                persistRetryingDelivery(retrying, alreadyInserted = inserted)
                inserted = true
            } else {
                val failed =
                    buildDeliveryRecord(
                        deliveryId = deliveryId,
                        target = target,
                        payload = payload,
                        status = WebhookDeliveryStatus.FAILED,
                        attemptCount = attempt,
                        httpStatus = lastResult.httpStatus,
                        durationMs = lastResult.durationMs,
                        errorMessage = lastResult.errorMessage,
                        createdAtMs = createdAtMs,
                        completedAtMs = clock(),
                    )
                persistFinalDelivery(failed, alreadyInserted = inserted)
                return failed
            }
        }

        val fallback =
            buildDeliveryRecord(
                deliveryId = deliveryId,
                target = target,
                payload = payload,
                status = WebhookDeliveryStatus.FAILED,
                attemptCount = effectiveMaxAttempts,
                httpStatus = lastResult.httpStatus,
                durationMs = lastResult.durationMs,
                errorMessage = lastResult.errorMessage,
                createdAtMs = createdAtMs,
                completedAtMs = clock(),
            )
        persistFinalDelivery(fallback, alreadyInserted = inserted)
        return fallback
    }

    private fun buildDeliveryRecord(
        deliveryId: String,
        target: WebhookTargetRecord,
        payload: WebhookPayload,
        status: WebhookDeliveryStatus,
        attemptCount: Int,
        httpStatus: Int?,
        durationMs: Int?,
        errorMessage: String?,
        createdAtMs: Long,
        completedAtMs: Long?,
    ): WebhookDeliveryRecord =
        WebhookDeliveryRecord(
            id = deliveryId,
            targetId = target.id,
            targetName = target.name,
            eventId = payload.eventId,
            eventType = payload.event,
            status = status,
            attemptCount = attemptCount,
            httpStatus = httpStatus,
            durationMs = durationMs,
            errorMessage = errorMessage,
            createdAtMs = createdAtMs,
            completedAtMs = completedAtMs,
        )

    private suspend fun persistRetryingDelivery(
        record: WebhookDeliveryRecord,
        alreadyInserted: Boolean,
    ) {
        withBackgroundWritePriority {
            val result = if (alreadyInserted) deliveryRepository.update(record) else deliveryRepository.insert(record)
            result.onLeft { err ->
                logger.debug("Failed saving retrying webhook delivery {}: {}", record.id, err.message)
            }
        }
    }

    private suspend fun executeSingleAttempt(
        target: WebhookTargetRecord,
        deliveryId: String,
        eventType: String,
        bodyString: String,
        signatureHeader: String?,
        decrypted: DecryptedSecrets,
    ): AttemptResult {
        val startedMs = clock()
        val secrets = decrypted.allSecrets()

        val validUrl =
            WebhookUrlSafety.validateUrl(target.url).fold(
                ifLeft = { err ->
                    return AttemptResult(
                        succeeded = false,
                        retryable = false,
                        durationMs = elapsedMs(startedMs),
                        errorMessage = WebhookUrlSafety.sanitizeErrorMessage(err.message, secrets),
                    )
                },
                ifRight = { it },
            )
        val uri = URI(validUrl)

        val host = uri.host.orEmpty()
        val resolvedAddresses =
            WebhookUrlSafety.resolveAndValidateHost(host, dnsResolver).fold(
                ifLeft = { err ->
                    val retryable = err is MiruError.UpstreamUnavailable
                    return AttemptResult(
                        succeeded = false,
                        retryable = retryable,
                        durationMs = elapsedMs(startedMs),
                        errorMessage = WebhookUrlSafety.sanitizeErrorMessage(err.message, secrets),
                    )
                },
                ifRight = { it },
            )

        val requestHeaders =
            buildMap {
                put(HttpHeaders.UserAgent, "Miru/$appVersion")
                put(HEADER_EVENT, eventType)
                put(HEADER_DELIVERY, deliveryId)
                if (signatureHeader != null) {
                    put(HEADER_SIGNATURE, signatureHeader)
                }
                if (!decrypted.authHeaderName.isNullOrBlank() && !decrypted.authHeaderValue.isNullOrBlank()) {
                    put(decrypted.authHeaderName, decrypted.authHeaderValue)
                }
            }

        return try {
            val response =
                httpPoster.post(
                    request =
                        WebhookHttpRequest(
                            url = validUrl,
                            body = bodyString,
                            headers = requestHeaders,
                            maxErrorSnippetBytes = MAX_RESPONSE_SNIPPET_BYTES,
                        ),
                    pinnedAddresses = resolvedAddresses,
                )

            val statusCode = response.statusCode
            val durationMs = elapsedMs(startedMs)

            if (statusCode in HTTP_OK_MIN..HTTP_OK_MAX) {
                AttemptResult(
                    succeeded = true,
                    retryable = false,
                    httpStatus = statusCode,
                    durationMs = durationMs,
                )
            } else {
                val bodySnippet = response.bodySnippet
                val baseMsg =
                    when {
                        statusCode in HTTP_REDIRECT_MIN..HTTP_REDIRECT_MAX ->
                            "Webhook endpoint returned HTTP $statusCode (redirects are disabled)"

                        bodySnippet.isNotEmpty() ->
                            "HTTP $statusCode: $bodySnippet"

                        else ->
                            "Webhook endpoint returned HTTP $statusCode"
                    }
                AttemptResult(
                    succeeded = false,
                    retryable = isRetryableStatus(statusCode),
                    httpStatus = statusCode,
                    durationMs = durationMs,
                    errorMessage = WebhookUrlSafety.sanitizeErrorMessage(baseMsg, secrets),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName ?: "Network error"
            AttemptResult(
                succeeded = false,
                retryable = true,
                httpStatus = null,
                durationMs = elapsedMs(startedMs),
                errorMessage = WebhookUrlSafety.sanitizeErrorMessage(message, secrets),
            )
        }
    }

    private fun decryptTargetSecrets(target: WebhookTargetRecord): Either<MiruError, DecryptedSecrets> =
        either {
            val signingSecret =
                target.encryptedSigningSecret?.let { encrypted ->
                    CredentialCrypto
                        .decrypt(
                            encrypted = encrypted,
                            encryptionKey = encryptionKey,
                            purpose = CredentialPurpose.WEBHOOK_SIGNING_SECRET,
                            recordId = target.id,
                        ).bind()
                }
            val authHeaderValue =
                target.encryptedAuthHeaderValue?.let { encrypted ->
                    CredentialCrypto
                        .decrypt(
                            encrypted = encrypted,
                            encryptionKey = encryptionKey,
                            purpose = CredentialPurpose.WEBHOOK_AUTH_HEADER,
                            recordId = target.id,
                        ).bind()
                }
            DecryptedSecrets(
                signingSecret = signingSecret,
                authHeaderName = target.authHeaderName,
                authHeaderValue = authHeaderValue,
            )
        }

    private suspend fun persistFinalDelivery(
        record: WebhookDeliveryRecord,
        alreadyInserted: Boolean,
    ) {
        withBackgroundWritePriority {
            deliveryRepository
                .recordFinalDelivery(
                    record = record,
                    alreadyInserted = alreadyInserted,
                    maxRetainedRows = maxRetainedDeliveries,
                ).onLeft { err ->
                    logger.warn(
                        "Failed persisting webhook delivery {} {} {}",
                        kv("deliveryId", record.id),
                        kv("targetId", record.targetId),
                        kv("reason", err.message),
                    )
                }
        }
    }

    private fun elapsedMs(startedMs: Long): Int =
        (clock() - startedMs).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    private fun isRetryableStatus(statusCode: Int): Boolean =
        statusCode == HTTP_REQUEST_TIMEOUT ||
            statusCode == HTTP_TOO_MANY_REQUESTS ||
            statusCode in HTTP_SERVER_ERROR_MIN..HTTP_SERVER_ERROR_MAX

    companion object {
        val DEFAULT_RETRY_DELAYS_MS: List<Long> = listOf(2_000L, 6_000L)
        const val DEFAULT_MAX_CONCURRENT_DELIVERIES = 4
        const val DEFAULT_QUEUE_CAPACITY = 128
        const val DEFAULT_MAX_RETAINED_DELIVERIES = 1_000
    }
}
