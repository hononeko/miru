package app.hononeko.miru.webhook.engine

import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.webhook.WebhookPayload
import app.hononeko.miru.webhook.WebhookServerPayload
import app.hononeko.miru.webhook.WebhookUserPayload
import app.hononeko.miru.webhook.sequentialIdGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Thread-safe [WebhookDeliverySink] test double that captures matched deliveries in memory. */
class RecordingWebhookDeliverySink(
    private val accept: Boolean = true,
) : WebhookDeliverySink {
    private val recorded = CopyOnWriteArrayList<OutboundWebhookMatch>()

    val deliveries: List<OutboundWebhookMatch>
        get() = recorded.toList()

    override fun enqueue(
        target: WebhookTargetRecord,
        payload: WebhookPayload,
    ): Boolean {
        if (accept) {
            recorded += OutboundWebhookMatch(target = target, payload = payload)
        }
        return accept
    }

    fun clear() {
        recorded.clear()
    }
}

/** In-memory [WebhookTargetProvider] for deterministic, zero-DB [WebhookRail] tests. */
class InMemoryWebhookTargetProvider(
    initial: List<WebhookTargetRecord> = emptyList(),
) : WebhookTargetProvider {
    constructor(vararg initial: WebhookTargetRecord) : this(initial.toList())

    private val targets = CopyOnWriteArrayList(initial)
    private val lookups = AtomicInteger(0)

    val lookupCount: Int
        get() = lookups.get()

    fun setTargets(newTargets: List<WebhookTargetRecord>) {
        targets.clear()
        targets.addAll(newTargets)
    }

    override suspend fun enabledTargets(): List<WebhookTargetRecord> {
        lookups.incrementAndGet()
        return targets.toList()
    }
}

/** In-memory [WebhookContextResolver] with call counters to verify lazy enrichment behavior. */
class FakeWebhookContextResolver(
    private val servers: Map<String, WebhookServerPayload> = emptyMap(),
    private val defaultServer: WebhookServerPayload? = null,
    private val users: Map<String, WebhookUserPayload> = emptyMap(),
) : WebhookContextResolver {
    private val serverLookups = AtomicInteger(0)
    private val userLookups = AtomicInteger(0)

    val serverResolveCount: Int
        get() = serverLookups.get()

    val userResolveCount: Int
        get() = userLookups.get()

    override suspend fun resolveServer(serverId: String?): WebhookServerPayload? {
        serverLookups.incrementAndGet()
        if (serverId == null) return defaultServer
        return servers[serverId] ?: defaultServer?.takeIf { it.id == serverId } ?: WebhookServerPayload(id = serverId)
    }

    override suspend fun resolveUser(userId: String): WebhookUserPayload? {
        userLookups.incrementAndGet()
        return users[userId]
    }
}

fun createInMemoryWebhookRail(
    targets: List<WebhookTargetRecord>,
    resolver: WebhookContextResolver =
        FakeWebhookContextResolver(
            servers = mapOf("srv-1" to WebhookServerPayload("srv-1", "Main Plex", "https://plex.example.com")),
            users = mapOf("u-1" to WebhookUserPayload("u-1", "alice", "Alice")),
        ),
    sink: RecordingWebhookDeliverySink = RecordingWebhookDeliverySink(),
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
    idGenerator: () -> String = sequentialIdGenerator(),
    cooldownTracker: WebhookCooldownTracker = WebhookCooldownTracker(),
    queueCapacity: Int = WebhookRail.DEFAULT_QUEUE_CAPACITY,
): Triple<WebhookRail, RecordingWebhookDeliverySink, InMemoryWebhookTargetProvider> {
    val provider = InMemoryWebhookTargetProvider(targets)
    val rail =
        WebhookRail(
            targetProvider = provider,
            contextResolver = resolver,
            deliverySink = sink,
            scope = scope,
            idGenerator = idGenerator,
            cooldownTracker = cooldownTracker,
            queueCapacity = queueCapacity,
        )
    return Triple(rail, sink, provider)
}
