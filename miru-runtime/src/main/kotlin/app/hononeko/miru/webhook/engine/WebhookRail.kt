package app.hononeko.miru.webhook.engine

import app.hononeko.miru.adapter.ServerSummary
import app.hononeko.miru.domain.logging.kv
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.repository.WebhookTargetRepository
import app.hononeko.miru.identity.ViewerIdentityResolver
import app.hononeko.miru.identity.ViewerIdentityResolver.withShownName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.UUID
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import app.hononeko.miru.webhook.WebhookEventFilter
import app.hononeko.miru.webhook.WebhookPayload
import app.hononeko.miru.webhook.WebhookServerPayload
import app.hononeko.miru.webhook.WebhookUserPayload
import app.hononeko.miru.webhook.eventFilterFor
import app.hononeko.miru.webhook.toWebhookServerPayload
import app.hononeko.miru.webhook.toWebhookUserPayload

data class OutboundWebhookMatch(
    val target: WebhookTargetRecord,
    val payload: WebhookPayload,
)

/** Loads currently enabled outbound webhook targets for [WebhookRail]. */
fun interface WebhookTargetProvider {
    suspend fun enabledTargets(): List<WebhookTargetRecord>
}

/** Lazily enriches matched webhook events with server and viewer context. */
interface WebhookContextResolver {
    suspend fun resolveServer(serverId: String?): WebhookServerPayload?

    suspend fun resolveUser(userId: String): WebhookUserPayload?

    companion object {
        val Empty: WebhookContextResolver =
            object : WebhookContextResolver {
                override suspend fun resolveServer(serverId: String?): WebhookServerPayload? =
                    serverId?.let { WebhookServerPayload(id = it) }

                override suspend fun resolveUser(userId: String): WebhookUserPayload? = null
            }
    }
}

/** Non-blocking sink that receives matched outbound payloads for HTTP delivery. */
fun interface WebhookDeliverySink {
    fun enqueue(
        target: WebhookTargetRecord,
        payload: WebhookPayload,
    ): Boolean
}

/** [WebhookTargetProvider] backed by [WebhookTargetRepository] (typically [CachingWebhookTargetRepository]). */
class RepositoryWebhookTargetProvider(
    private val targetRepository: WebhookTargetRepository,
) : WebhookTargetProvider {
    private val logger = LoggerFactory.getLogger(RepositoryWebhookTargetProvider::class.java)

    override suspend fun enabledTargets(): List<WebhookTargetRecord> =
        targetRepository.findEnabled().fold(
            ifLeft = { error ->
                logger.warn("Failed loading enabled webhook targets: {}", error.message)
                emptyList()
            },
            ifRight = { it },
        )
}

/**
 * Production [WebhookContextResolver] that maps media server summaries and resolves viewers by
 * their unified Miru display name (account display name → admin alias → media server name).
 */
class DefaultWebhookContextResolver(
    private val userRepository: UserRepository,
    private val authAccountRepository: AuthAccountRepository? = null,
    private val serverSummaryById: suspend (String) -> ServerSummary? = { null },
    private val defaultServerSummary: suspend () -> ServerSummary? = { null },
) : WebhookContextResolver {
    override suspend fun resolveServer(serverId: String?): WebhookServerPayload? {
        if (serverId == null) {
            return defaultServerSummary()?.toWebhookServerPayload()
        }
        val resolved = serverSummaryById(serverId)
        if (resolved != null && resolved.id == serverId) {
            return resolved.toWebhookServerPayload()
        }
        val current = defaultServerSummary()
        return if (current != null && current.id == serverId) {
            current.toWebhookServerPayload()
        } else {
            WebhookServerPayload(
                id = serverId,
                name = null,
                externalUrl = null,
            )
        }
    }

    override suspend fun resolveUser(userId: String): WebhookUserPayload? =
        ViewerIdentityResolver
            .resolveMediaUserIdentities(userRepository, authAccountRepository, listOf(userId))
            .getOrNull()
            ?.get(userId)
            ?.let { identity -> identity.user?.withShownName(identity.displayName)?.toWebhookUserPayload() }
}

/**
 * Dedicated outbound webhook rail.
 *
 * Accepts typed [WebhookEvent]s via [emit] on a bounded FIFO channel, matches subscribed enabled targets,
 * enforces per-target cooldowns and watermarks (via [WebhookWatermarkTracker]), lazily resolves server/user
 * context only when at least one target matches, builds v1 [WebhookPayload]s, and enqueues them onto
 * [deliverySink].
 *
 * Tests can invoke [process] directly for deterministic, synchronous evaluation without background workers.
 */
