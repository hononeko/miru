package app.hononeko.miru.webhook

import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookServerScope
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Thread-safe [WebhookEmitter] test double that captures every emitted [WebhookEvent] in memory. */
class RecordingWebhookEmitter(
    private val accept: Boolean = true,
) : WebhookEmitter {
    private val recorded = CopyOnWriteArrayList<WebhookEvent>()

    val events: List<WebhookEvent>
        get() = recorded.toList()

    override fun emit(event: WebhookEvent): Boolean {
        if (accept) {
            recorded += event
        }
        return accept
    }

    inline fun <reified T : WebhookEvent> eventsOf(): List<T> = events.filterIsInstance<T>()

    fun clear() {
        recorded.clear()
    }
}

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

@Suppress("LongParameterList")
fun testWebhookTarget(
    id: String = "wh-1",
    enabled: Boolean = true,
    events: List<WebhookEventType> = WebhookEventType.entries,
    cooldownSeconds: Int = 60,
    concurrentStreamThreshold: Int = 3,
    bufferingSpikeThreshold: Int = 3,
    bufferingWindowSeconds: Int = 120,
    transcode4kOnly: Boolean = false,
    transcodeSwOnly: Boolean = false,
    bandwidthThresholdMbps: Int = WebhookTargetRecord.DEFAULT_BANDWIDTH_THRESHOLD_MBPS,
    bandwidthWanOnly: Boolean = true,
    staleMediaUnwatchedDays: Int = WebhookTargetRecord.DEFAULT_STALE_MEDIA_UNWATCHED_DAYS,
    serverScope: WebhookServerScope = WebhookServerScope.ALL,
    serverIds: List<String> = emptyList(),
): WebhookTargetRecord =
    WebhookTargetRecord(
        id = id,
        name = "Notifier $id",
        url = "http://notifier.local:8080/hook",
        enabled = enabled,
        subscribedEvents = events,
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
        createdAtMs = 1_000L,
        updatedAtMs = 1_000L,
    )

fun testActiveSession(
    serverId: String = "srv-1",
    sessionKey: String = "10",
    ratingKey: String = "rk-1",
    userId: String = "u-1",
    state: String = "playing",
    streamDecision: String = "direct_play",
    videoDecision: String? = "direct_play",
    audioDecision: String? = "direct_play",
    videoResolution: String? = "1080p",
    hwTranscode: Boolean = false,
    missedPolls: Int = 0,
): ActiveSessionRecord =
    ActiveSessionRecord(
        serverId = serverId,
        sessionKey = sessionKey,
        sessionId = "plex-$sessionKey",
        userId = userId,
        media =
            MediaMetadataRecord(
                ratingKey = ratingKey,
                mediaType = "movie",
                title = "Dune: Part Two",
                durationMs = 9_960_000L,
            ),
        viewOffsetMs = 120_000L,
        state = state,
        streamTech =
            StreamTechRecord(
                streamDecision = streamDecision,
                videoDecision = videoDecision,
                audioDecision = audioDecision,
                hwTranscode = hwTranscode,
                videoCodec = "hevc",
                transcodeVideoCodec = if (videoDecision == "transcode") "h264" else null,
                videoResolution = videoResolution,
                bandwidthKbps = 15_000,
            ),
        player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS", location = "lan"),
        startedAtMs = 1_000L,
        lastSeenAtMs = 2_000L,
        missedPolls = missedPolls,
    )

fun testPlaybackHistory(
    id: String = "hist-1",
    serverId: String = "srv-1",
    userId: String = "u-1",
    media: MediaMetadataRecord =
        MediaMetadataRecord(
            ratingKey = "ep-1",
            mediaType = "episode",
            title = "Half Loop",
            parentTitle = "Season 1",
            grandparentTitle = "Severance",
            parentIndex = 1,
            mediaIndex = 2,
            year = 2022,
            librarySectionKey = "2",
            durationMs = 3_000_000L,
        ),
    streamTech: StreamTechRecord =
        StreamTechRecord(
            streamDecision = "transcode",
            videoDecision = "transcode",
            audioDecision = "direct_stream",
            hwTranscode = true,
            videoCodec = "hevc",
            transcodeVideoCodec = "h264",
            videoResolution = "4k",
            bandwidthKbps = 18_000,
        ),
    startedAtMs: Long = 1_000L,
    stoppedAtMs: Long = 100_000L,
): PlaybackHistoryRecord =
    PlaybackHistoryRecord(
        id = id,
        serverId = serverId,
        userId = userId,
        media = media,
        viewOffsetMs = 2_775_000L,
        watchedDurationSec = 2_760,
        pausedDurationSec = 45,
        completionPercent = 92.5,
        isWatched = true,
        streamTech = streamTech,
        player = PlayerRecord(playerName = "Living Room", playerPlatform = "tvOS", location = "lan"),
        startedAtMs = startedAtMs,
        stoppedAtMs = stoppedAtMs,
    )

fun testWebhookUser(
    id: String = "u-1",
    username: String = "alice",
    displayName: String? = "Alice",
    alias: String? = null,
): UserRecord =
    UserRecord(
        id = id,
        serverId = "srv-1",
        externalUserId = "100",
        username = username,
        displayName = displayName,
        alias = alias,
        createdAtMs = 1_000L,
        updatedAtMs = 1_000L,
    )

fun sequentialIdGenerator(prefix: String = "evt"): () -> String {
    val seq = AtomicInteger(0)
    return { "$prefix-${seq.incrementAndGet()}" }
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
