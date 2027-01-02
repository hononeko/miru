package app.hononeko.miru.service

import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalExternalIds
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.canonical.CanonicalMirrorRef
import app.hononeko.miru.canonical.CanonicalPage
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.issues.CanonicalIssueCapabilities
import app.hononeko.miru.issues.CanonicalIssueCategory
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueSourceRegistry
import app.hononeko.miru.issues.CanonicalIssueSourceStatus
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.issues.CanonicalIssueTarget
import app.hononeko.miru.issues.CanonicalMediaIssue
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.MediaRequestCacheRecord
import app.hononeko.miru.persistence.model.MediaRequestEntityMetadata
import app.hononeko.miru.persistence.model.MediaRequestSourceSettingsRecord
import app.hononeko.miru.persistence.model.MediaRequestSourceStatusRecord
import app.hononeko.miru.persistence.model.ReportedIssueCacheRecord
import app.hononeko.miru.persistence.model.ReportedIssueEntityMetadata
import app.hononeko.miru.persistence.model.ReportedIssueSourceSettingsRecord
import app.hononeko.miru.persistence.model.ReportedIssueSourceStatusRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.repository.ReportedIssueRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalMediaRequest
import app.hononeko.miru.requests.CanonicalRequestCapabilities
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import app.hononeko.miru.requests.CanonicalRequestSourceStatus
import app.hononeko.miru.requests.CanonicalRequestStatus
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk

