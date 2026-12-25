package app.hononeko.miru.webhook.delivery

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.ReconcileHealthSignal
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.ServerSummary
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.GuardrailsConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.GuardrailMode
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.WebhookDeliveryFilter
import app.hononeko.miru.persistence.model.WebhookDeliveryStatus
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookServerScope
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.persistence.repository.CachingWebhookTargetRepository
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedGuardrailRuleRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedStreamTerminationAuditRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.exposed.ExposedWebhookDeliveryRepository
import app.hononeko.miru.persistence.exposed.ExposedWebhookTargetRepository
import app.hononeko.miru.service.StreamControlService
import app.hononeko.miru.service.StreamGuardrailRunner
import app.hononeko.miru.session.ActiveSessionsSink
import app.hononeko.miru.session.ReconcileTrigger
import app.hononeko.miru.session.SessionEvent
import app.hononeko.miru.session.SessionReconciler
import app.hononeko.miru.session.SessionStateEngine
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import app.hononeko.miru.webhook.DefaultWebhookContextResolver
import app.hononeko.miru.webhook.RepositoryWebhookTargetProvider
import app.hononeko.miru.webhook.ServerHealthWebhookSource
import app.hononeko.miru.webhook.SessionWebhookSource
import app.hononeko.miru.webhook.WebhookPayload
import app.hononeko.miru.webhook.WebhookRail
import app.hononeko.miru.webhook.WebhookSourceRunner
import app.hononeko.miru.webhook.WebhookUrlSafety

private const val E2E_ENC_KEY = "webhook-e2e-integration-encryption-key-32ch"
private val E2E_LAN_DNS = DnsResolver { listOf(InetAddress.getByName("192.168.1.60")) }

private data class DeliveredWebhook(
    val url: String,
    val event: String,
    val body: String,
    val headers: Map<String, String>,
)

private class E2eStubAdapter(
    override val serverType: String = "plex",
) : MediaServerAdapter {
    var fetchResult: Either<MiruError, List<ActiveStreamSnapshot>> = emptyList<ActiveStreamSnapshot>().right()

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = fetchResult

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> = Unit.right()

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> = error("unused")

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = error("unused")

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> = error("unused")

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> = error("unused")

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> = error("unused")

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> = error("unused")

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = null

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = error("unused")
}

