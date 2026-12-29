package app.hononeko.miru.notification.engine

import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.TokenCrypto
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationBus
import app.hononeko.miru.notification.UserNotificationSeverity
import app.hononeko.miru.notification.WebPushUrlSafety
import app.hononeko.miru.notification.interactiveAccountIdOrNull
import app.hononeko.miru.service.ResolvedWebPushTarget
import app.hononeko.miru.service.WebPushDeliveryBundle
import app.hononeko.miru.service.WebPushService
import app.hononeko.miru.service.toConflictMessage
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.net.URI
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = LoggerFactory.getLogger(WebPushDispatcher::class.java)
private const val DEFAULT_QUEUE_CAPACITY = 128
private const val DEFAULT_MAX_CONCURRENCY = 4
private const val DEFAULT_TTL_SECONDS = 120
private const val HTTP_OK_MIN = 200
private const val HTTP_OK_MAX = 299
private const val HTTP_NOT_FOUND = 404
private const val HTTP_GONE = 410
private val DEFAULT_STOP_TIMEOUT: Duration = 3.seconds
private val DEFAULT_DELIVERY_TIMEOUT: Duration = 15.seconds

data class WebPushHttpRequest(
    val endpointUrl: String,
    val encryptedBody: ByteArray,
    val authorizationHeader: String,
    val ttlSeconds: Int = DEFAULT_TTL_SECONDS,
    val urgency: String = "normal",
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WebPushHttpRequest) return false
        return endpointUrl == other.endpointUrl &&
            encryptedBody.contentEquals(other.encryptedBody) &&
            authorizationHeader == other.authorizationHeader &&
            ttlSeconds == other.ttlSeconds &&
            urgency == other.urgency
    }

    override fun hashCode(): Int {
        var result = endpointUrl.hashCode()
        result = 31 * result + encryptedBody.contentHashCode()
        result = 31 * result + authorizationHeader.hashCode()
        result = 31 * result + ttlSeconds
        result = 31 * result + urgency.hashCode()
        return result
    }

    override fun toString(): String =
        "WebPushHttpRequest(endpointUrl=***, bodyBytes=${encryptedBody.size}, ttlSeconds=$ttlSeconds, urgency=$urgency)"
}

data class WebPushHttpResponse(
    val statusCode: Int,
    val errorBodySnippet: String? = null,
)

data class WebPushTestDeliveryResult(
    val attempted: Int,
    val delivered: Int,
    val failed: Int,
    val pruned: Int,
    val lastError: String? = null,
)

private enum class DeliveryOutcomeKind {
    DELIVERED,
    PRUNED,
    FAILED,
}

private data class TargetDeliveryOutcome(
    val kind: DeliveryOutcomeKind,
    val errorDetail: String? = null,
)

fun interface WebPushPoster {
    suspend fun post(
        request: WebPushHttpRequest,
        pinnedAddresses: List<InetAddress>,
    ): WebPushHttpResponse
}

@Serializable
internal data class WebPushPayload(
    val id: String,
    val kind: String,
    val severity: String,
    val title: String,
    val detail: String? = null,
    val actionHref: String? = null,
    val createdAtMs: Long,
    val forceVisible: Boolean = false,
)

/**
 * Leader-managed asynchronous background worker that fans out [UserNotificationBus] events to
 * subscribed Web Push devices without blocking domain operations or SSE delivery.
 */
