package app.hononeko.miru.notification.engine

import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.service.ResolvedWebPushTarget
import app.hononeko.miru.service.WebPushDeliveryBundle
import app.hononeko.miru.service.WebPushService
import arrow.core.Either
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationBus
import app.hononeko.miru.notification.UserNotificationSeverity
import app.hononeko.miru.notification.WebPushUrlSafety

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
            if (!webPushService.isAvailable) return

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
    ) {
        val pinnedAddresses =
            WebPushUrlSafety.resolveAndValidateEndpoint(target.endpoint, dnsResolver = dnsResolver).fold(
                ifLeft = { err ->
                    logger.warn("Skipping Web Push delivery for subscription '{}': {}", target.subscriptionId, err.message)
                    webPushService.recordDeliveryFailure(target.subscriptionId)
                    return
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
                        return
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
                        return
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

        response.fold(
            ifLeft = { err ->
                logger.debug("Web Push delivery failed for subscription '{}': {}", target.subscriptionId, err.message)
                webPushService.recordDeliveryFailure(target.subscriptionId)
            },
            ifRight = { res ->
                if (res == null) {
                    logger.debug("Web Push delivery timed out for subscription '{}'", target.subscriptionId)
                    webPushService.recordDeliveryFailure(target.subscriptionId)
                    return
                }
                when (res.statusCode) {
                    in HTTP_OK_MIN..HTTP_OK_MAX -> webPushService.recordDeliverySuccess(target.subscriptionId)
                    HTTP_NOT_FOUND, HTTP_GONE -> {
                        logger.info(
                            "Pruning expired Web Push subscription '{}' (HTTP {})",
                            target.subscriptionId,
                            res.statusCode,
                        )
                        webPushService.pruneGoneSubscription(target.subscriptionId)
                    }
                    else -> {
                        logger.debug(
                            "Web Push relay rejected subscription '{}' with HTTP {}",
                            target.subscriptionId,
                            res.statusCode,
                        )
                        webPushService.recordDeliveryFailure(target.subscriptionId)
                    }
                }
            },
        )
    }
}