class WebhookEndToEndIntegrationTest :
    FunSpec({
        test("delivers all 7 webhook event types end-to-end across multi-server engines, guardrails, manual terminate, and HMAC signing") {
            val dir = Files.createTempDirectory("miru-wh-e2e-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val delivered = CopyOnWriteArrayList<DeliveredWebhook>()
            val httpClient =
                createWebhookHttpClient(
                    engine =
                        MockEngine { request ->
                            val event = request.headers["X-Miru-Event"].orEmpty()
                            val body = request.body.toByteArray().decodeToString()
                            val headers = request.headers.entries().associate { (k, v) -> k to v.joinToString(",") }
                            delivered += DeliveredWebhook(url = request.url.toString(), event = event, body = body, headers = headers)
                            respond(content = """{"ok":true}""", status = HttpStatusCode.OK)
                        },
                )

            try {
                val serverRepo = ExposedMediaServerRepository(db)
                val userRepo = ExposedUserRepository(db)
                val accountRepo = ExposedAuthAccountRepository(db)
                val activeRepo = ExposedActiveSessionRepository(db)
                val historyRepo = ExposedPlaybackHistoryRepository(db)
                val targetRepo = CachingWebhookTargetRepository(ExposedWebhookTargetRepository(db))
                val deliveryRepo = ExposedWebhookDeliveryRepository(db)

                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex",
                            name = "Homelab Plex",
                            serverType = "plex",
                            machineId = "mach-plex",
                            baseUrl = "http://plex.local:32400",
                            externalUrl = "https://plex.example.com",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-jf",
                            name = "Studio Jellyfin",
                            serverType = "jellyfin",
                            machineId = "mach-jf",
                            baseUrl = "http://jellyfin.local:8096",
                            externalUrl = null,
                            createdAtMs = 2_000L,
                            updatedAtMs = 2_000L,
                        ),
                    ).shouldBeRight()

                val encSecretAll =
                    CredentialCrypto
                        .encrypt("e2e-signing-secret", E2E_ENC_KEY, CredentialPurpose.WEBHOOK_SIGNING_SECRET, "wh-e2e")
                        .shouldBeRight()
                val encSecretJf =
                    CredentialCrypto
                        .encrypt("e2e-signing-secret", E2E_ENC_KEY, CredentialPurpose.WEBHOOK_SIGNING_SECRET, "wh-jf-only")
                        .shouldBeRight()
                targetRepo
                    .insert(
                        WebhookTargetRecord(
                            id = "wh-e2e",
                            name = "All Events",
                            url = "http://notifier.local:8080/events",
                            subscribedEvents = WebhookEventType.entries,
                            encryptedSigningSecret = encSecretAll,
                            cooldownSeconds = 0,
                            concurrentStreamThreshold = 2,
                            bufferingSpikeThreshold = 2,
                            bufferingWindowSeconds = 60,
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                targetRepo
                    .insert(
                        WebhookTargetRecord(
                            id = "wh-jf-only",
                            name = "Jellyfin Only",
                            url = "http://notifier.local:8080/jf-only",
                            subscribedEvents = WebhookEventType.entries,
                            encryptedSigningSecret = encSecretJf,
                            cooldownSeconds = 0,
                            concurrentStreamThreshold = 2,
                            bufferingSpikeThreshold = 2,
                            bufferingWindowSeconds = 60,
                            serverScope = WebhookServerScope.SELECTED,
                            serverIds = listOf("srv-jf"),
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val clockMs = AtomicLong(10_000L)
                val plexEngine =
                    SessionStateEngine(
                        serverIdProvider = { "srv-plex".right() },
                        userRepository = userRepo,
                        activeSessionRepository = activeRepo,
                        playbackHistoryRepository = historyRepo,
                        clock = { clockMs.get() },
                    )
                val jellyfinEngine =
                    SessionStateEngine(
                        serverIdProvider = { "srv-jf".right() },
                        userRepository = userRepo,
                        activeSessionRepository = activeRepo,
                        playbackHistoryRepository = historyRepo,
                        clock = { clockMs.get() },
                    )
                val mergedSessions = MutableSharedFlow<SessionEvent>(extraBufferCapacity = 64)
                val healthSignals = MutableSharedFlow<ReconcileHealthSignal>(extraBufferCapacity = 32)
                val forwardPlex = scope.launch { plexEngine.sessionEvents.collect { mergedSessions.emit(it) } }
                val forwardJf = scope.launch { jellyfinEngine.sessionEvents.collect { mergedSessions.emit(it) } }

                val dispatcher =
                    WebhookDispatcher(
                        httpClientProvider = { httpClient },
                        deliveryRepository = deliveryRepo,
                        encryptionKey = E2E_ENC_KEY,
                        appVersion = "2.0.0",
                        scope = scope,
                        dnsResolver = E2E_LAN_DNS,
                        delayFn = {},
                    )
                val contextResolver =
                    DefaultWebhookContextResolver(
                        userRepository = userRepo,
                        authAccountRepository = accountRepo,
                        serverSummaryById = { sid ->
                            serverRepo.findById(sid).getOrNull()?.let { ServerSummary(it.id, it.name, it.externalUrl) }
                        },
                        defaultServerSummary = {
                            serverRepo.findById("srv-plex").getOrNull()?.let { ServerSummary(it.id, it.name, it.externalUrl) }
                        },
                    )
                val rail =
                    WebhookRail(
                        targetProvider = RepositoryWebhookTargetProvider(targetRepo),
                        contextResolver = contextResolver,
                        deliverySink = dispatcher,
                        scope = scope,
                    )
                val sourceRunner =
                    WebhookSourceRunner(
                        sessionEvents = mergedSessions,
                        currentSessionsProvider = { plexEngine.currentSessions() + jellyfinEngine.currentSessions() },
                        reconcileHealthSignals = healthSignals,
                        sessionSource = SessionWebhookSource(rail = rail, watchedThresholdPercent = 85),
                        healthSource = ServerHealthWebhookSource(emitter = rail, unreachableFailureThreshold = 2),
                        scope = scope,
                    )

                val plexAdapter = E2eStubAdapter("plex")
                val jfAdapter = E2eStubAdapter("jellyfin")
                val streamControl =
                    StreamControlService(
                        adapterResolver =
                            ServerAdapterResolver.of(
                                adapterForServer = { sid -> if (sid == "srv-jf") jfAdapter else plexAdapter },
                                activeServerAdapters = { listOf("srv-plex" to plexAdapter, "srv-jf" to jfAdapter) },
                            ),
                        activeSessionRepository = activeRepo,
                        userRepository = userRepo,
                        guardrailRuleRepository = ExposedGuardrailRuleRepository(db),
                        auditRepository = ExposedStreamTerminationAuditRepository(db),
                        guardrailsConfig =
                            GuardrailsConfig(
                                transcode4kMode = GuardrailMode.ENFORCE,
                                transcode4kMessage = "No 4K transcoding",
                            ),
                        clock = { clockMs.get() },
                        authAccountRepository = accountRepo,
                        webhookEmitter = rail,
                    )
                val guardrailRunner =
                    StreamGuardrailRunner(
                        sessionEvents = mergedSessions,
                        currentSessionsProvider = { plexEngine.currentSessions() + jellyfinEngine.currentSessions() },
                        streamControlService = streamControl,
                        scope = scope,
                    )

                dispatcher.start()
                rail.start()
                sourceRunner.start()
                guardrailRunner.start()
                delay(50.milliseconds)

                // 1) 1080p transcode on Plex -> transcode.started
                val bobStream1 =
                    ActiveStreamSnapshot(
                        sessionId = "plex-s1",
                        sessionKey = "10",
                        state = PlaybackState.PLAYING,
                        viewOffsetMs = 10_000L,
                        media = StreamMedia(ratingKey = "m1", mediaType = MediaType.MOVIE, title = "Akira", durationMs = 1_000_000L),
                        user = StreamUser(externalId = "42", username = "bob"),
                        player = StreamPlayer(machineIdentifier = "p1", product = "Web", location = StreamLocation.LAN, isLocal = true),
                        technical =
                            StreamTechnicalInfo(
                                decision = StreamDecision.TRANSCODE,
                                videoDecision = StreamDecision.TRANSCODE,
                                videoResolution = "1080p",
                            ),
                    )
                plexEngine.reconcile(listOf(bobStream1), ReconcileTrigger.NOTIFICATION).shouldBeRight()

                // Link Miru account with custom displayName -> subsequent payloads carry "Robert"
                val bob = userRepo.findByExternalId("srv-plex", "42").shouldBeRight().shouldNotBeNull()
                accountRepo
                    .insert(
                        AuthAccountRecord(
                            id = "acc-bob",
                            username = "bob",
                            usernameNormalized = "bob",
                            passwordHash = "",
                            role = "USER",
                            displayName = "Robert",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                accountRepo.replaceLinkedMediaUserIds("acc-bob", setOf(bob.id), createdAtMs = 1_000L).shouldBeRight()

                // 2) Buffering spike (2 buffering transitions on bobStream1) -> stream.buffering_spike
                clockMs.set(20_000L)
                plexEngine
                    .reconcile(listOf(bobStream1.copy(state = PlaybackState.BUFFERING)), ReconcileTrigger.NOTIFICATION)
                    .shouldBeRight()
                clockMs.set(25_000L)
                plexEngine
                    .reconcile(listOf(bobStream1.copy(state = PlaybackState.PLAYING)), ReconcileTrigger.NOTIFICATION)
                    .shouldBeRight()
                clockMs.set(30_000L)
                plexEngine
                    .reconcile(listOf(bobStream1.copy(state = PlaybackState.BUFFERING)), ReconcileTrigger.NOTIFICATION)
                    .shouldBeRight()

                // 3) Concurrent streams (> threshold 2) -> stream.concurrent_limit
                val bobStream2 =
                    bobStream1.copy(
                        sessionId = "plex-s2",
                        sessionKey = "11",
                        media = bobStream1.media.copy(ratingKey = "m2", title = "Ghost in the Shell"),
                        technical = StreamTechnicalInfo(StreamDecision.DIRECT_PLAY),
                    )
                val bobStream3 =
                    bobStream1.copy(
                        sessionId = "plex-s3",
                        sessionKey = "12",
                        media = bobStream1.media.copy(ratingKey = "m3", title = "Paprika"),
                        technical = StreamTechnicalInfo(StreamDecision.DIRECT_PLAY),
                    )
                clockMs.set(35_000L)
                plexEngine.reconcile(listOf(bobStream1, bobStream2, bobStream3), ReconcileTrigger.NOTIFICATION).shouldBeRight()

                // 4) Manual admin termination of bobStream2 -> stream.terminated (MANUAL)
                val admin = MiruPrincipal("acc-admin", "admin", null, MiruRole.ADMIN)
                streamControl.terminateStream(admin, "plex-s2", "Too many streams").shouldBeRight()

                // 5) Guardrail-triggered 4K transcode termination on Jellyfin -> stream.terminated (GUARDRAIL)
                val jf4kTranscode =
                    ActiveStreamSnapshot(
                        sessionId = "jf-4k",
                        sessionKey = "jf-key-1",
                        state = PlaybackState.PLAYING,
                        viewOffsetMs = 5_000L,
                        media =
                            StreamMedia(
                                ratingKey = "jf-m1",
                                mediaType = MediaType.MOVIE,
                                title = "Blade Runner 2049",
                                durationMs = 1_000_000L,
                            ),
                        user = StreamUser(externalId = "jf-u1", username = "carol"),
                        player =
                            StreamPlayer(
                                machineIdentifier = "jf-tv",
                                product = "Jellyfin TV",
                                location = StreamLocation.LAN,
                                isLocal = true,
                            ),
                        technical =
                            StreamTechnicalInfo(
                                decision = StreamDecision.TRANSCODE,
                                videoDecision = StreamDecision.TRANSCODE,
                                videoResolution = "4k",
                            ),
                    )
                clockMs.set(40_000L)
                jellyfinEngine.reconcile(listOf(jf4kTranscode), ReconcileTrigger.NOTIFICATION).shouldBeRight()

                // 6) Stop bobStream1 past watched threshold -> playback.watched
                clockMs.set(220_000L)
                plexEngine
                    .reconcile(
                        listOf(bobStream1.copy(state = PlaybackState.STOPPED, viewOffsetMs = 920_000L)),
                        ReconcileTrigger.NOTIFICATION,
                    ).shouldBeRight()

                // 7) Multi-server reconcileHealth: Plex fails while Jellyfin stays healthy, then Jellyfin fails/recovers too
                val plexReconciler =
                    SessionReconciler(
                        adapter = plexAdapter,
                        sink = ActiveSessionsSink { _, _, _ -> },
                        scope = scope,
                        interval = 1.hours,
                        onReconcileOutcome = { outcome ->
                            healthSignals.tryEmit(
                                outcome.fold(
                                    ifLeft = { err -> ReconcileHealthSignal(false, err.message, 300_000L, serverId = "srv-plex") },
                                    ifRight = { ReconcileHealthSignal(true, null, 300_000L, serverId = "srv-plex") },
                                ),
                            )
                        },
                    )
                plexAdapter.fetchResult = MiruError.UpstreamUnavailable("plex", "Connection refused").left()
                plexReconciler.start()
                delay(50.milliseconds)
                plexReconciler.stop()
                // Interleaved Jellyfin healthy signal does not reset Plex failure count
                healthSignals.emit(ReconcileHealthSignal(true, null, 305_000L, serverId = "srv-jf"))
                healthSignals.emit(ReconcileHealthSignal(false, "Connection refused", 310_000L, serverId = "srv-plex"))
                healthSignals.emit(ReconcileHealthSignal(true, null, 360_000L, serverId = "srv-plex"))
                // Jellyfin fails twice and recovers independently (no externalUrl)
                healthSignals.emit(ReconcileHealthSignal(false, "502 bad gateway", 370_000L, serverId = "srv-jf"))
                healthSignals.emit(ReconcileHealthSignal(false, "502 bad gateway", 380_000L, serverId = "srv-jf"))
                healthSignals.emit(ReconcileHealthSignal(true, null, 400_000L, serverId = "srv-jf"))

                val expectedEvents =
                    setOf(
                        "playback.started",
                        "playback.stopped",
                        "playback.watched",
                        "transcode.started",
                        "stream.concurrent_limit",
                        "stream.buffering_spike",
                        "stream.terminated",
                        "server.unreachable",
                        "server.recovered",
                    )
                val expectedJfEvents =
                    setOf(
                        "playback.started",
                        "transcode.started",
                        "stream.terminated",
                        "server.unreachable",
                        "server.recovered",
                    )
                fun allInitialDeliveriesArrived(): Boolean {
                    val allHooks = delivered.filter { it.url.endsWith("/events") }
                    val jfHooks = delivered.filter { it.url.endsWith("/jf-only") }
                    val hasAllTypes = expectedEvents.all { evt -> allHooks.any { it.event == evt } }
                    val hasJfTypes = expectedJfEvents.all { evt -> jfHooks.any { it.event == evt } }
                    val hasMultiCounts =
                        allHooks.count { it.event == "stream.terminated" } >= 2 &&
                            allHooks.count { it.event == "server.recovered" } >= 2
                    return hasAllTypes && hasJfTypes && hasMultiCounts
                }
                withTimeout(5_000L) {
                    while (!allInitialDeliveriesArrived()) {
                        delay(25.milliseconds)
                    }
                }

                // Every delivery has a valid HMAC-SHA256 signature
                for (item in delivered) {
                    item.headers["X-Miru-Signature-256"] shouldBe
                        WebhookUrlSafety.signPayload("e2e-signing-secret", item.body.toByteArray(Charsets.UTF_8))
                }

                val allEventsDelivered = delivered.filter { it.url.endsWith("/events") }
                val jfOnlyDelivered = delivered.filter { it.url.endsWith("/jf-only") }

                // Server-scoped target receives ONLY srv-jf events (zero srv-plex events)
                jfOnlyDelivered.map { it.event }.toSet() shouldBe expectedJfEvents
                jfOnlyDelivered.forEach { item ->
                    MiruJson.decodeFromString<WebhookPayload>(item.body).server?.id shouldBe "srv-jf"
                }

                // Verify manual + guardrail stream.terminated payloads
                val terminations =
                    allEventsDelivered
                        .filter { it.event == "stream.terminated" }
                        .map { MiruJson.decodeFromString<WebhookPayload>(it.body) }
                val manualTerm = terminations.first { it.details["source"]?.jsonPrimitive?.content == "MANUAL" }
                manualTerm.user.shouldNotBeNull().displayName shouldBe "Robert"
                manualTerm.server?.id shouldBe "srv-plex"
                manualTerm.server?.externalUrl shouldBe "https://plex.example.com"

                val guardrailTerm = terminations.first { it.details["source"]?.jsonPrimitive?.content == "GUARDRAIL" }
                guardrailTerm.details["ruleType"]?.jsonPrimitive?.content shouldBe "TRANSCODE_4K"
                guardrailTerm.server?.id shouldBe "srv-jf"

                // Verify concurrent_limit & buffering_spike payloads
                val concurrent =
                    MiruJson.decodeFromString<WebhookPayload>(
                        allEventsDelivered.first { it.event == "stream.concurrent_limit" }.body,
                    )
                concurrent.details["activeStreamCount"]?.jsonPrimitive?.int shouldBe 3
                concurrent.user.shouldNotBeNull().displayName shouldBe "Robert"

                val buffering =
                    MiruJson.decodeFromString<WebhookPayload>(
                        allEventsDelivered.first { it.event == "stream.buffering_spike" }.body,
                    )
                buffering.details["bufferingCount"]?.jsonPrimitive?.int shouldBe 2

                // Verify playback.watched payload
                val watched =
                    MiruJson.decodeFromString<WebhookPayload>(
                        allEventsDelivered.first { it.event == "playback.watched" }.body,
                    )
                watched.session.shouldNotBeNull().state shouldBe "stopped"
                watched.user.shouldNotBeNull().displayName shouldBe "Robert"
                watched.details["stopReason"]?.jsonPrimitive?.content shouldBe "EXPLICIT_STOP"

                // Verify multi-server health isolation & externalUrl inclusion/omission
                val recoveries = allEventsDelivered.filter { it.event == "server.recovered" }
                val plexRecovery =
                    recoveries.first { item ->
                        MiruJson.parseToJsonElement(item.body).jsonObject["server"]!!.jsonObject["id"]!!.jsonPrimitive.content == "srv-plex"
                    }
                val jfRecovery =
                    recoveries.first { item ->
                        MiruJson.parseToJsonElement(item.body).jsonObject["server"]!!.jsonObject["id"]!!.jsonPrimitive.content == "srv-jf"
                    }
                MiruJson.decodeFromString<WebhookPayload>(plexRecovery.body).server?.externalUrl shouldBe "https://plex.example.com"
                jfRecovery.body shouldNotContain "externalUrl"

                // Deleting srv-jf + invalidating target cache fails wh-jf-only closed (never widens to ALL)
                val jfCountBeforeDelete = jfOnlyDelivered.size
                val allCountBeforeDelete = allEventsDelivered.size
                serverRepo.delete("srv-jf").shouldBeRight() shouldBe true
                targetRepo.invalidateCache()
                val afterDeleteTarget = targetRepo.findById("wh-jf-only").shouldBeRight().shouldNotBeNull()
                afterDeleteTarget.serverScope shouldBe WebhookServerScope.SELECTED
                afterDeleteTarget.serverIds shouldBe emptyList()

                healthSignals.emit(ReconcileHealthSignal(false, "timeout", 450_000L, serverId = "srv-plex"))
                healthSignals.emit(ReconcileHealthSignal(false, "timeout", 460_000L, serverId = "srv-plex"))
                withTimeout(5_000L) {
                    while (delivered.count { it.url.endsWith("/events") } <= allCountBeforeDelete) {
                        delay(25.milliseconds)
                    }
                }
                delay(100.milliseconds)
                delivered.count { it.url.endsWith("/jf-only") } shouldBe jfCountBeforeDelete

                // Delivery log persisted every event as DELIVERED
                withTimeout(5_000L) {
                    val deliveredFilter = WebhookDeliveryFilter(status = WebhookDeliveryStatus.DELIVERED)
                    while (deliveryRepo.query(deliveredFilter).shouldBeRight().totalCount < delivered.size.toLong()) {
                        delay(25.milliseconds)
                    }
                }

                guardrailRunner.stop()
                sourceRunner.stop()
                rail.stop()
                dispatcher.stop()
                forwardPlex.cancel()
                forwardJf.cancel()
            } finally {
                httpClient.close()
                scope.cancel()
                db.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
