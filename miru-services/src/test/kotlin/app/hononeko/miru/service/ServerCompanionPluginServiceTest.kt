package app.hononeko.miru.service

import app.hononeko.miru.adapter.CreatedRemoteWebhookChannel
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.RemoteCompanionCheckResult
import app.hononeko.miru.adapter.RemoteCompanionEventPushConfig
import app.hononeko.miru.adapter.RemoteCompanionEventPushWriteRequest
import app.hononeko.miru.adapter.RemoteCompanionPluginInstallation
import app.hononeko.miru.adapter.RemoteCompanionPluginSnapshot
import app.hononeko.miru.adapter.RemoteIssueTrackerConnectionSummary
import app.hononeko.miru.adapter.RemoteIssueTrackerSettingsSummary
import app.hononeko.miru.adapter.RemoteIssueTrackerUpsertRequest
import app.hononeko.miru.adapter.RemoteWebhookChannelSummary
import app.hononeko.miru.adapter.RemoteWebhookTestResult
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.ServerCompanionPluginCapability
import app.hononeko.miru.adapter.ServerWebhookAutoConfigCapability
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.persistence.model.InboundWebhookEndpointRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.repository.InboundWebhookRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.webhook.inbound.InboundTriggerSink
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookHmacScheme
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import app.hononeko.miru.webhook.inbound.TriggerSubmissionResult
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.util.UUID