class WebPushDispatcher(
    private val notificationBus: UserNotificationBus,
    private val webPushService: WebPushService,
    private val poster: WebPushPoster,
    private val scope: CoroutineScope,
    private val dnsResolver: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    private val clock: () -> Long = System::currentTimeMillis,
    private val queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
    private val maxConcurrency: Int = DEFAULT_MAX_CONCURRENCY,
    private val stopTimeout: Duration = DEFAULT_STOP_TIMEOUT,
    private val deliveryTimeout: Duration = DEFAULT_DELIVERY_TIMEOUT,
) : RealtimeLifecycle {
    private val lifecycleLock = Any()
    private var collectorJob: Job? = null
    private var workerJob: Job? = null
    private var queue: Channel<UserNotification>? = null

    override fun start() {
        synchronized(lifecycleLock) {
            if (collectorJob?.isActive == true || workerJob?.isActive == true) return
            if (!webPushService.isEnvironmentAvailable) return

            val channel = Channel<UserNotification>(capacity = queueCapacity, onBufferOverflow = BufferOverflow.DROP_OLDEST)
            queue = channel
            collectorJob =
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    notificationBus.events.collect { notification ->
                        if (notification.deliversToBrowserPush) {
                            channel.trySend(notification)
                        }
                    }
                }
            workerJob =
                scope.launch {
                    // Provision VAPID keys proactively on leader startup so follower GET reads stay read-only.
                    webPushService.ensureVapidProvisioned().onLeft { err ->
                        logger.warn("Failed to provision Web Push VAPID keys on startup: {}", err.message)
                    }
                    val workerCount = maxConcurrency.coerceAtLeast(1)
                    val semaphore = Semaphore(workerCount)
                    coroutineScope {
                        repeat(workerCount) {
                            launch {
                                for (notification in channel) {
                                    dispatchNotification(notification, semaphore)
                                }
                            }
                        }
                    }
                }
        }
    }

    override suspend fun stop() {
        val (collector, worker, ch) =
            synchronized(lifecycleLock) {
                Triple(collectorJob, workerJob, queue).also {
                    collectorJob = null
                    workerJob = null
                    queue = null
                }
            }
        collector?.cancel()
        ch?.close()
        worker?.cancel()
        withTimeoutOrNull(stopTimeout) {
            collector?.join()
            worker?.join()
        }
    }

    /**
     * Synchronously sends a real encrypted VAPID test push to the caller's subscribed browser
     * endpoint (when [endpoint] is provided) or all active subscriptions for the account.
     */
    suspend fun sendTestPush(
        principal: MiruPrincipal,
        endpoint: String? = null,
    ): Either<MiruError, WebPushTestDeliveryResult> =
        either {
            val disabledReason = webPushService.disabledReason()
            ensure(disabledReason == null) {
                MiruError.Conflict(disabledReason.toConflictMessage())
            }
            val accountId =
                principal.interactiveAccountIdOrNull()
                    ?: raise(MiruError.Forbidden("Web Push test notifications are only available to interactive user sessions"))

            val bundle =
                webPushService.resolveDeliveryBundle(accountId).bind()
                    ?: raise(MiruError.NotFound("WebPushSubscription", accountId))

            val trimmedEndpoint = endpoint?.trim()?.takeIf { it.isNotEmpty() }
            val targets =
                if (trimmedEndpoint != null) {
                    val requestedHash = TokenCrypto.sha256Hex(trimmedEndpoint)
                    bundle.targets.filter { it.endpointHash == requestedHash }.ifEmpty {
                        raise(MiruError.NotFound("WebPushSubscription", "current-device"))
                    }
                } else {
                    bundle.targets
                }

            val nowMs = clock()
            val payloadBytes =
                MiruJson
                    .encodeToString(
                        WebPushPayload(
                            id = "miru-test-$nowMs",
                            kind = "web_push_test",
                            severity = UserNotificationSeverity.INFO.wireValue,
                            title = "Miru Web Push active",
                            detail = "Background notifications will arrive here even when Miru is closed.",
                            actionHref = "/settings#notifications",
                            createdAtMs = nowMs,
                            forceVisible = true,
                        ),
                    ).toByteArray(Charsets.UTF_8)

            val semaphore = Semaphore(maxConcurrency.coerceAtLeast(1))
            val outcomes =
                coroutineScope {
                    targets
                        .map { target ->
                            async {
                                semaphore.withPermit {
                                    deliverToTarget(bundle, target, payloadBytes, urgency = "high")
                                }
                            }
                        }.awaitAll()
                }

            WebPushTestDeliveryResult(
                attempted = outcomes.size,
                delivered = outcomes.count { it.kind == DeliveryOutcomeKind.DELIVERED },
                failed = outcomes.count { it.kind == DeliveryOutcomeKind.FAILED },
                pruned = outcomes.count { it.kind == DeliveryOutcomeKind.PRUNED },
                lastError = outcomes.firstNotNullOfOrNull { it.errorDetail },
            )
        }

    internal suspend fun dispatchNotification(
        notification: UserNotification,
        semaphore: Semaphore = Semaphore(maxConcurrency.coerceAtLeast(1)),
    ) {
        if (!notification.deliversToBrowserPush) return
        val bundle =
            webPushService.resolveDeliveryBundle(notification.targetAccountId).fold(
                ifLeft = { err ->
                    logger.warn("Failed to resolve Web Push targets for account '{}': {}", notification.targetAccountId, err.message)
                    return
                },
                ifRight = { it ?: return },
            )

        val payloadBytes =
            MiruJson
                .encodeToString(
                    WebPushPayload(
                        id = notification.id,
                        kind = notification.kind.wireValue,
                        severity = notification.severity.wireValue,
                        title = notification.title,
                        detail = notification.detail,
                        actionHref = notification.actionHref,
                        createdAtMs = notification.createdAtMs,
                    ),
                ).toByteArray(Charsets.UTF_8)

        val urgency = if (notification.severity == UserNotificationSeverity.ERROR) "high" else "normal"
        coroutineScope {
            for (target in bundle.targets) {
                launch {
                    semaphore.withPermit {
                        deliverToTarget(bundle, target, payloadBytes, urgency)
                    }
                }
            }
        }
    }

    private suspend fun deliverToTarget(
        bundle: WebPushDeliveryBundle,
        target: ResolvedWebPushTarget,
        payloadBytes: ByteArray,
        urgency: String,
    ): TargetDeliveryOutcome {
        val relayHost = endpointHostForLog(target.endpoint)
        val pinnedAddresses =
            WebPushUrlSafety.resolveAndValidateEndpoint(target.endpoint, dnsResolver = dnsResolver).fold(
                ifLeft = { err ->
                    logger.warn(
                        "Skipping Web Push delivery for subscription '{}' (relay={}): {}",
                        target.subscriptionId,
                        relayHost,
                        err.message,
                    )
                    webPushService.recordDeliveryFailure(target.subscriptionId)
                    return TargetDeliveryOutcome(DeliveryOutcomeKind.FAILED, err.message)
                },
                ifRight = { it },
            )

        val encryptedBody =
            WebPushCrypto
                .encryptPayload(
                    plaintext = payloadBytes,
                    subscriberPublicKey = target.publicKey,
                    subscriberAuthSecret = target.authSecret,
                ).fold(
                    ifLeft = { err ->
                        logger.warn("Failed to encrypt Web Push payload for '{}': {}", target.subscriptionId, err.message)
                        return TargetDeliveryOutcome(DeliveryOutcomeKind.FAILED, err.message)
                    },
                    ifRight = { it },
                )

        val authHeader =
            WebPushCrypto
                .buildVapidAuthorizationHeader(
                    endpointUrl = target.endpoint,
                    subject = bundle.subject,
                    publicKeyBase64Url = bundle.vapidPublicKey,
                    privateKey = bundle.vapidPrivateKey,
                    nowMs = clock(),
                ).fold(
                    ifLeft = { err ->
                        logger.warn("Failed to sign VAPID header for '{}': {}", target.subscriptionId, err.message)
                        return TargetDeliveryOutcome(DeliveryOutcomeKind.FAILED, err.message)
                    },
                    ifRight = { it },
                )

        val response =
            Either.catch {
                withTimeoutOrNull(deliveryTimeout) {
                    poster.post(
                        request =
                            WebPushHttpRequest(
                                endpointUrl = target.endpoint,
                                encryptedBody = encryptedBody,
                                authorizationHeader = authHeader,
                                ttlSeconds = DEFAULT_TTL_SECONDS,
                                urgency = urgency,
                            ),
                        pinnedAddresses = pinnedAddresses,
                    )
                }
            }

        return response.fold(
            ifLeft = { err ->
                val reason = sanitizeErrorMessageForLog(err, target.endpoint, relayHost)
                logger.warn(
                    "Web Push delivery failed for subscription '{}' (relay={}): {}",
                    target.subscriptionId,
                    relayHost,
                    reason,
                )
                webPushService.recordDeliveryFailure(target.subscriptionId)
                TargetDeliveryOutcome(DeliveryOutcomeKind.FAILED, "Push relay connection failed ($relayHost)")
            },
            ifRight = { res ->
                if (res == null) {
                    logger.warn(
                        "Web Push delivery timed out after {} for subscription '{}' (relay={})",
                        deliveryTimeout,
                        target.subscriptionId,
                        relayHost,
                    )
                    webPushService.recordDeliveryFailure(target.subscriptionId)
                    return TargetDeliveryOutcome(DeliveryOutcomeKind.FAILED, "Push relay timed out ($relayHost)")
                }
                when (res.statusCode) {
                    in HTTP_OK_MIN..HTTP_OK_MAX -> {
                        webPushService.recordDeliverySuccess(target.subscriptionId)
                        TargetDeliveryOutcome(DeliveryOutcomeKind.DELIVERED)
                    }
                    HTTP_NOT_FOUND, HTTP_GONE -> {
                        logger.info(
                            "Pruning expired Web Push subscription '{}' (relay={}, HTTP {})",
                            target.subscriptionId,
                            relayHost,
                            res.statusCode,
                        )
                        webPushService.pruneGoneSubscription(target.subscriptionId)
                        TargetDeliveryOutcome(
                            DeliveryOutcomeKind.PRUNED,
                            "Subscription expired on push relay (HTTP ${res.statusCode}); re-enable notifications on this device.",
                        )
                    }
                    else -> {
                        val snippetSuffix = res.errorBodySnippet?.let { " ($it)" }.orEmpty()
                        logger.warn(
                            "Web Push relay '{}' rejected subscription '{}' with HTTP {}{}",
                            relayHost,
                            target.subscriptionId,
                            res.statusCode,
                            snippetSuffix,
                        )
                        webPushService.recordDeliveryFailure(target.subscriptionId)
                        TargetDeliveryOutcome(
                            DeliveryOutcomeKind.FAILED,
                            "Push relay rejected delivery (HTTP ${res.statusCode})",
                        )
                    }
                }
            },
        )
    }

    private fun endpointHostForLog(endpointUrl: String): String =
        Either
            .catch { URI(endpointUrl).host }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "unknown"

    private fun sanitizeErrorMessageForLog(
        err: Throwable,
        endpointUrl: String,
        relayHost: String,
    ): String {
        val typeName = err::class.simpleName ?: "IOException"
        val raw = err.message?.takeIf { it.isNotBlank() } ?: return "$typeName: unknown error"
        val redacted =
            raw
                .replace(endpointUrl, "https://$relayHost/***")
                .replace(URL_PATH_LOG_REDACTION_REGEX, "$1/***")
        val singleLine =
            buildString(redacted.length) {
                var lastWasSpace = true
                for (ch in redacted) {
                    if (ch.isISOControl() || ch.isWhitespace()) {
                        if (!lastWasSpace) {
                            append(' ')
                            lastWasSpace = true
                        }
                    } else {
                        append(ch)
                        lastWasSpace = false
                    }
                }
            }.trim()
        return "$typeName: ${singleLine.take(MAX_LOG_ERROR_LENGTH)}"
    }

    private companion object {
        private const val MAX_LOG_ERROR_LENGTH = 200
        private val URL_PATH_LOG_REDACTION_REGEX = Regex("""(https?://[^/\s]+)/\S+""")
    }
}
