package app.hononeko.miru.webhook

import app.hononeko.miru.adapter.ServerSummary
import app.hononeko.miru.logging.kv
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.repository.WebhookTargetRepository
import app.hononeko.miru.service.ViewerIdentityResolver
import app.hononeko.miru.service.ViewerIdentityResolver.withShownName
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
                name = resolved?.name ?: current?.name,
                externalUrl = resolved?.externalUrl ?: current?.externalUrl,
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
 * enforces per-target cooldowns and concurrency watermarks, lazily resolves server/user context only
 * when at least one target matches, builds v1 [WebhookPayload]s, and enqueues them onto [deliverySink].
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

    private data class ConcurrentAlertWatermark(
        val alertedCount: Int,
        val threshold: Int,
    )

    private data class BandwidthAlertWatermark(
        val thresholdMbps: Int,
        val wanOnly: Boolean,
    )

    private data class PendingMatch(
        val target: WebhookTargetRecord,
        val details: JsonObject,
    )

    private val logger = LoggerFactory.getLogger(WebhookRail::class.java)
    private val lifecycleLock = Any()
    private val evalMutex = Mutex()
    private val channel = Channel<RailCommand>(capacity = queueCapacity.coerceAtLeast(1))
    private val concurrentWatermarks = linkedMapOf<Pair<String, String>, ConcurrentAlertWatermark>()
    private val bandwidthWatermarks = linkedMapOf<Pair<String, String>, BandwidthAlertWatermark>()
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
    internal suspend fun syncConcurrentStreamsNow(
        userId: String,
        streamCount: Int,
        isStop: Boolean,
    ) {
        evalMutex.withLock {
            syncConcurrentStreamsLocked(userId = userId, streamCount = streamCount, isStop = isStop)
        }
    }

    /** Synchronous counterpart of [syncBandwidth] for deterministic tests and rail worker execution. */
    internal suspend fun syncBandwidthNow(
        serverId: String,
        wanBandwidthKbps: Int,
        totalBandwidthKbps: Int,
    ) {
        evalMutex.withLock {
            syncBandwidthLocked(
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
            val pairKey = target.id to event.serverId
            val details = event.detailsFor(target)
            if (details == null) {
                bandwidthWatermarks.remove(pairKey)
                continue
            }
            if (pairKey in bandwidthWatermarks) {
                continue
            }
            val acquired =
                cooldownTracker.tryAcquire(
                    targetId = target.id,
                    eventKey = event.eventType.eventKey,
                    scopeKey = event.cooldownScope,
                    cooldownSeconds = target.cooldownSeconds,
                    nowMs = event.timestampMs,
                )
            if (!acquired) continue

            bandwidthWatermarks[pairKey] =
                BandwidthAlertWatermark(
                    thresholdMbps = target.bandwidthThresholdMbps,
                    wanOnly = target.bandwidthWanOnly,
                )
            matches += PendingMatch(target = target, details = details)
        }
        return matches
    }

    private fun syncBandwidthLocked(
        serverId: String,
        wanBandwidthKbps: Int,
        totalBandwidthKbps: Int,
    ) {
        val iterator = bandwidthWatermarks.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key.second != serverId) continue
            val effectiveKbps = if (entry.value.wanOnly) wanBandwidthKbps else totalBandwidthKbps
            if (effectiveKbps <= entry.value.thresholdMbps * KBPS_PER_MBPS) {
                iterator.remove()
            }
        }
    }

    private fun matchConcurrentLimitLocked(
        event: WebhookEvent.StreamConcurrentLimit,
        subscribed: List<WebhookTargetRecord>,
    ): List<PendingMatch> {
        val matches = mutableListOf<PendingMatch>()
        for (target in subscribed) {
            val pairKey = target.id to event.userId
            val details = event.detailsFor(target)
            if (details == null) {
                // Only reset once tracked (non-stopped) streams also fall at/below threshold, so a single
                // missed-poll hiccup does not cause a duplicate alert when the stream reappears.
                if (event.trackedStreamCount <= target.concurrentStreamThreshold) {
                    concurrentWatermarks.remove(pairKey)
                }
                continue
            }

            val previous = concurrentWatermarks[pairKey]
            if (previous != null && event.activeStreamCount <= previous.alertedCount) {
                continue
            }

            val acquired =
                cooldownTracker.tryAcquire(
                    targetId = target.id,
                    eventKey = event.eventType.eventKey,
                    scopeKey = event.cooldownScope,
                    cooldownSeconds = target.cooldownSeconds,
                    nowMs = event.timestampMs,
                )
            if (!acquired) continue

            concurrentWatermarks[pairKey] =
                ConcurrentAlertWatermark(
                    alertedCount = event.activeStreamCount,
                    threshold = target.concurrentStreamThreshold,
                )
            matches += PendingMatch(target = target, details = details)
        }
        return matches
    }

    private fun syncConcurrentStreamsLocked(
        userId: String,
        streamCount: Int,
        isStop: Boolean,
    ) {
        val iterator = concurrentWatermarks.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key.second != userId) continue
            val shouldClear =
                if (isStop) {
                    streamCount == 0 || streamCount < entry.value.alertedCount
                } else {
                    streamCount <= entry.value.threshold
                }
            if (shouldClear) {
                iterator.remove()
            }
        }
    }

    companion object {
        const val DEFAULT_QUEUE_CAPACITY = 256
        private const val KBPS_PER_MBPS = 1_000
    }
}