class ServerCompanionPluginServiceTest :
    FunSpec({
        val admin =
            MiruPrincipal(
                accountId = "admin-1",
                username = "admin",
                role = MiruRole.ADMIN,
                authSource = AuthSource.SESSION_COOKIE,
            )
        val viewer = admin.copy(accountId = "viewer-1", username = "viewer", role = MiruRole.USER)
        val encryptionKey = TestCredentials.encryptionKey(seed = "companion-pairing")

        val siloServer =
            MediaServerRecord(
                id = "srv-silo-1",
                name = "Home Silo",
                slug = "home-silo",
                serverType = "silo",
                machineId = "silo-machine-1",
                baseUrl = "https://silo.example.test",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )

        fun inMemoryInboundRepo(): Pair<InboundWebhookRepository, MutableMap<String, InboundWebhookEndpointRecord>> {
            val store = LinkedHashMap<String, InboundWebhookEndpointRecord>()
            val repo =
                mockk<InboundWebhookRepository>(relaxed = true) {
                    coEvery { findAll() } answers { store.values.toList().right() }
                    coEvery { findById(any()) } answers { store[firstArg()].right() }
                    coEvery { findBySource(any(), any()) } answers {
                        val type = firstArg<String>()
                        val id = secondArg<String>()
                        store.values.filter { ep -> ep.sourceType == type && ep.sourceInstanceId == id }.right()
                    }
                    coEvery { insert(any()) } answers {
                        val rec = firstArg<InboundWebhookEndpointRecord>()
                        store[rec.id] = rec
                        rec.right()
                    }
                    coEvery { update(any()) } answers {
                        val rec = firstArg<InboundWebhookEndpointRecord>()
                        if (store.containsKey(rec.id)) {
                            store[rec.id] = rec
                            true.right()
                        } else {
                            false.right()
                        }
                    }
                    coEvery { updateWithSecret(any()) } answers {
                        val rec = firstArg<InboundWebhookEndpointRecord>()
                        if (store.containsKey(rec.id)) {
                            store[rec.id] = rec
                            rec.right()
                        } else {
                            null.right()
                        }
                    }
                    coEvery { rotateSecret(any(), any(), any(), any(), any()) } answers {
                        val id = arg<String>(0)
                        val existing = store[id]
                        if (existing == null) {
                            null.right()
                        } else {
                            val updated =
                                existing.copy(
                                    secretHash = arg(1),
                                    encryptedSecret = arg(2),
                                    secretPrefix = arg(3),
                                    updatedAtMs = arg(4),
                                )
                            store[id] = updated
                            updated.right()
                        }
                    }
                    coEvery { deleteById(any()) } answers {
                        (store.remove(firstArg()) != null).right()
                    }
                }
            return repo to store
        }

        class FakeCompanionCapability(
            var snapshot: RemoteCompanionPluginSnapshot,
        ) : ServerCompanionPluginCapability {
            override val pluginId: String = "hononeko.miru"
            override val capabilityId: String = "miru"
            override val classifierKey: String = "silo"

            var inspectFailure: MiruError? = null
            var updateEventPushFailure: MiruError? = null
            var deleteTrackerFailure: MiruError? = null
            val createdTrackers = mutableListOf<RemoteIssueTrackerUpsertRequest>()
            val updatedTrackers = mutableListOf<Pair<String, RemoteIssueTrackerUpsertRequest>>()
            val deletedTrackers = mutableListOf<String>()
            val eventPushWrites = mutableListOf<RemoteCompanionEventPushWriteRequest>()
            val eventPushTests = mutableListOf<RemoteCompanionEventPushWriteRequest>()

            override suspend fun inspectCompanionPlugin() =
                inspectFailure?.left() ?: snapshot.right()

            override suspend fun createIssueTrackerConnection(request: RemoteIssueTrackerUpsertRequest) =
                RemoteIssueTrackerConnectionSummary(
                    id = "trk-miru-1",
                    etag = "\"etag-1\"",
                    name = request.name,
                    pluginId = pluginId,
                    capabilityId = capabilityId,
                    enabled = true,
                    baseUrl = request.baseUrl,
                    apiKeySet = true,
                    endpointId = request.endpointId,
                    authMode = request.authMode,
                    allowPrivateUrls = request.allowPrivateUrls,
                    matchByEmail = request.matchByEmail,
                    relayComments = request.relayComments,
                    showTrackerMessages = request.showTrackerMessages,
                ).also { conn ->
                    createdTrackers += request
                    snapshot = snapshot.copy(trackerConnections = snapshot.trackerConnections + conn)
                }.right()

            override suspend fun updateIssueTrackerConnection(
                connectionId: String,
                etag: String,
                request: RemoteIssueTrackerUpsertRequest,
            ) = RemoteIssueTrackerConnectionSummary(
                id = connectionId,
                etag = "\"etag-2\"",
                name = request.name,
                pluginId = pluginId,
                capabilityId = capabilityId,
                enabled = true,
                baseUrl = request.baseUrl,
                apiKeySet = true,
                endpointId = request.endpointId,
                authMode = request.authMode,
                allowPrivateUrls = request.allowPrivateUrls,
                matchByEmail = request.matchByEmail,
                relayComments = request.relayComments,
                showTrackerMessages = request.showTrackerMessages,
            ).also { conn ->
                updatedTrackers += connectionId to request
                snapshot =
                    snapshot.copy(
                        trackerConnections = snapshot.trackerConnections.filterNot { it.id == connectionId } + conn,
                    )
            }.right()

            override suspend fun setActiveIssueTracker(
                settingsEtag: String,
                connectionId: String?,
            ) = RemoteIssueTrackerSettingsSummary(
                etag = "\"settings-2\"",
                reportingEnabled = snapshot.issueSettings?.reportingEnabled ?: true,
                activeTrackerConnectionId = connectionId,
            ).also { next ->
                snapshot = snapshot.copy(issueSettings = next)
            }.right()

            override suspend fun testIssueTrackerConnection(connectionId: String) =
                RemoteCompanionCheckResult(ok = true, message = "Connected to Miru").right()

            override suspend fun deleteIssueTrackerConnection(
                connectionId: String,
                etag: String,
            ) = deleteTrackerFailure?.left()
                ?: run {
                    deletedTrackers += connectionId
                    snapshot =
                        snapshot.copy(
                            trackerConnections = snapshot.trackerConnections.filterNot { conn -> conn.id == connectionId },
                        )
                    Unit.right()
                }

            override suspend fun updateEventPushConfig(
                installationId: String,
                request: RemoteCompanionEventPushWriteRequest,
            ) = updateEventPushFailure?.left()
                ?: Unit
                    .also {
                        eventPushWrites += request
                        val inst = snapshot.installation
                        if (inst != null) {
                            snapshot =
                                snapshot.copy(
                                    installation =
                                        inst.copy(
                                            eventPushConfig =
                                                RemoteCompanionEventPushConfig(
                                                    enabled = request.enabled,
                                                    miruBaseUrl = request.miruBaseUrl,
                                                    endpointId = request.endpointId,
                                                    authMode = request.authMode,
                                                    pushCatalogEvents = request.pushCatalogEvents,
                                                    pushSessionEvents = request.pushSessionEvents,
                                                    allowPrivateUrls = request.allowPrivateUrls,
                                                    secretConfigured = !request.clearSecret && request.webhookSecret != null,
                                                ),
                                        ),
                                )
                        }
                    }.right()

            override suspend fun testEventPushConfig(
                installationId: String,
                request: RemoteCompanionEventPushWriteRequest,
            ) = RemoteCompanionCheckResult(ok = true, message = "Event push OK")
                .also { eventPushTests += request }
                .right()
        }

        fun readySnapshot(
            envManagedFields: List<String> = emptyList(),
            extraTrackers: List<RemoteIssueTrackerConnectionSummary> = emptyList(),
            activeTrackerId: String? = null,
        ) = RemoteCompanionPluginSnapshot(
            pluginId = "hononeko.miru",
            capabilityId = "miru",
            installation =
                RemoteCompanionPluginInstallation(
                    installationId = "4",
                    pluginId = "hononeko.miru",
                    version = "0.1.0",
                    enabled = true,
                    connectionCheckSupported = true,
                    envManagedEventPushFields = envManagedFields,
                ),
            trackerCapabilityAvailable = true,
            trackerConnections = extraTrackers,
            issueSettings =
                RemoteIssueTrackerSettingsSummary(
                    etag = "\"settings-1\"",
                    reportingEnabled = true,
                    activeTrackerConnectionId = activeTrackerId,
                ),
        )

        fun buildFixture(
            companionCap: ServerCompanionPluginCapability? = FakeCompanionCapability(readySnapshot()),
            webhookCap: ServerWebhookAutoConfigCapability? = null,
            key: String? = encryptionKey,
            idSequence: (() -> String)? = null,
            reportedIssuesEnabled: Boolean = true,
            repoPair: Pair<InboundWebhookRepository, MutableMap<String, InboundWebhookEndpointRecord>> = inMemoryInboundRepo(),
        ): Triple<ServerCompanionPluginService, ServerInboundWebhookService, MutableMap<String, InboundWebhookEndpointRecord>> {
            val (repo, store) = repoPair
            val serverRepo =
                mockk<MediaServerRepository> {
                    coEvery { findById("srv-silo-1") } returns siloServer.right()
                    coEvery { findById(neq("srv-silo-1")) } returns null.right()
                }
            val adapter =
                mockk<MediaServerAdapter> {
                    every { companionPlugin } returns companionCap
                    every { webhookAutoConfig } returns webhookCap
                }
            val ids =
                ArrayDeque(
                    listOf(
                        UUID.fromString("aaaaaaaa-1111-4222-8333-444444444444").toString(),
                        UUID.fromString("bbbbbbbb-1111-4222-8333-444444444444").toString(),
                    ),
                )
            val inboundService =
                InboundWebhookService(
                    repository = repo,
                    triggerSink = InboundTriggerSink { TriggerSubmissionResult.ACCEPTED },
                    encryptionKey = key,
                    classifiers = listOf(GenericInboundWebhookClassifier(), SiloInboundWebhookClassifier()),
                    idGenerator = idSequence ?: { ids.removeFirstOrNull() ?: UUID.randomUUID().toString() },
                )
            val resolver = ServerAdapterResolver.of(adapterForServer = { if (it == "srv-silo-1") adapter else null })
            val companionService =
                ServerCompanionPluginService(
                    mediaServerRepository = serverRepo,
                    adapterResolver = resolver,
                    inboundWebhookService = inboundService,
                    reportedIssuesEnabled = reportedIssuesEnabled,
                )
            val webhookService =
                ServerInboundWebhookService(
                    mediaServerRepository = serverRepo,
                    adapterResolver = resolver,
                    inboundWebhookService = inboundService,
                )
            return Triple(companionService, webhookService, store)
        }

        test("requires admin privileges and reports scoped read-only keys cleanly on getStatus") {
            val fake = FakeCompanionCapability(readySnapshot())
            fake.inspectFailure =
                MiruError.UpstreamAuthError(
                    provider = "silo",
                    message = "Forbidden",
                    reason = UpstreamAuthReason.INSUFFICIENT_SCOPE,
                )
            val (service, _, _) = buildFixture(companionCap = fake)

            service.getStatus(viewer, "silo", "srv-silo-1").shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()

            val status = service.getStatus(admin, "silo", "srv-silo-1").shouldBeRight()
            status.supportsCompanionPlugin shouldBe true
            status.scopedReadOnlyKey shouldBe true
            status.probeError.shouldBeNull()
        }

        test("pairs issue tracker and event push over http:// LAN URL, reconfigures in place preserving endpointId, and unpairs cleanly") {
            val fake = FakeCompanionCapability(readySnapshot())
            val (service, _, store) = buildFixture(companionCap = fake)

            val paired =
                service
                    .pair(
                        principal = admin,
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo-1",
                        command = PairServerCompanionPluginCommand(miruBaseUrl = "http://miru:8080/"),
                    ).shouldBeRight()

            paired.status.paired shouldBe true
            paired.status.issueTrackerPaired shouldBe true
            paired.status.eventPushPaired shouldBe true
            paired.trackerTestResult?.ok shouldBe true
            paired.eventPushTestResult?.ok shouldBe true

            val endpoint = paired.status.endpoint.shouldNotBeNull()
            endpoint.authMode shouldBe InboundWebhookAuthMode.HMAC_SHA256
            endpoint.hmacScheme shouldBe InboundWebhookHmacScheme.MIRU_V1
            endpoint.externalWebhookId shouldBe "companion:hononeko.miru"
            endpoint.allowedTopics shouldContainExactlyInAnyOrder
                listOf(
                    InboundWebhookTopic.REPORTED_ISSUES,
                    InboundWebhookTopic.LIBRARY_CATALOG,
                    InboundWebhookTopic.LIVE_SESSIONS,
                )

            // Reconfigure in-place preserves endpointId (preserving Silo tracker_namespace) and rotates secret
            val oldEncrypted = store[endpoint.id]?.encryptedSecret
            val updated =
                service
                    .pair(
                        principal = admin,
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo-1",
                        command =
                            PairServerCompanionPluginCommand(
                                miruBaseUrl = "http://miru:8080",
                                configureIssueTracker = true,
                                configureEventPush = true,
                                pushSessionEvents = false,
                            ),
                    ).shouldBeRight()

            updated.status.endpoint?.id shouldBe endpoint.id
            (store[endpoint.id]?.encryptedSecret != oldEncrypted) shouldBe true
            updated.status.endpoint?.allowedTopics shouldContainExactlyInAnyOrder
                listOf(InboundWebhookTopic.REPORTED_ISSUES, InboundWebhookTopic.LIBRARY_CATALOG)

            // Standalone testPairing reuses stored secret (webhookSecret == null)
            val tested = service.testPairing(admin, "silo", "srv-silo-1").shouldBeRight()
            tested.trackerTestResult?.ok shouldBe true
            tested.eventPushTestResult?.ok shouldBe true
            fake.eventPushTests.last().webhookSecret.shouldBeNull()

            // Unpair clears active tracker, deletes tracker, disables event_push, and removes local endpoint
            val unpaired = service.unpair(admin, "silo", "srv-silo-1").shouldBeRight()
            unpaired.unpaired shouldBe true
            unpaired.remoteCleanupWarning.shouldBeNull()
            fake.deletedTrackers shouldContainExactlyInAnyOrder listOf("trk-miru-1")
            fake.snapshot.issueSettings?.activeTrackerConnectionId.shouldBeNull()
            fake.eventPushWrites.last().enabled shouldBe false
            fake.eventPushWrites.last().clearSecret shouldBe true
            store.isEmpty() shouldBe true
        }

        test("falls back to BEARER_TOKEN when MIRU_ENCRYPTION_KEY is unconfigured") {
            val fake = FakeCompanionCapability(readySnapshot())
            val (service, _, _) = buildFixture(companionCap = fake, key = null)

            val paired =
                service
                    .pair(
                        principal = admin,
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo-1",
                        command = PairServerCompanionPluginCommand(miruBaseUrl = "http://miru:8080"),
                    ).shouldBeRight()

            paired.status.recommendedAuthMode shouldBe InboundWebhookAuthMode.BEARER_TOKEN
            paired.status.endpoint?.authMode shouldBe InboundWebhookAuthMode.BEARER_TOKEN
            fake.createdTrackers.single().authMode shouldBe InboundWebhookAuthMode.BEARER_TOKEN
            fake.eventPushWrites.single().authMode shouldBe InboundWebhookAuthMode.BEARER_TOKEN
        }

        test("guards against silently displacing an active Seerr tracker until replaceExistingTracker is true") {
            val seerrConn =
                RemoteIssueTrackerConnectionSummary(
                    id = "trk-seerr",
                    etag = "\"seerr-1\"",
                    name = "Seerr",
                    pluginId = "silo.seerr",
                    capabilityId = "seerr",
                    enabled = true,
                    baseUrl = "https://seerr.example.test",
                    apiKeySet = true,
                )
            val fake = FakeCompanionCapability(readySnapshot(extraTrackers = listOf(seerrConn), activeTrackerId = "trk-seerr"))
            val (service, _, store) = buildFixture(companionCap = fake)

            val status = service.getStatus(admin, "silo", "srv-silo-1").shouldBeRight()
            status.conflictingActiveTracker?.name shouldBe "Seerr"

            val conflict =
                service
                    .pair(
                        principal = admin,
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo-1",
                        command = PairServerCompanionPluginCommand(miruBaseUrl = "http://miru:8080", replaceExistingTracker = false),
                    ).shouldBeLeft()
            conflict.shouldBeInstanceOf<MiruError.Conflict>()
            conflict.message shouldContain "Seerr"
            store.isEmpty() shouldBe true

            val replaced =
                service
                    .pair(
                        principal = admin,
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo-1",
                        command = PairServerCompanionPluginCommand(miruBaseUrl = "http://miru:8080", replaceExistingTracker = true),
                    ).shouldBeRight()
            replaced.status.issueTrackerPaired shouldBe true
            fake.snapshot.issueSettings?.activeTrackerConnectionId shouldBe "trk-miru-1"
        }

        test("refuses event push writes when env-managed and rolls back local endpoint + created tracker on upstream error") {
            val envFake = FakeCompanionCapability(readySnapshot(envManagedFields = listOf("miru_base_url")))
            val (envService, _, envStore) = buildFixture(companionCap = envFake)
            envService
                .pair(
                    principal = admin,
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    command = PairServerCompanionPluginCommand(miruBaseUrl = "http://miru:8080", configureEventPush = true),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            envStore.isEmpty() shouldBe true

            val failingFake = FakeCompanionCapability(readySnapshot())
            failingFake.updateEventPushFailure = MiruError.UpstreamUnavailable("silo", "Silo busy")
            val (failService, _, failStore) = buildFixture(companionCap = failingFake)
            failService
                .pair(
                    principal = admin,
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    command = PairServerCompanionPluginCommand(miruBaseUrl = "http://miru:8080"),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            failStore.isEmpty() shouldBe true
            failingFake.deletedTrackers shouldContainExactlyInAnyOrder listOf("trk-miru-1")
        }

        test("coexists cleanly with ServerInboundWebhookService SILO_V1 channels without cross-interference") {
            val companionFake = FakeCompanionCapability(readySnapshot())
            val webhookCap =
                mockk<ServerWebhookAutoConfigCapability> {
                    every { classifierKey } returns "silo"
                    every { authMode } returns InboundWebhookAuthMode.HMAC_SHA256
                    every { hmacScheme } returns InboundWebhookHmacScheme.SILO_V1
                    every { requiresHttpsUrl } returns true
                    coEvery { listRemoteWebhookChannels() } returns emptyList<RemoteWebhookChannelSummary>().right()
                    coEvery { createRemoteWebhookChannel(any()) } returns
                        CreatedRemoteWebhookChannel(
                            id = "silo-ch-1",
                            name = "Miru",
                            urlHost = "miru.example.com",
                            signingSecret = TestCredentials.token(prefix = "silo_wh", seed = "coexist"),
                        ).right()
                    coEvery { testRemoteWebhookChannel("silo-ch-1") } returns
                        RemoteWebhookTestResult(ok = true, httpStatus = 200).right()
                    coEvery { deleteRemoteWebhookChannel("silo-ch-1") } returns Unit.right()
                }
            val (companionService, webhookService, store) = buildFixture(companionCap = companionFake, webhookCap = webhookCap)

            // 1. Auto-configure native SILO_V1 server notification channel
            val channelRes =
                webhookService
                    .autoConfigure(
                        admin,
                        "silo",
                        "srv-silo-1",
                        AutoConfigureServerWebhookCommand(miruBaseUrl = "https://miru.example.com"),
                    ).shouldBeRight()
            // 2. Pair companion plugin on the same Silo server
            val companionRes =
                companionService
                    .pair(
                        admin,
                        "silo",
                        "srv-silo-1",
                        PairServerCompanionPluginCommand(miruBaseUrl = "http://miru:8080"),
                    ).shouldBeRight()

            store.size shouldBe 2
            webhookService.getStatus(admin, "silo", "srv-silo-1").shouldBeRight().endpoint?.id shouldBe channelRes.endpoint.id
            companionService.getStatus(admin, "silo", "srv-silo-1").shouldBeRight().endpoint?.id shouldBe companionRes.status.endpoint?.id

            // Removing server channel leaves companion endpoint untouched
            webhookService.removeConfiguredWebhook(admin, "silo", "srv-silo-1").shouldBeRight()
            store.size shouldBe 1
            companionService.getStatus(admin, "silo", "srv-silo-1").shouldBeRight().endpoint?.id shouldBe companionRes.status.endpoint?.id
            coVerify(exactly = 1) { webhookCap.deleteRemoteWebhookChannel("silo-ch-1") }

            // Disconnect cleanup removes companion pairing cleanly
            companionService.cleanupCompanionPairingForDisconnect("silo", "srv-silo-1")
            store.isEmpty() shouldBe true
        }

        test("gates trackerCapabilityAvailable and rejects configureIssueTracker when reportedIssuesEnabled is false") {
            val fake = FakeCompanionCapability(readySnapshot())
            val (service, _, store) = buildFixture(companionCap = fake, reportedIssuesEnabled = false)

            // Non-admin rejected cleanly
            service
                .pair(admin.copy(role = MiruRole.USER), "silo", "srv-silo-1", PairServerCompanionPluginCommand("http://miru:8080"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()

            // Status suppresses trackerCapabilityAvailable even when upstream plugin supports it
            val status = service.getStatus(admin, "silo", "srv-silo-1").shouldBeRight()
            status.trackerCapabilityAvailable shouldBe false

            // Pairing with configureIssueTracker=true fails with 409 Conflict without creating remote or local state
            service
                .pair(
                    admin,
                    "silo",
                    "srv-silo-1",
                    PairServerCompanionPluginCommand(
                        miruBaseUrl = "http://miru:8080",
                        configureIssueTracker = true,
                        configureEventPush = true,
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            store.isEmpty() shouldBe true
            fake.createdTrackers shouldBe emptyList()

            // Pairing event-push only succeeds and omits REPORTED_ISSUES from endpoint topics
            val paired =
                service
                    .pair(
                        admin,
                        "silo",
                        "srv-silo-1",
                        PairServerCompanionPluginCommand(
                            miruBaseUrl = "http://miru:8080",
                            configureIssueTracker = false,
                            configureEventPush = true,
                        ),
                    ).shouldBeRight()
            paired.status.eventPushPaired shouldBe true
            paired.status.issueTrackerPaired shouldBe false
            paired.status.endpoint?.allowedTopics shouldContainExactlyInAnyOrder
                listOf(InboundWebhookTopic.LIBRARY_CATALOG, InboundWebhookTopic.LIVE_SESSIONS)
            fake.createdTrackers shouldBe emptyList()

            // testPairing skips any pre-existing issue tracker when reportedIssuesEnabled=false
            val trackerOnlyFake = FakeCompanionCapability(readySnapshot())
            val sharedRepoPair = inMemoryInboundRepo()
            val (fullService, _, _) =
                buildFixture(
                    companionCap = trackerOnlyFake,
                    reportedIssuesEnabled = true,
                    repoPair = sharedRepoPair,
                )
            fullService
                .pair(
                    admin,
                    "silo",
                    "srv-silo-1",
                    PairServerCompanionPluginCommand(
                        miruBaseUrl = "http://miru:8080",
                        configureIssueTracker = true,
                        configureEventPush = false,
                        sendTest = false,
                    ),
                ).shouldBeRight()
            val (issuesOffService, _, _) =
                buildFixture(
                    companionCap = trackerOnlyFake,
                    reportedIssuesEnabled = false,
                    repoPair = sharedRepoPair,
                )
            issuesOffService
                .testPairing(admin, "silo", "srv-silo-1")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
        }
    })
