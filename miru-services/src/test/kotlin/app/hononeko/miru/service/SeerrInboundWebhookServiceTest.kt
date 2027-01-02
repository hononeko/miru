package app.hononeko.miru.service

import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.integration.DeclaredExternalIntegration
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.integration.SeerrConfigJson
import app.hononeko.miru.integration.SeerrConfigSettings
import app.hononeko.miru.integration.SeerrNotificationTypeFlags
import app.hononeko.miru.integration.SeerrWebhookAgentSettings
import app.hononeko.miru.integration.SeerrWebhookCustomHeader
import app.hononeko.miru.integration.SeerrWebhookSettingsPort
import app.hononeko.miru.integration.SeerrWebhookTestResult
import kotlinx.coroutines.CancellationException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.string.shouldNotContain
import app.hononeko.miru.persistence.model.ExternalIntegrationRecord
import app.hononeko.miru.persistence.model.InboundWebhookEndpointRecord
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository
import app.hononeko.miru.persistence.repository.InboundWebhookRepository
import app.hononeko.miru.webhook.inbound.InboundTriggerSink
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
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
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.util.UUID

class SeerrInboundWebhookServiceTest :
    FunSpec({
        val admin =
            MiruPrincipal(
                accountId = "admin-1",
                username = "admin",
                role = MiruRole.ADMIN,
                authSource = AuthSource.SESSION_COOKIE,
            )
        val viewer = admin.copy(accountId = "viewer-1", username = "viewer", role = MiruRole.USER)
        val seerrApiKey = TestCredentials.apiKey(prefix = "seerr", seed = "seerr-inbound-svc")
        val fixedEndpointId = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee").toString()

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
            configured: Boolean = true,
            requestsEnabled: Boolean = true,
            issuesEnabled: Boolean = true,
            envMediaRequestsEnabled: Boolean = true,
            envReportedIssuesEnabled: Boolean = true,
            envManaged: Boolean = false,
            remotePort: SeerrWebhookSettingsPort = mockk(relaxed = true),
            inboundRepo: InboundWebhookRepository = inMemoryInboundRepo(),
        ): Pair<SeerrInboundWebhookService, InboundWebhookService> {
            val configJson =
                SeerrConfigJson.serialize(
                    SeerrConfigSettings(
                        externalUrl = null,
                        showExternalUrlToViewers = false,
                        requestsEnabled = requestsEnabled,
                        issuesEnabled = issuesEnabled,
                    ),
                )
            val externalRepo =
                mockk<ExternalIntegrationRepository> {
                    coEvery { findByType(IntegrationType.SEERR) } returns null.right()
                }
            val externalService =
                if (envManaged) {
                    ExternalIntegrationService(
                        repository = externalRepo,
                        encryptionKey = null,
                        declaredIntegrations =
                            mapOf(
                                IntegrationType.SEERR to
                                    DeclaredExternalIntegration(
                                        type = IntegrationType.SEERR,
                                        baseUrl = "http://seerr-env.local:5055",
                                        secret = seerrApiKey,
                                        enabled = requestsEnabled || issuesEnabled,
                                        configJson = configJson,
                                    ),
                            ),
                        validateSsrfDns = false,
                    )
                } else {
                    val encKey = TestCredentials.encryptionKey(seed = "seerr-ext-repo-enc")
                    if (configured) {
                        val encrypted =
                            CredentialCrypto
                                .encrypt(
                                    plaintext = seerrApiKey,
                                    encryptionKey = encKey,
                                    purpose = CredentialPurpose.EXTERNAL_INTEGRATION_SECRET,
                                    recordId = "seerr-inst-1",
                                ).shouldBeRight()
                        val record =
                            ExternalIntegrationRecord(
                                id = "seerr-inst-1",
                                integrationType = IntegrationType.SEERR,
                                baseUrl = "http://seerr.local:5055",
                                encryptedSecret = encrypted,
                                enabled = requestsEnabled || issuesEnabled,
                                configJson = configJson,
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            )
                        coEvery { externalRepo.findByType(IntegrationType.SEERR) } returns record.right()
                    }
                    ExternalIntegrationService(
                        repository = externalRepo,
                        encryptionKey = encKey,
                        validateSsrfDns = false,
                    )
                }

            // Explicitly pass encryptionKey = null to prove Seerr BEARER_TOKEN works without MIRU_ENCRYPTION_KEY!
            val inboundService =
                InboundWebhookService(
                    repository = inboundRepo,
                    triggerSink = InboundTriggerSink { TriggerSubmissionResult.ACCEPTED },
                    encryptionKey = null,
                    classifiers = listOf(GenericInboundWebhookClassifier(), SeerrInboundWebhookClassifier()),
                    idGenerator = { fixedEndpointId },
                )
            val service =
                SeerrInboundWebhookService(
                    externalIntegrationService = externalService,
                    seerrWebhookClient = remotePort,
                    inboundWebhookService = inboundService,
                    mediaRequestsEnabled = envMediaRequestsEnabled,
                    reportedIssuesEnabled = envReportedIssuesEnabled,
                )
            return service to inboundService
        }

        test("getStatus rejects non-admin, handles unconfigured Seerr, and reports remote probe state") {
            val remotePort =
                mockk<SeerrWebhookSettingsPort> {
                    coEvery { getWebhookSettings("http://seerr.local:5055", seerrApiKey) } returns
                        SeerrWebhookAgentSettings(
                            enabled = true,
                            webhookUrl = "https://discord.com/api/webhooks/123456/super-secret-token?wait=true",
                        ).right()
                }
            val (service, _) = buildFixture(remotePort = remotePort)

            service.getStatus(viewer).shouldBeLeft() shouldBe MiruError.Forbidden("Administrator role is required")

            val (unconfService, _) = buildFixture(configured = false)
            unconfService.getStatus(admin).shouldBeRight().configured shouldBe false

            val status = service.getStatus(admin).shouldBeRight()
            status.configured shouldBe true
            status.seerrInstanceId shouldBe "seerr-inst-1"
            status.requestsEnabled shouldBe true
            status.issuesEnabled shouldBe true
            status.endpoint shouldBe null
            status.remoteEnabled shouldBe true
            status.remoteConfigured shouldBe true
            status.remoteMatchesMiru shouldBe false
            status.remoteUrlHost shouldBe "discord.com"
            status.remoteProbeError shouldBe null
        }

        test("getStatus captures remoteProbeError cleanly when Seerr is offline") {
            val remotePort =
                mockk<SeerrWebhookSettingsPort> {
                    coEvery { getWebhookSettings(any(), any()) } returns
                        MiruError.UpstreamUnavailable(provider = "seerr", message = "Connection refused").left()
                }
            val (service, _) = buildFixture(remotePort = remotePort)

            val status = service.getStatus(admin).shouldBeRight()
            status.configured shouldBe true
            status.remoteProbeError shouldBe "Connection refused"
            status.remoteEnabled shouldBe null
        }

        test("autoConfigure works without MIRU_ENCRYPTION_KEY for env-managed Seerr with HTTP base URL") {
            var pushedSettings: SeerrWebhookAgentSettings? = null
            val remotePort =
                mockk<SeerrWebhookSettingsPort> {
                    coEvery { getWebhookSettings("http://seerr-env.local:5055", seerrApiKey) } returns
                        SeerrWebhookAgentSettings(enabled = false).right()
                    coEvery { updateWebhookSettings("http://seerr-env.local:5055", seerrApiKey, any()) } answers {
                        val settings = thirdArg<SeerrWebhookAgentSettings>()
                        pushedSettings = settings
                        settings.right()
                    }
                    coEvery { testWebhookSettings("http://seerr-env.local:5055", seerrApiKey, any()) } returns
                        SeerrWebhookTestResult(ok = true, message = "Delivered").right()
                }
            val (service, _) = buildFixture(envManaged = true, requestsEnabled = true, issuesEnabled = false, remotePort = remotePort)

            val result =
                service
                    .autoConfigure(
                        principal = admin,
                        command = AutoConfigureSeerrWebhookCommand(miruBaseUrl = "http://miru.media:8080/", sendTest = true),
                    ).shouldBeRight()

            result.endpoint.id shouldBe fixedEndpointId
            result.endpoint.classifierKey shouldBe "seerr"
            result.endpoint.authMode shouldBe InboundWebhookAuthMode.BEARER_TOKEN
            result.endpoint.receiverBaseUrl shouldBe "http://miru.media:8080"
            result.endpoint.allowedTopics.shouldContainExactly(InboundWebhookTopic.MEDIA_REQUESTS)
            result.testResult?.ok shouldBe true
            result.testError shouldBe null

            val pushed = pushedSettings!!
            pushed.enabled shouldBe true
            pushed.types shouldBe SeerrNotificationTypeFlags.ALL_REQUEST_EVENTS
            pushed.webhookUrl shouldBe "http://miru.media:8080/api/v1/webhooks/inbound/$fixedEndpointId"
            pushed.authHeader shouldStartWith "Bearer "
            pushed.jsonPayload shouldBe MIRU_SEERR_WEBHOOK_JSON_TEMPLATE
            pushed.supportVariables shouldBe false

            // Second autoConfigure returns Conflict
            service
                .autoConfigure(admin, AutoConfigureSeerrWebhookCommand("http://miru.media:8080"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
        }

        test("autoConfigure refuses overwriting an active non-Miru webhook unless overwriteExisting is true") {
            val remotePort =
                mockk<SeerrWebhookSettingsPort> {
                    coEvery { getWebhookSettings(any(), any()) } returns
                        SeerrWebhookAgentSettings(
                            enabled = true,
                            webhookUrl = "https://hooks.slack.com:8443/services/T0/B0/secret",
                        ).right()
                    coEvery { updateWebhookSettings(any(), any(), any()) } answers { thirdArg<SeerrWebhookAgentSettings>().right() }
                }
            val (service, _) = buildFixture(remotePort = remotePort)

            val conflict =
                service
                    .autoConfigure(
                        admin,
                        AutoConfigureSeerrWebhookCommand("https://miru.example.com", overwriteExisting = false, sendTest = false),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Conflict>()
            conflict.message shouldContain "hooks.slack.com:8443"

            val allowed =
                service
                    .autoConfigure(
                        admin,
                        AutoConfigureSeerrWebhookCommand("https://miru.example.com", overwriteExisting = true, sendTest = false),
                    ).shouldBeRight()
            allowed.endpoint.id shouldBe fixedEndpointId
        }

        test("autoConfigure validates miruBaseUrl and rolls back local endpoint if Seerr rejects update") {
            val remotePort =
                mockk<SeerrWebhookSettingsPort> {
                    coEvery { getWebhookSettings(any(), any()) } returns SeerrWebhookAgentSettings(enabled = false).right()
                    coEvery { updateWebhookSettings(any(), any(), any()) } returns
                        MiruError.UpstreamUnavailable(provider = "seerr", message = "Seerr 502").left()
                }
            val (service, _) = buildFixture(remotePort = remotePort)

            for (badUrl in listOf(
                "",
                "ftp://miru.local",
                "http://miru.local?foo=bar",
                "https://user:pass@miru.local",
                "https://miru.local/" + "a".repeat(520),
                "not a url :::",
            )) {
                service
                    .autoConfigure(admin, AutoConfigureSeerrWebhookCommand(badUrl))
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            }

            service
                .autoConfigure(admin, AutoConfigureSeerrWebhookCommand("https://miru.example.com"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()

            // Rollback must have removed the local endpoint so getStatus reports endpoint = null
            service.getStatus(admin).shouldBeRight().endpoint shouldBe null
        }

        test("reconfigure preserves endpoint ID, updates URL and secret, and rolls back snapshot on remote failure") {
            var currentRemote = SeerrWebhookAgentSettings(enabled = false)
            var failNextUpdate = false
            val remotePort =
                mockk<SeerrWebhookSettingsPort> {
                    coEvery { getWebhookSettings(any(), any()) } answers { currentRemote.right() }
                    coEvery { updateWebhookSettings(any(), any(), any()) } answers {
                        if (failNextUpdate) {
                            MiruError.UpstreamUnavailable(provider = "seerr", message = "Seerr write failed").left()
                        } else {
                            currentRemote = thirdArg()
                            currentRemote.right()
                        }
                    }
                    coEvery { testWebhookSettings(any(), any(), any()) } returns
                        MiruError.UpstreamUnavailable(provider = "seerr", message = "Timeout during test").left()
                }
            val (service, _) = buildFixture(remotePort = remotePort)

            val initial =
                service
                    .autoConfigure(
                        admin,
                        AutoConfigureSeerrWebhookCommand("http://miru-old:8080", sendTest = false),
                    ).shouldBeRight()
            val originalPrefix = initial.endpoint.secretPrefix

            // Remote failure rolls back to original URL & secretPrefix
            failNextUpdate = true
            service
                .reconfigure(admin, AutoConfigureSeerrWebhookCommand("https://miru-new.example.com", sendTest = false))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()

            val afterRollback = service.getStatus(admin).shouldBeRight()
            afterRollback.endpoint!!.receiverBaseUrl shouldBe "http://miru-old:8080"
            afterRollback.endpoint.secretPrefix shouldBe originalPrefix

            // Successful reconfigure updates URL & records non-fatal testError when test fails
            failNextUpdate = false
            val updated =
                service
                    .reconfigure(admin, AutoConfigureSeerrWebhookCommand("https://miru-new.example.com", sendTest = true))
                    .shouldBeRight()
            updated.endpoint.id shouldBe fixedEndpointId
            updated.endpoint.receiverBaseUrl shouldBe "https://miru-new.example.com"
            updated.testResult shouldBe null
            updated.testError shouldBe "Timeout during test"
        }

        test("test and rotateSecret guard against remote webhook drift and roll back secret on remote error") {
            var currentRemote = SeerrWebhookAgentSettings(enabled = false)
            var failUpdate = false
            val remotePort =
                mockk<SeerrWebhookSettingsPort> {
                    coEvery { getWebhookSettings(any(), any()) } answers { currentRemote.right() }
                    coEvery { updateWebhookSettings(any(), any(), any()) } answers {
                        if (failUpdate) {
                            MiruError.UpstreamUnavailable(provider = "seerr", message = "Write rejected").left()
                        } else {
                            currentRemote = thirdArg()
                            currentRemote.right()
                        }
                    }
                    coEvery { testWebhookSettings(any(), any(), any()) } returns
                        SeerrWebhookTestResult(ok = true, message = "OK").right()
                }
            val (service, _) = buildFixture(remotePort = remotePort)

            service
                .autoConfigure(admin, AutoConfigureSeerrWebhookCommand("http://miru:8080", sendTest = false))
                .shouldBeRight()

            val tested = service.testConfiguredWebhook(admin).shouldBeRight()
            tested.testResult.ok shouldBe true

            val rotated = service.rotateConfiguredWebhookSecret(admin).shouldBeRight()
            currentRemote.authHeader shouldStartWith "Bearer ${rotated.secretPrefix}"

            // Remote failure during rotation restores previous secretPrefix
            failUpdate = true
            service.rotateConfiguredWebhookSecret(admin).shouldBeLeft()
            service.getStatus(admin).shouldBeRight().endpoint!!.secretPrefix shouldBe rotated.secretPrefix
            failUpdate = false

            // Drift: someone pointed Seerr to another webhook -> both test and rotate refuse with 409 Conflict
            currentRemote = currentRemote.copy(webhookUrl = "https://other.example.com/hook")
            service.testConfiguredWebhook(admin).shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
            service.rotateConfiguredWebhookSecret(admin).shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
        }

        test("remove and cleanupForSeerrRemoval disable Seerr webhook only when pointing to Miru") {
            var currentRemote = SeerrWebhookAgentSettings(enabled = false)
            val remotePort =
                mockk<SeerrWebhookSettingsPort> {
                    coEvery { getWebhookSettings(any(), any()) } answers { currentRemote.right() }
                    coEvery { updateWebhookSettings(any(), any(), any()) } answers {
                        currentRemote = thirdArg()
                        currentRemote.right()
                    }
                }
            val (service, _) = buildFixture(remotePort = remotePort)

            // Case 1: Seerr points to Miru -> remove disables Seerr webhook with valid JSON payload
            service
                .autoConfigure(admin, AutoConfigureSeerrWebhookCommand("http://miru:8080", sendTest = false))
                .shouldBeRight()
            val removed = service.removeConfiguredWebhook(admin).shouldBeRight()
            removed.removed shouldBe true
            removed.remoteCleanupWarning shouldBe null
            currentRemote.enabled shouldBe false
            currentRemote.webhookUrl shouldBe ""
            currentRemote.authHeader shouldBe ""
            currentRemote.jsonPayload.isNotBlank() shouldBe true

            // Case 2: Seerr was pointed elsewhere -> remove deletes local row WITHOUT touching Seerr
            service
                .autoConfigure(admin, AutoConfigureSeerrWebhookCommand("http://miru:8080", sendTest = false))
                .shouldBeRight()
            val thirdPartyRemote =
                SeerrWebhookAgentSettings(
                    enabled = true,
                    webhookUrl = "https://discord.com/api/webhooks/1/2",
                    authHeader = "keep-me",
                    jsonPayload = """{"content":"hi"}""",
                )
            currentRemote = thirdPartyRemote
            val removedDrifted = service.removeConfiguredWebhook(admin).shouldBeRight()
            removedDrifted.removed shouldBe true
            removedDrifted.remoteCleanupWarning shouldBe null
            currentRemote shouldBe thirdPartyRemote

            // Case 3: cleanupForSeerrRemoval disables Seerr webhook when matching and deletes local endpoint
            service
                .autoConfigure(
                    admin,
                    AutoConfigureSeerrWebhookCommand("http://miru:8080", overwriteExisting = true, sendTest = false),
                ).shouldBeRight()
            service.cleanupForSeerrRemoval()
            currentRemote.enabled shouldBe false
            service.getStatus(admin).shouldBeRight().endpoint shouldBe null
        }

        test("remove returns remoteCleanupWarning when Seerr is unreachable while still deleting local row") {
            var online = true
            val remotePort =
                mockk<SeerrWebhookSettingsPort> {
                    coEvery { getWebhookSettings(any(), any()) } answers {
                        if (online) {
                            SeerrWebhookAgentSettings(enabled = false).right()
                        } else {
                            MiruError.UpstreamUnavailable(provider = "seerr", message = "Seerr offline").left()
                        }
                    }
                    coEvery { updateWebhookSettings(any(), any(), any()) } answers { thirdArg<SeerrWebhookAgentSettings>().right() }
                }
            val (service, _) = buildFixture(remotePort = remotePort)

            service
                .autoConfigure(admin, AutoConfigureSeerrWebhookCommand("http://miru:8080", sendTest = false))
                .shouldBeRight()
            online = false

            val removed = service.removeConfiguredWebhook(admin).shouldBeRight()
            removed.removed shouldBe true
            removed.remoteCleanupWarning!! shouldContain "Seerr offline"
            coVerify(exactly = 1) { remotePort.updateWebhookSettings(any(), any(), any()) }
        }

        test("seerrWebhookTargetsMiruEndpoint and extractSafeRemoteHost enforce origin, rawPath, and scheme safety") {
            seerrWebhookTargetsMiruEndpoint(
                remoteWebhookUrl = "https://miru.example.com/subpath/api/v1/webhooks/inbound/$fixedEndpointId/",
                endpointId = fixedEndpointId,
                expectedBaseUrl = "https://miru.example.com/subpath",
            ) shouldBe true
            // Default port normalization (443 == omitted)
            seerrWebhookTargetsMiruEndpoint(
                remoteWebhookUrl = "https://miru.example.com:443/api/v1/webhooks/inbound/$fixedEndpointId",
                endpointId = fixedEndpointId,
                expectedBaseUrl = "https://miru.example.com",
            ) shouldBe true
            // Different host/origin with same endpoint ID must be REJECTED (prevents token exfiltration & cross-env hijack)
            seerrWebhookTargetsMiruEndpoint(
                remoteWebhookUrl = "https://attacker.example/api/v1/webhooks/inbound/$fixedEndpointId",
                endpointId = fixedEndpointId,
                expectedBaseUrl = "https://miru.example.com",
            ) shouldBe false
            // Encoded %2F path traversal, query params, userinfo, and non-HTTP schemes rejected
            seerrWebhookTargetsMiruEndpoint(
                remoteWebhookUrl = "https://miru.example.com/%2Fapi%2Fv1%2Fwebhooks%2Finbound%2F$fixedEndpointId",
                endpointId = fixedEndpointId,
                expectedBaseUrl = null,
            ) shouldBe false
            seerrWebhookTargetsMiruEndpoint(
                remoteWebhookUrl = "https://miru.example.com/api/v1/webhooks/inbound/$fixedEndpointId?leak=1",
                endpointId = fixedEndpointId,
                expectedBaseUrl = "https://miru.example.com",
            ) shouldBe false
            seerrWebhookTargetsMiruEndpoint(
                remoteWebhookUrl = "ftp://miru.example.com/api/v1/webhooks/inbound/$fixedEndpointId",
                endpointId = fixedEndpointId,
            ) shouldBe false
            seerrWebhookTargetsMiruEndpoint("", fixedEndpointId) shouldBe false
            seerrWebhookTargetsMiruEndpoint("not a uri", fixedEndpointId) shouldBe false

            extractSafeRemoteHost("https://user:pass@hooks.example.com:8443/secret/path?token=xyz") shouldBe
                "hooks.example.com:8443"
            extractSafeRemoteHost("http://miru.local/api/v1/webhooks/inbound/1") shouldBe "miru.local"
            extractSafeRemoteHost("file://etc/passwd") shouldBe null
            extractSafeRemoteHost("") shouldBe null
            extractSafeRemoteHost(":::bad") shouldBe null
        }

        test("detects remote types bitmask drift, scrubs URL paths in probe errors, and surfaces decrypt errors") {
            val remotePort =
                mockk<SeerrWebhookSettingsPort> {
                    coEvery { getWebhookSettings(any(), any()) } returnsMany
                        listOf(
                            SeerrWebhookAgentSettings(enabled = false).right(),
                            SeerrWebhookAgentSettings(
                                enabled = true,
                                types = SeerrNotificationTypeFlags.ALL_REQUEST_EVENTS, // missing issue flags!
                                webhookUrl = "http://miru:8080/api/v1/webhooks/inbound/$fixedEndpointId",
                            ).right(),
                            MiruError
                                .UpstreamUnavailable(
                                    provider = "seerr",
                                    message = "Failed calling https://discord.com/api/webhooks/1/SECRET_TOKEN",
                                ).left(),
                        )
                    coEvery { updateWebhookSettings(any(), any(), any()) } answers { thirdArg<SeerrWebhookAgentSettings>().right() }
                }
            val (service, _) = buildFixture(requestsEnabled = true, issuesEnabled = true, remotePort = remotePort)
            service.autoConfigure(admin, AutoConfigureSeerrWebhookCommand("http://miru:8080", sendTest = false)).shouldBeRight()

            // Remote bitmask is missing issue events -> topicsOutOfSync must be true
            val driftStatus = service.getStatus(admin).shouldBeRight()
            driftStatus.remoteMatchesMiru shouldBe true
            driftStatus.topicsOutOfSync shouldBe true

            // Probe error scrubs secret URL path
            val errStatus = service.getStatus(admin).shouldBeRight()
            errStatus.managedRemotely shouldBe false
            val probeErr = errStatus.remoteProbeError!!
            probeErr shouldContain "discord.com/***"
            probeErr shouldNotContain "SECRET_TOKEN"
        }

        test("preserves customHeaders on reconfigure, enabled on rotate, and handles timeout/cancel and non-Bearer guard") {
            var currentRemote = SeerrWebhookAgentSettings(enabled = false)
            var nextUpdateBehavior: String = "ok"
            val remotePort =
                mockk<SeerrWebhookSettingsPort> {
                    coEvery { getWebhookSettings(any(), any()) } answers { currentRemote.right() }
                    coEvery { updateWebhookSettings(any(), any(), any()) } answers {
                        val incoming = thirdArg<SeerrWebhookAgentSettings>()
                        when (nextUpdateBehavior) {
                            "timeout-persisted" -> {
                                // Remote actually persisted before response dropped!
                                currentRemote = incoming
                                MiruError
                                    .UpstreamUnavailable(
                                        provider = "seerr",
                                        message = "Read timed out",
                                        reason = UpstreamFailureReason.TIMEOUT,
                                    ).left()
                            }
                            "cancel" -> throw CancellationException("client disconnected")
                            else -> {
                                currentRemote = incoming
                                incoming.right()
                            }
                        }
                    }
                    coEvery { testWebhookSettings(any(), any(), any()) } returns
                        SeerrWebhookTestResult(ok = true, message = "Delivered").right()
                }
            val (service, inboundService) = buildFixture(remotePort = remotePort)

            // 1. Timeout where remote actually persisted -> confirmed applied without split-brain rollback
            nextUpdateBehavior = "timeout-persisted"
            service
                .autoConfigure(admin, AutoConfigureSeerrWebhookCommand("http://miru:8080", sendTest = false))
                .shouldBeRight()
            nextUpdateBehavior = "ok"

            // 2. Reconfigure preserves non-Authorization customHeaders (e.g. CF-Access) and strips conflicting Authorization header
            currentRemote =
                currentRemote.copy(
                    enabled = false,
                    customHeaders =
                        listOf(
                            SeerrWebhookCustomHeader("CF-Access-Client-Id", "id-1"),
                            SeerrWebhookCustomHeader("Authorization", "stale-conflict"),
                        ),
                )
            // Testing while remote is disabled appends diagnostic note
            val disabledTest = service.testConfiguredWebhook(admin).shouldBeRight()
            disabledTest.testResult.message!! shouldContain "disabled upstream"

            // Rotating preserves remote.enabled = false and strips conflicting Authorization customHeader
            service.rotateConfiguredWebhookSecret(admin).shouldBeRight()
            currentRemote.enabled shouldBe false
            currentRemote.customHeaders.map { it.key } shouldBe listOf("CF-Access-Client-Id")

            // Cancellation during reconfigure rolls back local secretPrefix atomically
            val prefixBeforeCancel = service.getStatus(admin).shouldBeRight().endpoint!!.secretPrefix
            nextUpdateBehavior = "cancel"
            shouldThrow<CancellationException> {
                service.reconfigure(admin, AutoConfigureSeerrWebhookCommand("https://miru-cancelled.example", sendTest = false))
            }
            nextUpdateBehavior = "ok"
            service.getStatus(admin).shouldBeRight().endpoint!!.secretPrefix shouldBe prefixBeforeCancel

            // Reconfigure succeeds and preserves CF-Access custom header
            service.reconfigure(admin, AutoConfigureSeerrWebhookCommand("http://miru:8080", sendTest = false)).shouldBeRight()
            currentRemote.customHeaders.map { it.key } shouldBe listOf("CF-Access-Client-Id")

            // 3. Remove then insert manual HEADER_TOKEN endpoint -> reconfigure/test/rotate reject with 409 Conflict
            service.removeConfiguredWebhook(admin).shouldBeRight()
            currentRemote.types shouldBe 0
            currentRemote.jsonPayload shouldBe "{}"

            inboundService
                .createEndpoint(
                    principal = admin,
                    command =
                        CreateInboundWebhookCommand(
                            name = "Manual Header Seerr",
                            classifierKey = "seerr",
                            sourceType = "seerr",
                            sourceInstanceId = "seerr-inst-1",
                            allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                            authMode = InboundWebhookAuthMode.HEADER_TOKEN,
                            authHeaderName = "X-Seerr-Token",
                        ),
                ).shouldBeRight()
            service.testConfiguredWebhook(admin).shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
            service.rotateConfiguredWebhookSecret(admin).shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
            service
                .reconfigure(admin, AutoConfigureSeerrWebhookCommand("http://miru:8080", sendTest = false))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
        }

        test("migrateEnvManagedWebhooks rebinds env:seerr endpoints to newly persisted DB integration ID") {
            val inboundRepo = inMemoryInboundRepo()
            val remotePort =
                mockk<SeerrWebhookSettingsPort> {
                    coEvery { getWebhookSettings(any(), any()) } returns SeerrWebhookAgentSettings(enabled = false).right()
                    coEvery { updateWebhookSettings(any(), any(), any()) } answers { thirdArg<SeerrWebhookAgentSettings>().right() }
                }
            val (envService, _) = buildFixture(envManaged = true, remotePort = remotePort, inboundRepo = inboundRepo)
            envService.autoConfigure(admin, AutoConfigureSeerrWebhookCommand("http://miru:8080", sendTest = false)).shouldBeRight()

            val (dbService, _) = buildFixture(envManaged = false, remotePort = remotePort, inboundRepo = inboundRepo)
            dbService.getStatus(admin).shouldBeRight().endpoint shouldBe null

            dbService.migrateEnvManagedWebhooks("seerr-inst-1")
            dbService.getStatus(admin).shouldBeRight().endpoint!!.id shouldBe fixedEndpointId
        }

        test("intersects Seerr webhook topics and drift with ENABLE_MEDIA_REQUESTS and ENABLE_REPORTED_ISSUES") {
            val inboundRepo = inMemoryInboundRepo()
            var currentRemote = SeerrWebhookAgentSettings(enabled = false)
            val remotePort =
                mockk<SeerrWebhookSettingsPort> {
                    coEvery { getWebhookSettings(any(), any()) } answers { currentRemote.right() }
                    coEvery { updateWebhookSettings(any(), any(), any()) } answers {
                        currentRemote = thirdArg()
                        currentRemote.right()
                    }
                }

            // 1. Both features initially enabled in DB + env -> auto-configure subscribes both topics
            val (fullService, _) =
                buildFixture(
                    requestsEnabled = true,
                    issuesEnabled = true,
                    envMediaRequestsEnabled = true,
                    envReportedIssuesEnabled = true,
                    remotePort = remotePort,
                    inboundRepo = inboundRepo,
                )
            fullService
                .autoConfigure(admin, AutoConfigureSeerrWebhookCommand("http://miru:8080", sendTest = false))
                .shouldBeRight()
            currentRemote.types shouldBe
                (SeerrNotificationTypeFlags.ALL_REQUEST_EVENTS or SeerrNotificationTypeFlags.ALL_ISSUE_EVENTS)

            // 2. Operator disables ENABLE_REPORTED_ISSUES while DB still stores issuesEnabled=true
            val (requestsOnlyService, _) =
                buildFixture(
                    requestsEnabled = true,
                    issuesEnabled = true,
                    envMediaRequestsEnabled = true,
                    envReportedIssuesEnabled = false,
                    remotePort = remotePort,
                    inboundRepo = inboundRepo,
                )
            val driftStatus = requestsOnlyService.getStatus(admin).shouldBeRight()
            driftStatus.requestsEnabled shouldBe true
            driftStatus.issuesEnabled shouldBe false
            driftStatus.topicsOutOfSync shouldBe true

            // Reconfigure trims both local topics and Seerr bitmask to requests only
            val synced =
                requestsOnlyService
                    .reconfigure(admin, AutoConfigureSeerrWebhookCommand("http://miru:8080", sendTest = false))
                    .shouldBeRight()
            synced.endpoint.allowedTopics shouldContainExactly listOf(InboundWebhookTopic.MEDIA_REQUESTS)
            currentRemote.types shouldBe SeerrNotificationTypeFlags.ALL_REQUEST_EVENTS
            requestsOnlyService.getStatus(admin).shouldBeRight().topicsOutOfSync shouldBe false

            // 3. Operator disables BOTH ENABLE_MEDIA_REQUESTS and ENABLE_REPORTED_ISSUES
            val (noneEnabledService, _) =
                buildFixture(
                    requestsEnabled = true,
                    issuesEnabled = true,
                    envMediaRequestsEnabled = false,
                    envReportedIssuesEnabled = false,
                    remotePort = remotePort,
                    inboundRepo = inboundRepo,
                )
            val noneStatus = noneEnabledService.getStatus(admin).shouldBeRight()
            noneStatus.requestsEnabled shouldBe false
            noneStatus.issuesEnabled shouldBe false
            noneStatus.topicsOutOfSync shouldBe false

            // Reconfigure, test, and secret rotation all fail closed with 409 Conflict when both env flags are off
            noneEnabledService
                .reconfigure(admin, AutoConfigureSeerrWebhookCommand("http://miru:8080", sendTest = false))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            noneEnabledService
                .testConfiguredWebhook(admin)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            noneEnabledService
                .rotateConfiguredWebhookSecret(admin)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            // Non-admin is rejected with 403 Forbidden before lock/feature checks on test, rotate, and remove
            val viewer = admin.copy(role = MiruRole.USER)
            noneEnabledService.testConfiguredWebhook(viewer).shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            noneEnabledService.rotateConfiguredWebhookSecret(viewer).shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            noneEnabledService.removeConfiguredWebhook(viewer).shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()

            // Removal still works for admins so they can clean up an existing webhook
            noneEnabledService.removeConfiguredWebhook(admin).shouldBeRight().removed shouldBe true
            currentRemote.enabled shouldBe false

            // Fresh autoConfigure fails closed with 409 Conflict when both env flags are off
            noneEnabledService
                .autoConfigure(admin, AutoConfigureSeerrWebhookCommand("http://miru:8080", sendTest = false))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
        }
    })