class WebhookRail(
    private val targetProvider: WebhookTargetProvider,
    private val contextResolver: WebhookContextResolver,
    private val deliverySink: WebhookDeliverySink,
    private val scope: CoroutineScope,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val cooldownTracker: WebhookCooldownTracker = WebhookCooldownTracker(),
    private val watermarkTracker: WebhookWatermarkTracker = WebhookWatermarkTracker(),
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
) : WebhookEmitter {
    private sealed interface RailCommand {
        data class Emit(
            val event: WebhookEvent,
        ) : RailCommand

        data class SyncConcurrency(
            val userId: String,
            val streamCount: Int,
            val isStop: Boolean,
        ) : RailCommand

        data class SyncBandwidth(
            val serverId: String,
            val wanBandwidthKbps: Int,
            val totalBandwidthKbps: Int,
        ) : RailCommand
    }

    private data class PendingMatch(
        val target: WebhookTargetRecord,
        val details: JsonObject,
    )

    private val logger = LoggerFactory.getLogger(WebhookRail::class.java)
    private val lifecycleLock = Any()
    private val evalMutex = Mutex()
    private val channel = Channel<RailCommand>(capacity = queueCapacity.coerceAtLeast(1))
    private var workerJob: Job? = null

    fun start(): Job =
        synchronized(lifecycleLock) {
            workerJob?.takeIf { it.isActive }
                ?: scope.launch(CoroutineName("webhook-rail")) { runWorker() }.also { workerJob = it }
        }

    suspend fun stop() {
        val current = synchronized(lifecycleLock) { workerJob.also { workerJob = null } }
        current?.cancelAndJoin()
    }

    override fun emit(event: WebhookEvent): Boolean {
        val accepted = channel.trySend(RailCommand.Emit(event)).isSuccess
        if (!accepted) {
            logger.warn(
                "Webhook rail queue full; dropping event {} {}",
                kv("event", event.eventType.eventKey),
                kv("scope", event.cooldownScope),
            )
        }
        return accepted
    }

    /**
     * Enqueues a concurrency watermark update onto the same FIFO channel as [emit] so stream-count
     * drops and stop events stay strictly ordered with [WebhookEvent.StreamConcurrentLimit] checks.
     */
    internal fun syncConcurrentStreams(
        userId: String,
        streamCount: Int,
        isStop: Boolean,
    ): Boolean = channel.trySend(RailCommand.SyncConcurrency(userId = userId, streamCount = streamCount, isStop = isStop)).isSuccess

    /** Enqueues a bandwidth drop/update onto the FIFO channel to re-arm elevated bandwidth alerts once usage drops below threshold. */
    internal fun syncBandwidth(
        serverId: String,
        wanBandwidthKbps: Int,
        totalBandwidthKbps: Int,
    ): Boolean =
        channel
            .trySend(
                RailCommand.SyncBandwidth(
                    serverId = serverId,
                    wanBandwidthKbps = wanBandwidthKbps,
                    totalBandwidthKbps = totalBandwidthKbps,
                ),
            ).isSuccess

    /** Returns currently enabled outbound webhook targets (typically served from an in-memory cache). */
    internal suspend fun enabledTargets(): List<WebhookTargetRecord> = targetProvider.enabledTargets()

    /** Synchronously evaluates a single [event], enqueues matched deliveries, and returns all matches. */
    suspend fun process(event: WebhookEvent): List<OutboundWebhookMatch> {
        val targets = targetProvider.enabledTargets()
        val matched = evalMutex.withLock { matchTargetsLocked(event, targets) }
        if (matched.isEmpty()) return emptyList()

        // Lazy enrichment: resolve server & viewer context once only when at least one target matched.
        val server =
            if (event.serverId != null || event.resolvesDefaultServer) {
                contextResolver.resolveServer(event.serverId)
            } else {
                null
            }
        val user = event.userId?.let { contextResolver.resolveUser(it) }
        val timestampIso = Instant.ofEpochMilli(event.timestampMs).toString()

        val outbound =
            matched.map { (target, details) ->
                OutboundWebhookMatch(
                    target = target,
                    payload =
                        WebhookPayload(
                            event = event.eventType.eventKey,
                            eventId = idGenerator(),
                            timestamp = timestampIso,
                            server = server,
                            user = user,
                            session = event.session,
                            details = details,
                        ),
                )
            }
        for (match in outbound) {
            deliverySink.enqueue(match.target, match.payload)
        }
        return outbound
    }

    /** Synchronous counterpart of [syncConcurrentStreams] for deterministic tests and rail worker execution. */
    suspend fun syncConcurrentStreamsNow(
        userId: String,
        streamCount: Int,
        isStop: Boolean,
    ) {
        evalMutex.withLock {
            watermarkTracker.syncConcurrentStreams(userId = userId, streamCount = streamCount, isStop = isStop)
        }
    }

    /** Synchronous counterpart of [syncBandwidth] for deterministic tests and rail worker execution. */
    suspend fun syncBandwidthNow(
        serverId: String,
        wanBandwidthKbps: Int,
        totalBandwidthKbps: Int,
    ) {
        evalMutex.withLock {
            watermarkTracker.syncBandwidth(
                serverId = serverId,
                wanBandwidthKbps = wanBandwidthKbps,
                totalBandwidthKbps = totalBandwidthKbps,
            )
        }
    }

    private suspend fun runWorker() {
        for (command in channel) {
            try {
                when (command) {
                    is RailCommand.Emit -> process(command.event)
                    is RailCommand.SyncConcurrency ->
                        syncConcurrentStreamsNow(
                            userId = command.userId,
                            streamCount = command.streamCount,
                            isStop = command.isStop,
                        )

                    is RailCommand.SyncBandwidth ->
                        syncBandwidthNow(
                            serverId = command.serverId,
                            wanBandwidthKbps = command.wanBandwidthKbps,
                            totalBandwidthKbps = command.totalBandwidthKbps,
                        )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Webhook rail command failed: {}", e.message)
            }
        }
    }

    private fun matchTargetsLocked(
        event: WebhookEvent,
        targets: List<WebhookTargetRecord>,
    ): List<PendingMatch> {
        val subscribed =
            targets.filter { target ->
                target.enabled &&
                    event.eventType in target.subscribedEvents &&
                    target.matchesServer(event.serverId)
            }
        if (subscribed.isEmpty()) return emptyList()

        return when (event) {
            is WebhookEvent.StreamConcurrentLimit -> matchConcurrentLimitLocked(event, subscribed)
            is WebhookEvent.BandwidthThreshold -> matchBandwidthThresholdLocked(event, subscribed)
            else -> {
                val matches = mutableListOf<PendingMatch>()
                for (target in subscribed) {
                    val details = event.detailsFor(target) ?: continue
                    val acquired =
                        cooldownTracker.tryAcquire(
                            targetId = target.id,
                            eventKey = event.eventType.eventKey,
                            scopeKey = event.cooldownScope,
                            cooldownSeconds = target.cooldownSeconds,
                            nowMs = event.timestampMs,
                        )
                    if (acquired) {
                        matches += PendingMatch(target = target, details = details)
                    }
                }
                matches
            }
        }
    }

    private fun matchBandwidthThresholdLocked(
        event: WebhookEvent.BandwidthThreshold,
        subscribed: List<WebhookTargetRecord>,
    ): List<PendingMatch> {
        val matches = mutableListOf<PendingMatch>()
        for (target in subscribed) {
            val filter = target.eventFilterFor<WebhookEventFilter.Bandwidth>(event.eventType) ?: continue
            val allowed =
                watermarkTracker.shouldAlertBandwidth(
                    targetId = target.id,
                    serverId = event.serverId,
                    filter = filter,
                    wanBandwidthKbps = event.wanBandwidthKbps,
                    totalBandwidthKbps = event.totalBandwidthKbps,
                )
            if (!allowed) continue
            val details = event.detailsFor(target) ?: continue
            val acquired =
                cooldownTracker.tryAcquire(
                    targetId = target.id,
                    eventKey = event.eventType.eventKey,
                    scopeKey = event.cooldownScope,
                    cooldownSeconds = target.cooldownSeconds,
                    nowMs = event.timestampMs,
                )
            if (!acquired) continue

            watermarkTracker.recordBandwidthAlert(target.id, event.serverId, filter)
            matches += PendingMatch(target = target, details = details)
        }
        return matches
    }

    private fun matchConcurrentLimitLocked(
        event: WebhookEvent.StreamConcurrentLimit,
        subscribed: List<WebhookTargetRecord>,
    ): List<PendingMatch> {
        val matches = mutableListOf<PendingMatch>()
        for (target in subscribed) {
            val filter = target.eventFilterFor<WebhookEventFilter.ConcurrentStream>(event.eventType) ?: continue
            val allowed =
                watermarkTracker.shouldAlertConcurrentLimit(
                    targetId = target.id,
                    userId = event.userId,
                    filter = filter,
                    activeStreamCount = event.activeStreamCount,
                    trackedStreamCount = event.trackedStreamCount,
                )
            if (!allowed) continue
            val details = event.detailsFor(target) ?: continue
            val acquired =
                cooldownTracker.tryAcquire(
                    targetId = target.id,
                    eventKey = event.eventType.eventKey,
                    scopeKey = event.cooldownScope,
                    cooldownSeconds = target.cooldownSeconds,
                    nowMs = event.timestampMs,
                )
            if (!acquired) continue

            watermarkTracker.recordConcurrentLimitAlert(target.id, event.userId, event.activeStreamCount, filter)
            matches += PendingMatch(target = target, details = details)
        }
        return matches
    }

    companion object {
        const val DEFAULT_QUEUE_CAPACITY = 256
    }
}