class MediaRequestAndIssueTargetedSyncTest :
    FunSpec({
        test("MediaRequestSyncService.syncSource and syncSourceAfterActive poll only the targeted source") {
            val siloSource = CanonicalSourceRef("silo", "srv-silo-1", "Home Silo", serverId = "srv-silo-1")
            val seerrSource = CanonicalSourceRef("seerr", "default", "Seerr", serverId = null)

            val siloProvider =
                mockk<CanonicalRequestProvider> {
                    every { source } returns siloSource
                    every { isEnabled } returns true
                    every { capabilities } returns CanonicalRequestCapabilities(supportsQueueRead = true, supportsCounts = true)
                    coEvery { fetchStatus() } returns
                        CanonicalRequestSourceStatus(enabled = true, accessMode = CanonicalAccessMode.FULL, total = 0).right()
                    coEvery { fetchRequestsPage(any(), any()) } returns CanonicalPage<CanonicalMediaRequest>(emptyList(), null).right()
                }
            val seerrProvider =
                mockk<CanonicalRequestProvider> {
                    every { source } returns seerrSource
                    every { isEnabled } returns true
                    every { capabilities } returns CanonicalRequestCapabilities(supportsQueueRead = true, supportsCounts = true)
                }

            val registry =
                mockk<CanonicalRequestSourceRegistry> {
                    coEvery { listSources() } returns listOf(siloProvider, seerrProvider).right()
                }
            val reqRepo =
                mockk<MediaRequestRepository>(relaxed = true) {
                    coEvery { findAllSourceSettings() } returns emptyList<MediaRequestSourceSettingsRecord>().right()
                    coEvery { findAll() } returns emptyList<MediaRequestCacheRecord>().right()
                    coEvery { findSourceStatus(any(), any()) } returns null.right()
                    coEvery { findSourceSettings(any(), any()) } returns null.right()
                    coEvery { resolveMediaMetadataForEntities(any()) } returns
                        emptyMap<Long, MediaRequestEntityMetadata>().right()
                    coEvery { upsertBatch(any()) } returns 0.right()
                    coEvery { pruneNotInForSource(any(), any(), any()) } returns 0.right()
                    coEvery { upsertSourceStatus(any()) } answers {
                        firstArg<MediaRequestSourceStatusRecord>().right()
                    }
                }
            val userRepo = mockk<UserRepository> { coEvery { findAll() } returns emptyList<UserRecord>().right() }
            val accountRepo =
                mockk<AuthAccountRepository> {
                    coEvery { findAll() } returns emptyList<AuthAccountRecord>().right()
                    coEvery { findAllMediaUserLinks() } returns emptyMap<String, String>().right()
                }
            val graphRepo =
                mockk<MediaGraphReadRepository>(relaxed = true) {
                    coEvery { resolveMediaEntityIdsByExternalGuids(any(), any()) } returns emptyMap<String, Long>().right()
                    coEvery { resolveMediaEntityIdsByRatingKeys(any(), any()) } returns emptyMap<String, Long>().right()
                }

            val service =
                MediaRequestSyncService(
                    sourceRegistry = registry,
                    mediaRequestRepository = reqRepo,
                    mediaGraphReadRepository = graphRepo,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                )

            val summary = service.syncSource("silo", "srv-silo-1").shouldBeRight()
            summary.sourcesAttempted shouldBe 1
            summary.sourcesSucceeded shouldBe 1
            summary.sourceOutcomes.shouldHaveSize(1)
            summary.sourceOutcomes.single().sourceType shouldBe "silo"

            coVerify(exactly = 1) { siloProvider.fetchStatus() }
            coVerify(exactly = 0) { seerrProvider.fetchStatus() }

            val afterActive = service.syncSourceAfterActive("silo", "srv-silo-1").shouldBeRight()
            afterActive.sourcesSucceeded shouldBe 1
            coVerify(exactly = 2) { siloProvider.fetchStatus() }
            coVerify(exactly = 0) { seerrProvider.fetchStatus() }

            val missing = service.syncSource("silo", "non-existent").shouldBeRight()
            missing.skippedReason!! shouldContain "not configured"
        }

        test("ReportedIssueSyncService.syncSource and syncSourceAfterActive poll only the targeted source") {
            val siloSource = CanonicalSourceRef("silo", "srv-silo-1", "Home Silo", serverId = "srv-silo-1")
            val seerrSource = CanonicalSourceRef("seerr", "default", "Seerr", serverId = null)

            val siloProvider =
                mockk<CanonicalIssueProvider> {
                    every { source } returns siloSource
                    every { isEnabled } returns true
                    every { capabilities } returns
                        CanonicalIssueCapabilities(supportsQueueRead = true, supportsCounts = true, supportsDetail = false)
                    coEvery { fetchStatus() } returns
                        CanonicalIssueSourceStatus(enabled = true, accessMode = CanonicalAccessMode.FULL, open = 0).right()
                    coEvery { fetchIssuesPage(any(), any()) } returns CanonicalPage<CanonicalMediaIssue>(emptyList(), null).right()
                }
            val seerrProvider =
                mockk<CanonicalIssueProvider> {
                    every { source } returns seerrSource
                    every { isEnabled } returns true
                }

            val registry =
                mockk<CanonicalIssueSourceRegistry> {
                    coEvery { listSources() } returns listOf(siloProvider, seerrProvider).right()
                }
            val issueRepo =
                mockk<ReportedIssueRepository>(relaxed = true) {
                    coEvery { findAllSourceSettings() } returns emptyList<ReportedIssueSourceSettingsRecord>().right()
                    coEvery { findAll() } returns emptyList<ReportedIssueCacheRecord>().right()
                    coEvery { findSourceStatus(any(), any()) } returns null.right()
                    coEvery { findSourceSettings(any(), any()) } returns null.right()
                    coEvery { resolveMediaMetadataForEntities(any()) } returns
                        emptyMap<Long, ReportedIssueEntityMetadata>().right()
                    coEvery { upsertBatch(any()) } returns 0.right()
                    coEvery { pruneNotInForSource(any(), any(), any()) } returns 0.right()
                    coEvery { upsertSourceStatus(any()) } answers {
                        firstArg<ReportedIssueSourceStatusRecord>().right()
                    }
                }
            val userRepo = mockk<UserRepository> { coEvery { findAll() } returns emptyList<UserRecord>().right() }
            val accountRepo =
                mockk<AuthAccountRepository> {
                    coEvery { findAll() } returns emptyList<AuthAccountRecord>().right()
                    coEvery { findAllMediaUserLinks() } returns emptyMap<String, String>().right()
                }
            val graphRepo =
                mockk<MediaGraphReadRepository>(relaxed = true) {
                    coEvery { resolveMediaEntityIdsByExternalGuids(any(), any()) } returns emptyMap<String, Long>().right()
                    coEvery { resolveMediaEntityIdsByRatingKeys(any(), any()) } returns emptyMap<String, Long>().right()
                }

            val service =
                ReportedIssueSyncService(
                    sourceRegistry = registry,
                    reportedIssueRepository = issueRepo,
                    mediaGraphReadRepository = graphRepo,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                )

            val summary = service.syncSource("silo", "srv-silo-1").shouldBeRight()
            summary.sourcesAttempted shouldBe 1
            summary.sourcesSucceeded shouldBe 1
            summary.sourceOutcomes.shouldHaveSize(1)
            summary.sourceOutcomes.single().sourceType shouldBe "silo"

            coVerify(exactly = 1) { siloProvider.fetchStatus() }
            coVerify(exactly = 0) { seerrProvider.fetchStatus() }

            val afterActive = service.syncSourceAfterActive("silo", "srv-silo-1").shouldBeRight()
            afterActive.sourcesSucceeded shouldBe 1
            coVerify(exactly = 2) { siloProvider.fetchStatus() }
            coVerify(exactly = 0) { seerrProvider.fetchStatus() }

            val missing = service.syncSource("silo", "non-existent").shouldBeRight()
            missing.skippedReason!! shouldContain "not configured"
        }

        test("diff guards normalize mirror fields to avoid perpetual rewrites and ReportedIssueSyncService skips prune on cursor loop") {
            val siloSource = CanonicalSourceRef("silo", "srv-silo-norm", "Home Silo", serverId = "srv-silo-norm")
            val storedRequests = LinkedHashMap<String, MediaRequestCacheRecord>()
            val storedIssues = LinkedHashMap<String, ReportedIssueCacheRecord>()
            var reqUpsertCalls = 0
            var reqInvalidations = 0
            var issueUpsertCalls = 0
            var issuePruneCalls = 0

            val reqItem =
                CanonicalMediaRequest(
                    externalId = "req-1",
                    status = CanonicalRequestStatus.PENDING,
                    mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                    mediaType = CanonicalRequestMediaType.MOVIE,
                    title = "Arrival",
                    requestedAtMs = 1_000L,
                    mirrorRefs = listOf(CanonicalMirrorRef(providerHint = " SEERR ", externalId = " 42 ")),
                )
            val reqProvider =
                mockk<CanonicalRequestProvider> {
                    every { source } returns siloSource
                    every { isEnabled } returns true
                    every { capabilities } returns CanonicalRequestCapabilities(supportsQueueRead = true, supportsCounts = true)
                    coEvery { fetchStatus() } returns
                        CanonicalRequestSourceStatus(enabled = true, accessMode = CanonicalAccessMode.FULL, total = 1).right()
                    coEvery { fetchRequestsPage(any(), any()) } returns CanonicalPage(listOf(reqItem), null).right()
                }
            var reqStatus: MediaRequestSourceStatusRecord? = null
            val reqRepo =
                mockk<MediaRequestRepository>(relaxed = true) {
                    coEvery { findAllSourceSettings() } returns emptyList<MediaRequestSourceSettingsRecord>().right()
                    coEvery { findAll() } answers { storedRequests.values.toList().right() }
                    coEvery { findSourceStatus(any(), any()) } answers { reqStatus.right() }
                    coEvery { findSourceSettings(any(), any()) } returns null.right()
                    coEvery { resolveMediaMetadataForEntities(any()) } returns
                        emptyMap<Long, MediaRequestEntityMetadata>().right()
                    coEvery { upsertBatch(any()) } answers {
                        reqUpsertCalls += 1
                        val batch = firstArg<Collection<MediaRequestCacheRecord>>()
                        batch.forEach { rec ->
                            storedRequests[rec.externalRequestId] =
                                rec.copy(
                                    mirroredProviderHint = rec.mirroredProviderHint?.trim()?.lowercase()?.takeIf(String::isNotEmpty),
                                    mirroredExternalId = rec.mirroredExternalId?.trim()?.takeIf(String::isNotEmpty),
                                )
                        }
                        batch.size.right()
                    }
                    coEvery { pruneNotInForSource(any(), any(), any()) } returns 0.right()
                    coEvery { upsertSourceStatus(any()) } answers {
                        reqStatus = firstArg()
                        firstArg<MediaRequestSourceStatusRecord>().right()
                    }
                }
            val userRepo = mockk<UserRepository> { coEvery { findAll() } returns emptyList<UserRecord>().right() }
            val accountRepo =
                mockk<AuthAccountRepository> {
                    coEvery { findAll() } returns emptyList<AuthAccountRecord>().right()
                    coEvery { findAllMediaUserLinks() } returns emptyMap<String, String>().right()
                }
            val graphRepo =
                mockk<MediaGraphReadRepository>(relaxed = true) {
                    coEvery { resolveMediaEntityIdsByExternalGuids(any(), any()) } returns emptyMap<String, Long>().right()
                    coEvery { resolveMediaEntityIdsByRatingKeys(any(), any()) } returns emptyMap<String, Long>().right()
                }

            val reqSync =
                MediaRequestSyncService(
                    sourceRegistry =
                        mockk {
                            coEvery { listSources() } returns listOf(reqProvider).right()
                        },
                    mediaRequestRepository = reqRepo,
                    mediaGraphReadRepository = graphRepo,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    onSyncCompleted = { reqInvalidations += 1 },
                )
            reqSync.syncAll().shouldBeRight()
            reqSync.syncAll().shouldBeRight()
            reqUpsertCalls shouldBe 1
            reqInvalidations shouldBe 1

            // ReportedIssueSyncService: normalized mirror fields skip rewrite on 2nd sync + cursor loop skips prune
            val issueItem =
                CanonicalMediaIssue(
                    externalId = "iss-1",
                    status = CanonicalIssueStatus.OPEN,
                    category = CanonicalIssueCategory.AUDIO,
                    target =
                        CanonicalIssueTarget(
                            mediaType = CanonicalMediaType.MOVIE,
                            title = "Arrival",
                            externalIds = CanonicalExternalIds(tmdbId = 329865L),
                        ),
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                    mirrorRef =
                        CanonicalMirrorRef(
                            providerHint = " SEERR ",
                            externalId = " 99 ",
                            externalUrl = "HTTPS://SEERR.EXAMPLE.COM/issues/99",
                        ),
                )
            var loopCursor = false
            val issueProvider =
                mockk<CanonicalIssueProvider> {
                    every { source } returns siloSource
                    every { isEnabled } returns true
                    every { capabilities } returns
                        CanonicalIssueCapabilities(supportsQueueRead = true, supportsCounts = true, supportsDetail = false)
                    coEvery { fetchStatus() } returns
                        CanonicalIssueSourceStatus(enabled = true, accessMode = CanonicalAccessMode.FULL, open = 1).right()
                    coEvery { fetchIssuesPage(any(), any()) } answers {
                        val next = if (loopCursor) "cursor-loop" else null
                        CanonicalPage(listOf(issueItem), next).right()
                    }
                }
            var issueStatus: ReportedIssueSourceStatusRecord? = null
            val issueRepo =
                mockk<ReportedIssueRepository>(relaxed = true) {
                    coEvery { findAllSourceSettings() } returns emptyList<ReportedIssueSourceSettingsRecord>().right()
                    coEvery { findAll() } answers { storedIssues.values.toList().right() }
                    coEvery { findSourceStatus(any(), any()) } answers { issueStatus.right() }
                    coEvery { findSourceSettings(any(), any()) } returns null.right()
                    coEvery { resolveMediaMetadataForEntities(any()) } returns
                        emptyMap<Long, ReportedIssueEntityMetadata>().right()
                    coEvery { upsertBatch(any()) } answers {
                        issueUpsertCalls += 1
                        val batch = firstArg<Collection<ReportedIssueCacheRecord>>()
                        batch.forEach { rec -> storedIssues[rec.externalIssueId] = rec }
                        batch.size.right()
                    }
                    coEvery { pruneNotInForSource(any(), any(), any()) } answers {
                        issuePruneCalls += 1
                        0.right()
                    }
                    coEvery { upsertSourceStatus(any()) } answers {
                        issueStatus = firstArg()
                        firstArg<ReportedIssueSourceStatusRecord>().right()
                    }
                }
            val issueSync =
                ReportedIssueSyncService(
                    sourceRegistry =
                        mockk {
                            coEvery { listSources() } returns listOf(issueProvider).right()
                        },
                    reportedIssueRepository = issueRepo,
                    mediaGraphReadRepository = graphRepo,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    maxPages = 10,
                )
            issueSync.syncAll().shouldBeRight()
            issueSync.syncAll().shouldBeRight()
            issueUpsertCalls shouldBe 1
            issuePruneCalls shouldBe 2

            // Cursor loop breaks before maxPages (pagesFetched=2 < 10) and MUST skip pruning
            loopCursor = true
            issueSync.syncAll().shouldBeRight()
            issuePruneCalls shouldBe 2
        }
    })
