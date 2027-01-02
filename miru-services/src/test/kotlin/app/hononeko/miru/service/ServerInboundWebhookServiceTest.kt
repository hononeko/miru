package app.hononeko.miru.service

import app.hononeko.miru.adapter.CreatedRemoteWebhookChannel
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.RemoteWebhookChannelCreateRequest
import app.hononeko.miru.adapter.RemoteWebhookChannelSummary
import app.hononeko.miru.adapter.RemoteWebhookTestResult
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.ServerWebhookAutoConfigCapability
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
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
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.util.UUID

class ServerInboundWebhookServiceTest :
    FunSpec({
        val admin =
            MiruPrincipal(
                accountId = "admin-1",
                username = "admin",
                role = MiruRole.ADMIN,
                authSource = app.hononeko.miru.auth.AuthSource.SESSION_COOKIE,
            )
        val viewer = admin.copy(accountId = "viewer-1", username = "viewer", role = MiruRole.USER)
        val encryptionKey = TestCredentials.encryptionKey(seed = "server-inbound-autoconfig")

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

        fun inMemoryInboundRepo(): InboundWebhookRepository {
            val store = LinkedHashMap<String, InboundWebhookEndpointRecord>()
            return mockk(relaxed = true) {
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
        }

        fun buildFixture(
            remoteCapability: ServerWebhookAutoConfigCapability? = null,
            key: String? = encryptionKey,
            repo: InboundWebhookRepository = inMemoryInboundRepo(),
            fixedId: String = UUID.fromString("11111111-2222-3333-4444-555555555555").toString(),
            idSequence: (() -> String)? = null,
            scopedReadOnlyKey: Boolean = false,
            mediaRequestsEnabled: Boolean = true,
            reportedIssuesEnabled: Boolean = true,
        ): Pair<ServerInboundWebhookService, InboundWebhookService> {
            val serverRepo =
                mockk<MediaServerRepository> {
                    coEvery { findById("srv-silo-1") } returns siloServer.right()
                    coEvery { findById(neq("srv-silo-1")) } returns null.right()
                }
            val adapter =
                mockk<MediaServerAdapter> {
                    every { webhookAutoConfig } returns remoteCapability
                }
            val inboundService =
                InboundWebhookService(
                    repository = repo,
                    triggerSink = InboundTriggerSink { TriggerSubmissionResult.ACCEPTED },
                    encryptionKey = key,
                    classifiers = listOf(GenericInboundWebhookClassifier(), SiloInboundWebhookClassifier()),
                    idGenerator = idSequence ?: { fixedId },
                )
            val service =
                ServerInboundWebhookService(
                    mediaServerRepository = serverRepo,
                    adapterResolver = ServerAdapterResolver.of(adapterForServer = { if (it == "srv-silo-1") adapter else null }),
                    inboundWebhookService = inboundService,
                    isScopedReadOnlyKeyProvider = { _, _ -> scopedReadOnlyKey },
                    mediaRequestsEnabled = mediaRequestsEnabled,
                    reportedIssuesEnabled = reportedIssuesEnabled,
                )
            return service to inboundService
        }

        test("getStatus reports capability, encryption key state, and rejects non-admin") {
            val cap =
                mockk<ServerWebhookAutoConfigCapability> {
                    every { classifierKey } returns "silo"
                    every { authMode } returns InboundWebhookAuthMode.HMAC_SHA256
                    every { hmacScheme } returns InboundWebhookHmacScheme.SILO_V1
                    every { requiresHttpsUrl } returns true
                }
            val (service, _) = buildFixture(remoteCapability = cap)

            service.getStatus(viewer, "silo", "srv-silo-1").shouldBeLeft() shouldBe
                MiruError.Forbidden("Administrator role is required")

            val status = service.getStatus(admin, "silo", "srv-silo-1").shouldBeRight()
            status.supportsAutoConfig shouldBe true
            status.requiresHttpsUrl shouldBe true
            status.encryptionKeyConfigured shouldBe true
            status.classifierKey shouldBe "silo"
            status.endpoint shouldBe null
            status.managedRemotely shouldBe false

            service.getStatus(admin, "plex", "srv-silo-1").shouldBeLeft()
            service.getStatus(admin, "silo", "missing").shouldBeLeft()
        }

        test("autoConfigure creates remote channel, stores encrypted Silo HMAC endpoint, and runs test") {
            val createdRequests = mutableListOf<RemoteWebhookChannelCreateRequest>()
            val cap =
                mockk<ServerWebhookAutoConfigCapability> {
                    every { classifierKey } returns "silo"
                    every { authMode } returns InboundWebhookAuthMode.HMAC_SHA256
                    every { hmacScheme } returns InboundWebhookHmacScheme.SILO_V1
                    every { requiresHttpsUrl } returns true
                    coEvery { listRemoteWebhookChannels() } returns
                        listOf(
                            RemoteWebhookChannelSummary(
                                id = "existing-1",
                                name = "Miru",
                                urlHost = "old.example.com",
                                enabled = true,
                            ),
                        ).right()
                    coEvery { createRemoteWebhookChannel(any()) } answers {
                        val req = firstArg<RemoteWebhookChannelCreateRequest>()
                        createdRequests += req
                        CreatedRemoteWebhookChannel(
                            id = "silo-ch-42",
                            name = req.name,
                            urlHost = "miru.example.com",
                            signingSecret = "silo_secret_0123456789abcdef012345",
                        ).right()
                    }
                    coEvery { testRemoteWebhookChannel("silo-ch-42") } returns
                        RemoteWebhookTestResult(ok = true, httpStatus = 200, durationMs = 28L).right()
                }

            val (service, _) = buildFixture(remoteCapability = cap)
            val result =
                service
                    .autoConfigure(
                        principal = admin,
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo-1",
                        command =
                            AutoConfigureServerWebhookCommand(
                                miruBaseUrl = "https://miru.example.com/",
                                includeLibraryCatalog = true,
                                sendTest = true,
                            ),
                    ).shouldBeRight()

            createdRequests.single().name shouldBe "Miru (11111111)"
            createdRequests.single().url shouldBe
                "https://miru.example.com/api/v1/webhooks/inbound/11111111-2222-3333-4444-555555555555"
            createdRequests.single().notifyRequests shouldBe true
            createdRequests.single().notifyCatalog shouldBe true

            result.endpoint.classifierKey shouldBe "silo"
            result.endpoint.authMode shouldBe InboundWebhookAuthMode.HMAC_SHA256
            result.endpoint.hmacScheme shouldBe InboundWebhookHmacScheme.SILO_V1
            result.endpoint.externalWebhookId shouldBe "silo-ch-42"
            result.endpoint.receiverBaseUrl shouldBe "https://miru.example.com"
            result.endpoint.allowedTopics.shouldContainExactly(
                InboundWebhookTopic.LIBRARY_CATALOG,
                InboundWebhookTopic.MEDIA_REQUESTS,
                InboundWebhookTopic.REPORTED_ISSUES,
            )
            result.testResult?.ok shouldBe true
            result.testResult?.httpStatus shouldBe 200

            // Second autoConfigure fails with 409 Conflict
            service
                .autoConfigure(
                    principal = admin,
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    command = AutoConfigureServerWebhookCommand(miruBaseUrl = "https://miru.example.com"),
                ).shouldBeLeft()
                .let { it is MiruError.Conflict } shouldBe true
        }

        test("autoConfigure validates HTTPS URL, encryption key, and rolls back remote channel on DB failure") {
            val cap =
                mockk<ServerWebhookAutoConfigCapability> {
                    every { classifierKey } returns "silo"
                    every { authMode } returns InboundWebhookAuthMode.HMAC_SHA256
                    every { hmacScheme } returns InboundWebhookHmacScheme.SILO_V1
                    every { requiresHttpsUrl } returns true
                    coEvery { listRemoteWebhookChannels() } returns emptyList<RemoteWebhookChannelSummary>().right()
                    coEvery { createRemoteWebhookChannel(any()) } returns
                        CreatedRemoteWebhookChannel(
                            id = "silo-ch-rollback",
                            name = "Miru",
                            urlHost = "miru.example.com",
                            signingSecret = "silo_secret_0123456789abcdef012345",
                        ).right()
                    coEvery { deleteRemoteWebhookChannel("silo-ch-rollback") } returns Unit.right()
                }

            // Missing encryption key
            val (noKeyService, _) = buildFixture(remoteCapability = cap, key = null)
            val noKeyErr =
                noKeyService
                    .autoConfigure(
                        admin,
                        "silo",
                        "srv-silo-1",
                        AutoConfigureServerWebhookCommand("https://miru.example.com"),
                    ).shouldBeLeft()
            noKeyErr.message shouldContain "MIRU_ENCRYPTION_KEY"
            (noKeyErr as MiruError.ValidationError).fieldErrors shouldBe emptyMap()

            // Plain HTTP rejected for Silo
            val (service, _) = buildFixture(remoteCapability = cap)
            service
                .autoConfigure(
                    admin,
                    "silo",
                    "srv-silo-1",
                    AutoConfigureServerWebhookCommand("http://miru.local:8080"),
                ).shouldBeLeft()
                .message shouldContain "https://"

            // Overlong base URL (> 512 chars) rejected with ValidationError
            val overlongUrl = "https://miru.example.com/" + "a".repeat(500)
            service
                .autoConfigure(
                    admin,
                    "silo",
                    "srv-silo-1",
                    AutoConfigureServerWebhookCommand(overlongUrl),
                ).shouldBeLeft()
                .message shouldContain "512"

            // DB insert failure rolls back the remote channel in Silo
            val failingRepo =
                mockk<InboundWebhookRepository>(relaxed = true) {
                    coEvery { findBySource(any(), any()) } returns emptyList<InboundWebhookEndpointRecord>().right()
                    coEvery { insert(any()) } returns MiruError.PersistenceError("insert", "disk full").left()
                }
            val (failingService, _) = buildFixture(remoteCapability = cap, repo = failingRepo)
            failingService
                .autoConfigure(
                    admin,
                    "silo",
                    "srv-silo-1",
                    AutoConfigureServerWebhookCommand("https://miru.example.com"),
                ).shouldBeLeft()
            coVerify(exactly = 1) { cap.deleteRemoteWebhookChannel("silo-ch-rollback") }
        }

        test("test, rotateSecret, and remove handle remote success and best-effort remote delete warnings") {
            val cap =
                mockk<ServerWebhookAutoConfigCapability> {
                    every { classifierKey } returns "silo"
                    every { authMode } returns InboundWebhookAuthMode.HMAC_SHA256
                    every { hmacScheme } returns InboundWebhookHmacScheme.SILO_V1
                    every { requiresHttpsUrl } returns true
                    coEvery { listRemoteWebhookChannels() } returns emptyList<RemoteWebhookChannelSummary>().right()
                    coEvery { createRemoteWebhookChannel(any()) } returns
                        CreatedRemoteWebhookChannel(
                            id = "silo-ch-9",
                            name = "Miru",
                            urlHost = "miru.example.com",
                            signingSecret = "initial_silo_secret_0123456789abcd",
                        ).right()
                    coEvery { testRemoteWebhookChannel("silo-ch-9") } returns
                        RemoteWebhookTestResult(ok = true, httpStatus = 200, durationMs = 19L).right()
                    coEvery { rotateRemoteWebhookSecret("silo-ch-9") } returns
                        "rotated_silo_secret_9876543210wxyz".right()
                    coEvery { deleteRemoteWebhookChannel("silo-ch-9") } returns
                        MiruError.UpstreamUnavailable(provider = "silo", message = "Silo unreachable").left()
                }

            val (service, _) = buildFixture(remoteCapability = cap)
            service
                .autoConfigure(
                    admin,
                    "silo",
                    "srv-silo-1",
                    AutoConfigureServerWebhookCommand("https://miru.example.com", sendTest = false),
                ).shouldBeRight()

            val tested = service.testConfiguredWebhook(admin, "silo", "srv-silo-1").shouldBeRight()
            tested.testResult.ok shouldBe true

            val rotated = service.rotateConfiguredWebhookSecret(admin, "silo", "srv-silo-1").shouldBeRight()
            rotated.secretPrefix shouldBe "rotated_silo"

            val removed = service.removeConfiguredWebhook(admin, "silo", "srv-silo-1").shouldBeRight()
            removed.removed shouldBe true
            removed.remoteCleanupWarning!! shouldContain "Silo unreachable"

            service.getStatus(admin, "silo", "srv-silo-1").shouldBeRight().endpoint shouldBe null
        }

        test("reconfigure updates endpoint in place preserving endpointId, cleans old remote channel, and disconnect cleans up") {
            val cap =
                mockk<ServerWebhookAutoConfigCapability> {
                    every { classifierKey } returns "silo"
                    every { authMode } returns InboundWebhookAuthMode.HMAC_SHA256
                    every { hmacScheme } returns InboundWebhookHmacScheme.SILO_V1
                    every { requiresHttpsUrl } returns true
                    coEvery { listRemoteWebhookChannels() } returns emptyList<RemoteWebhookChannelSummary>().right()
                    coEvery { createRemoteWebhookChannel(any()) } returnsMany
                        listOf(
                            CreatedRemoteWebhookChannel(
                                id = "silo-ch-old",
                                name = "Miru",
                                urlHost = "old.example.com",
                                signingSecret = "old_silo_secret_0123456789abcdef",
                            ).right(),
                            CreatedRemoteWebhookChannel(
                                id = "silo-ch-new",
                                name = "Miru (11111111)",
                                urlHost = "new.example.com",
                                signingSecret = "new_silo_secret_0123456789abcdef",
                            ).right(),
                        )
                    coEvery { deleteRemoteWebhookChannel("silo-ch-old") } returns Unit.right()
                    coEvery { deleteRemoteWebhookChannel("silo-ch-new") } returns Unit.right()
                    coEvery { testRemoteWebhookChannel("silo-ch-new") } returns
                        RemoteWebhookTestResult(ok = true, httpStatus = 200, durationMs = 15L).right()
                }

            val (service, _) = buildFixture(remoteCapability = cap, scopedReadOnlyKey = true)
            service.getStatus(admin, "silo", "srv-silo-1").shouldBeRight().scopedReadOnlyKey shouldBe true

            service
                .autoConfigure(
                    admin,
                    "silo",
                    "srv-silo-1",
                    AutoConfigureServerWebhookCommand("https://old.example.com", includeLibraryCatalog = false, sendTest = false),
                ).shouldBeRight()

            val reconfigured =
                service
                    .reconfigure(
                        admin,
                        "silo",
                        "srv-silo-1",
                        AutoConfigureServerWebhookCommand("https://new.example.com", includeLibraryCatalog = true, sendTest = true),
                    ).shouldBeRight()

            // Endpoint ID stays stable so inbound_webhook_receipts are never cascaded/deleted
            reconfigured.endpoint.id shouldBe "11111111-2222-3333-4444-555555555555"
            reconfigured.endpoint.externalWebhookId shouldBe "silo-ch-new"
            reconfigured.endpoint.receiverBaseUrl shouldBe "https://new.example.com"
            reconfigured.endpoint.secretPrefix shouldBe "new_silo_sec"
            reconfigured.endpoint.allowedTopics.shouldContainExactly(
                InboundWebhookTopic.LIBRARY_CATALOG,
                InboundWebhookTopic.MEDIA_REQUESTS,
                InboundWebhookTopic.REPORTED_ISSUES,
            )
            reconfigured.testResult?.ok shouldBe true
            coVerify(exactly = 1) { cap.deleteRemoteWebhookChannel("silo-ch-old") }

            // Server disconnect cleans up both the remote channel and local auto-configured endpoint
            service.cleanupAutoConfiguredWebhooksForDisconnect("silo", "srv-silo-1")
            coVerify(exactly = 1) { cap.deleteRemoteWebhookChannel("silo-ch-new") }
            service.getStatus(admin, "silo", "srv-silo-1").shouldBeRight().endpoint shouldBe null
        }

        test("respects mediaRequestsEnabled and reportedIssuesEnabled flags on autoConfigure and rejects empty topic set with 409") {
            val capturedRequests = mutableListOf<app.hononeko.miru.adapter.RemoteWebhookChannelCreateRequest>()
            val cap =
                mockk<ServerWebhookAutoConfigCapability> {
                    every { classifierKey } returns "silo"
                    every { authMode } returns InboundWebhookAuthMode.HMAC_SHA256
                    every { hmacScheme } returns InboundWebhookHmacScheme.SILO_V1
                    every { requiresHttpsUrl } returns true
                    coEvery { listRemoteWebhookChannels() } returns emptyList<RemoteWebhookChannelSummary>().right()
                    coEvery { createRemoteWebhookChannel(any()) } answers {
                        capturedRequests += firstArg<app.hononeko.miru.adapter.RemoteWebhookChannelCreateRequest>()
                        CreatedRemoteWebhookChannel(
                            id = "silo-ch-gated-${capturedRequests.size}",
                            name = "Miru",
                            urlHost = "miru.example.com",
                            signingSecret = "gated_silo_secret_0123456789abcd",
                        ).right()
                    }
                    coEvery { deleteRemoteWebhookChannel(any()) } returns Unit.right()
                }

            val (issuesOnlyService, _) =
                buildFixture(
                    remoteCapability = cap,
                    mediaRequestsEnabled = false,
                    reportedIssuesEnabled = true,
                )
            // Silo server channels only emit requests/catalog (issues use Companion Plugin),
            // so requests=false & includeLibraryCatalog=false must fail closed with 409 instead of
            // creating a dead zero-event channel on Silo.
            issuesOnlyService
                .autoConfigure(
                    admin,
                    "silo",
                    "srv-silo-1",
                    AutoConfigureServerWebhookCommand("https://miru.example.com", includeLibraryCatalog = false, sendTest = false),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            capturedRequests shouldBe emptyList()

            val issuesWithCatalog =
                issuesOnlyService
                    .autoConfigure(
                        admin,
                        "silo",
                        "srv-silo-1",
                        AutoConfigureServerWebhookCommand("https://miru.example.com", includeLibraryCatalog = true, sendTest = false),
                    ).shouldBeRight()
            issuesWithCatalog.endpoint.allowedTopics.shouldContainExactly(InboundWebhookTopic.LIBRARY_CATALOG)
            capturedRequests.last().notifyRequests shouldBe false
            capturedRequests.last().notifyCatalog shouldBe true

            val (neitherService, _) =
                buildFixture(
                    remoteCapability = cap,
                    mediaRequestsEnabled = false,
                    reportedIssuesEnabled = false,
                )
            neitherService
                .autoConfigure(
                    admin,
                    "silo",
                    "srv-silo-1",
                    AutoConfigureServerWebhookCommand("https://miru.example.com", includeLibraryCatalog = false, sendTest = false),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            val catalogOnly =
                neitherService
                    .autoConfigure(
                        admin,
                        "silo",
                        "srv-silo-1",
                        AutoConfigureServerWebhookCommand("https://miru.example.com", includeLibraryCatalog = true, sendTest = false),
                    ).shouldBeRight()
            catalogOnly.endpoint.allowedTopics.shouldContainExactly(InboundWebhookTopic.LIBRARY_CATALOG)
            capturedRequests.last().notifyRequests shouldBe false
        }
    })
