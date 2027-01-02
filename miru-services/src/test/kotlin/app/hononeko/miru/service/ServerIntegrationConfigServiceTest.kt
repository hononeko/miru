package app.hononeko.miru.service

import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalSourceAvailability
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueSourceRegistry
import app.hononeko.miru.persistence.model.MediaRequestSourceSettingsRecord
import app.hononeko.miru.persistence.model.MediaRequestSourceStatusRecord
import app.hononeko.miru.persistence.model.ReportedIssueSourceSettingsRecord
import app.hononeko.miru.persistence.model.ReportedIssueSourceStatusRecord
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.repository.ReportedIssueRepository
import app.hononeko.miru.requests.CanonicalRequestCapabilities
import app.hononeko.miru.requests.CanonicalRequestDecisionKind
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk

class ServerIntegrationConfigServiceTest :
    FunSpec({
        val admin =
            MiruPrincipal(
                accountId = "acc-admin",
                username = "admin",
                role = MiruRole.ADMIN,
                authSource = AuthSource.SESSION_COOKIE,
            )
        val viewer =
            MiruPrincipal(
                accountId = "acc-viewer",
                username = "viewer",
                role = MiruRole.USER,
                authSource = AuthSource.SESSION_COOKIE,
            )

        test("lists capability-bearing media servers, toggles requests/issues with baseline transitions, and enforces RBAC") {
            val siloRef =
                CanonicalSourceRef(
                    providerType = "silo",
                    instanceId = "srv-silo-1",
                    displayName = "Home Silo",
                    serverId = "srv-silo-1",
                    externalBaseUrl = "https://silo.example.com",
                )
            val seerrRef =
                CanonicalSourceRef(
                    providerType = "seerr",
                    instanceId = "int-seerr",
                    displayName = "Seerr",
                    serverId = null,
                )
            val siloReqProvider =
                mockk<CanonicalRequestProvider> {
                    every { source } returns siloRef
                    every { isEnabled } returns true
                    every { capabilities } returns
                        CanonicalRequestCapabilities(supportedDecisions = CanonicalRequestDecisionKind.entries.toSet())
                    every { buildDeepLinkUrl(any(), any(), any(), any()) } returns "https://silo.example.com/admin/requests"
                }
            val seerrReqProvider =
                mockk<CanonicalRequestProvider> {
                    every { source } returns seerrRef
                    every { isEnabled } returns true
                    every { capabilities } returns
                        CanonicalRequestCapabilities(supportedDecisions = CanonicalRequestDecisionKind.entries.toSet())
                }
            val siloIssueProvider =
                mockk<CanonicalIssueProvider> {
                    every { source } returns siloRef
                    every { isEnabled } returns true
                }
            val reqRegistry =
                object : CanonicalRequestSourceRegistry {
                    override suspend fun listSources() = listOf(siloReqProvider, seerrReqProvider).right()

                    override suspend fun findSource(providerType: String, instanceId: String) =
                        listOf(siloReqProvider, seerrReqProvider)
                            .firstOrNull { it.source.providerType == providerType && it.source.instanceId == instanceId }
                            .right()

                    override suspend fun availability() = CanonicalSourceAvailability(2, 2).right()
                }
            val issueRegistry =
                object : CanonicalIssueSourceRegistry {
                    override suspend fun listSources() = listOf(siloIssueProvider).right()

                    override suspend fun findSource(providerType: String, instanceId: String) =
                        siloIssueProvider.takeIf { it.source.providerType == providerType && it.source.instanceId == instanceId }.right()

                    override suspend fun availability() = CanonicalSourceAvailability(1, 1).right()
                }

            val reqSettings = linkedMapOf<Pair<String, String>, MediaRequestSourceSettingsRecord>()
            val issueSettings = linkedMapOf<Pair<String, String>, ReportedIssueSourceSettingsRecord>()
            val reqStatuses =
                linkedMapOf(
                    ("silo" to "srv-silo-1") to
                        MediaRequestSourceStatusRecord(
                            sourceType = "silo",
                            sourceInstanceId = "srv-silo-1",
                            serverId = "srv-silo-1",
                            requestsEnabled = true,
                            accessMode = CanonicalAccessMode.FULL,
                            effectiveDecisions = CanonicalRequestDecisionKind.entries.toSet(),
                            lastSyncedAtMs = 10_000L,
                        ),
                )
            val issueStatuses =
                linkedMapOf(
                    ("silo" to "srv-silo-1") to
                        ReportedIssueSourceStatusRecord(
                            sourceType = "silo",
                            sourceInstanceId = "srv-silo-1",
                            serverId = "srv-silo-1",
                            reportingEnabled = true,
                            accessMode = CanonicalAccessMode.FULL,
                            openCount = 2,
                            lastSyncedAtMs = 12_000L,
                        ),
                )
            val reqRepo =
                mockk<MediaRequestRepository> {
                    coEvery { findAllSourceSettings() } answers { reqSettings.values.toList().right() }
                    coEvery { findSourceSettings(any(), any()) } answers { reqSettings[firstArg<String>() to secondArg()].right() }
                    coEvery { upsertSourceSettings(any()) } answers {
                        val rec = firstArg<MediaRequestSourceSettingsRecord>()
                        reqSettings[rec.sourceType to rec.sourceInstanceId] = rec
                        rec.right()
                    }
                    coEvery { findAllSourceStatuses() } answers { reqStatuses.values.toList().right() }
                    coEvery { findSourceStatus(any(), any()) } answers { reqStatuses[firstArg<String>() to secondArg()].right() }
                    coEvery { upsertSourceStatus(any()) } answers {
                        val rec = firstArg<MediaRequestSourceStatusRecord>()
                        reqStatuses[rec.sourceType to rec.sourceInstanceId] = rec
                        rec.right()
                    }
                    coEvery { countBySource() } returns mapOf(("silo" to "srv-silo-1") to 7L).right()
                }
            val issueRepo =
                mockk<ReportedIssueRepository> {
                    coEvery { findAllSourceSettings() } answers { issueSettings.values.toList().right() }
                    coEvery { findSourceSettings(any(), any()) } answers { issueSettings[firstArg<String>() to secondArg()].right() }
                    coEvery { upsertSourceSettings(any()) } answers {
                        val rec = firstArg<ReportedIssueSourceSettingsRecord>()
                        issueSettings[rec.sourceType to rec.sourceInstanceId] = rec
                        rec.right()
                    }
                    coEvery { findAllSourceStatuses() } answers { issueStatuses.values.toList().right() }
                    coEvery { findSourceStatus(any(), any()) } answers { issueStatuses[firstArg<String>() to secondArg()].right() }
                    coEvery { upsertSourceStatus(any()) } answers {
                        val rec = firstArg<ReportedIssueSourceStatusRecord>()
                        issueStatuses[rec.sourceType to rec.sourceInstanceId] = rec
                        rec.right()
                    }
                    coEvery { countBySource() } returns mapOf(("silo" to "srv-silo-1") to 3L).right()
                }

            var configChangedCount = 0
            val service =
                ServerIntegrationConfigService(
                    requestSourceRegistry = reqRegistry,
                    issueSourceRegistry = issueRegistry,
                    mediaRequestRepository = reqRepo,
                    reportedIssueRepository = issueRepo,
                    usesManagedRealtimeKeyProvider = { it == "srv-silo-1" },
                    allowTriageByConfig = false,
                    onConfigChanged = { configChangedCount += 1 },
                    clock = { 50_000L },
                )

            // Non-admin rejected
            service.listServerConfigs(viewer).shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            service.updateServerConfig(viewer, "silo", "srv-silo-1", requestsEnabled = false).shouldBeLeft()

            // Lists only media servers (Seerr excluded), reflects allowTriageByConfig = false -> READ_ONLY
            val initial = service.listServerConfigs(admin).shouldBeRight().servers
            initial shouldHaveSize 1
            val srv = initial.single()
            srv.displayName shouldBe "Home Silo"
            srv.supportsRequests shouldBe true
            srv.supportsIssues shouldBe true
            srv.requestsEnabled shouldBe true
            srv.issuesEnabled shouldBe true
            srv.requestsAccessMode shouldBe CanonicalAccessMode.READ_ONLY
            srv.requestsEffectiveDecisions shouldBe emptySet()
            srv.cachedRequestCount shouldBe 7L
            srv.cachedIssueCount shouldBe 3L
            srv.usesManagedRealtimeKey shouldBe true

            // Disable requests + issues -> hides accessMode as DISABLED and marks baselineRequired = true
            val disabled =
                service
                    .updateServerConfig(
                        principal = admin,
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo-1",
                        requestsEnabled = false,
                        issuesEnabled = false,
                        showExternalUrlToViewers = true,
                    ).shouldBeRight()
            disabled.requestsEnabled shouldBe false
            disabled.issuesEnabled shouldBe false
            disabled.showExternalUrlToViewers shouldBe true
            disabled.requestsAccessMode shouldBe CanonicalAccessMode.DISABLED
            disabled.issuesAccessMode shouldBe CanonicalAccessMode.DISABLED
            reqSettings["silo" to "srv-silo-1"]?.baselineRequired shouldBe true
            issueSettings["silo" to "srv-silo-1"]?.baselineRequired shouldBe true
            configChangedCount shouldBe 1

            // Re-enable requests + issues -> sets baselineRequired = true on both false -> true transitions
            val reenabled =
                service
                    .updateServerConfig(
                        principal = admin,
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo-1",
                        requestsEnabled = true,
                        issuesEnabled = true,
                    ).shouldBeRight()
            reenabled.requestsEnabled shouldBe true
            reenabled.issuesEnabled shouldBe true
            reqSettings["silo" to "srv-silo-1"]?.baselineRequired shouldBe true
            issueSettings["silo" to "srv-silo-1"]?.baselineRequired shouldBe true
            configChangedCount shouldBe 2

            // Unknown server returns NotFound; Seerr returns NotFound/ValidationError
            service
                .updateServerConfig(admin, "silo", "srv-missing", requestsEnabled = false)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.NotFound>()

            // Deployment-level feature flags disable capabilities and reject API mutations with 409 Conflict
            val gatedService =
                ServerIntegrationConfigService(
                    requestSourceRegistry = reqRegistry,
                    issueSourceRegistry = issueRegistry,
                    mediaRequestRepository = reqRepo,
                    reportedIssueRepository = issueRepo,
                    mediaRequestsEnabledByConfig = false,
                    reportedIssuesEnabledByConfig = false,
                    clock = { 60_000L },
                )
            val gatedSrv = gatedService.listServerConfigs(admin).shouldBeRight().servers.single()
            gatedSrv.supportsRequests shouldBe false
            gatedSrv.requestsEnabled shouldBe false
            gatedSrv.cachedRequestCount shouldBe 0L
            gatedSrv.requestsLastError shouldBe null
            gatedSrv.supportsIssues shouldBe false
            gatedSrv.issuesEnabled shouldBe false
            gatedSrv.cachedIssueCount shouldBe 0L
            gatedSrv.issuesLastError shouldBe null

            gatedService
                .updateServerConfig(admin, "silo", "srv-silo-1", requestsEnabled = true)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            gatedService
                .updateServerConfig(admin, "silo", "srv-silo-1", issuesEnabled = true)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
        }
    })
