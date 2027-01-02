package app.hononeko.miru.service

import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalIntegrationTestResult
import app.hononeko.miru.integration.ExternalMediaRequestPage
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.integration.MediaRequestClientPort
import app.hononeko.miru.issues.CanonicalIssueCategory
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.persistence.model.ExternalIntegrationRecord
import app.hononeko.miru.persistence.model.MediaRequestCacheRecord
import app.hononeko.miru.persistence.model.MediaRequestContextRecord
import app.hononeko.miru.persistence.model.MediaRequestEntityMetadata
import app.hononeko.miru.persistence.model.MediaRequestSourceSettingsRecord
import app.hononeko.miru.persistence.model.MediaRequestSourceStatusRecord
import app.hononeko.miru.persistence.model.MediaSeerrLookupInput
import app.hononeko.miru.persistence.model.PersonalRequestFunnelFilter
import app.hononeko.miru.persistence.model.PersonalRequestFunnelReportRecord
import app.hononeko.miru.persistence.model.ReportedIssueCacheRecord
import app.hononeko.miru.persistence.model.ReportedIssueSourceStatusRecord
import app.hononeko.miru.persistence.model.RequestFunnelFilter
import app.hononeko.miru.persistence.model.RequestFunnelReportRecord
import app.hononeko.miru.persistence.model.ZombieRequestFilter
import app.hononeko.miru.persistence.model.ZombieRequestReportRecord
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalRequestStatus
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

private val TEST_ENCRYPTION_KEY = TestCredentials.encryptionKey(seed = "seerr-integration-service")

private class InMemoryExternalIntegrationRepo : ExternalIntegrationRepository {
    val store = LinkedHashMap<IntegrationType, ExternalIntegrationRecord>()

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<ExternalIntegrationRecord>> =
        store.values.toList().right()

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, ExternalIntegrationRecord?> =
        store.values.firstOrNull { it.id == id }.right()

    override suspend fun findByType(type: IntegrationType): Either<MiruError.PersistenceError, ExternalIntegrationRecord?> =
        store[type].right()

    override suspend fun upsert(record: ExternalIntegrationRecord): Either<MiruError.PersistenceError, ExternalIntegrationRecord> {
        store[record.integrationType] = record
        return record.right()
    }

    override suspend fun deleteByType(type: IntegrationType): Either<MiruError.PersistenceError, Boolean> =
        (store.remove(type) != null).right()
}

private open class InMemoryMediaRequestRepo : MediaRequestRepository {
    val store = LinkedHashMap<String, MediaRequestCacheRecord>()
    val statuses = LinkedHashMap<Pair<String, String>, MediaRequestSourceStatusRecord>()
    val settings = LinkedHashMap<Pair<String, String>, MediaRequestSourceSettingsRecord>()

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<MediaRequestCacheRecord>> =
        store.values.sortedWith(compareByDescending<MediaRequestCacheRecord> { it.requestedAtMs }.thenByDescending { it.id }).right()

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, MediaRequestCacheRecord?> =
        store[id].right()

    override suspend fun findByExternalKey(
        sourceType: String,
        sourceInstanceId: String,
        externalRequestId: String,
    ): Either<MiruError.PersistenceError, MediaRequestCacheRecord?> =
        store.values
            .firstOrNull {
                it.sourceType == sourceType &&
                    it.sourceInstanceId == sourceInstanceId &&
                    it.externalRequestId == externalRequestId
            }.right()

    override suspend fun upsertBatch(records: Collection<MediaRequestCacheRecord>): Either<MiruError.PersistenceError, Int> {
        records.forEach { store[it.id] = it }
        return records.size.right()
    }

    override suspend fun upsertOne(record: MediaRequestCacheRecord): Either<MiruError.PersistenceError, MediaRequestCacheRecord> {
        store[record.id] = record
        return record.right()
    }

    override suspend fun deleteById(id: String): Either<MiruError.PersistenceError, Boolean> =
        (store.remove(id) != null).right()

    override suspend fun pruneNotInForSource(
        sourceType: String,
        sourceInstanceId: String,
        activeExternalIds: Set<String>,
    ): Either<MiruError.PersistenceError, Int> {
        val stale =
            store.values
                .filter {
                    it.sourceType == sourceType &&
                        it.sourceInstanceId == sourceInstanceId &&
                        it.externalRequestId !in activeExternalIds
                }.map { it.id }
        stale.forEach { store.remove(it) }
        return stale.size.right()
    }

    override suspend fun deleteBySourceType(sourceType: String): Either<MiruError.PersistenceError, Int> {
        val stale = store.values.filter { it.sourceType == sourceType }.map { it.id }
        stale.forEach { store.remove(it) }
        return stale.size.right()
    }

    override suspend fun count(): Either<MiruError.PersistenceError, Long> = store.size.toLong().right()

    override suspend fun countBySourceType(sourceType: String): Either<MiruError.PersistenceError, Long> =
        store.values.count { it.sourceType == sourceType }.toLong().right()

    override suspend fun countBySource(): Either<MiruError.PersistenceError, Map<Pair<String, String>, Long>> =
        store.values
            .groupingBy { it.sourceType.lowercase() to it.sourceInstanceId }
            .eachCount()
            .mapValues { it.value.toLong() }
            .right()

    override suspend fun findAllSourceStatuses(): Either<MiruError.PersistenceError, List<MediaRequestSourceStatusRecord>> =
        statuses.values.toList().right()

    override suspend fun findSourceStatus(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, MediaRequestSourceStatusRecord?> = statuses[sourceType to sourceInstanceId].right()

    override suspend fun upsertSourceStatus(
        status: MediaRequestSourceStatusRecord,
    ): Either<MiruError.PersistenceError, MediaRequestSourceStatusRecord> {
        statuses[status.sourceType to status.sourceInstanceId] = status
        return status.right()
    }

    override suspend fun deleteSourceStatus(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Boolean> = (statuses.remove(sourceType to sourceInstanceId) != null).right()

    override suspend fun deleteSourceStatusesByType(sourceType: String): Either<MiruError.PersistenceError, Int> {
        val stale = statuses.keys.filter { it.first == sourceType }
        stale.forEach { statuses.remove(it) }
        return stale.size.right()
    }

    override suspend fun findAllSourceSettings(): Either<MiruError.PersistenceError, List<MediaRequestSourceSettingsRecord>> =
        settings.values.toList().right()

    override suspend fun findSourceSettings(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, MediaRequestSourceSettingsRecord?> = settings[sourceType to sourceInstanceId].right()

    override suspend fun upsertSourceSettings(
        settings: MediaRequestSourceSettingsRecord,
    ): Either<MiruError.PersistenceError, MediaRequestSourceSettingsRecord> {
        this.settings[settings.sourceType to settings.sourceInstanceId] = settings
        return settings.right()
    }

    override suspend fun deleteSourceSettings(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Boolean> = (settings.remove(sourceType to sourceInstanceId) != null).right()

    override suspend fun resolveMediaMetadataForEntities(
        entityIds: Collection<Long>,
    ): Either<MiruError.PersistenceError, Map<Long, MediaRequestEntityMetadata>> = emptyMap<Long, MediaRequestEntityMetadata>().right()

    override suspend fun findZombieRequests(filter: ZombieRequestFilter): Either<MiruError.PersistenceError, ZombieRequestReportRecord> =
        ZombieRequestReportRecord.EMPTY.right()

    override suspend fun analyzeRequestFunnel(filter: RequestFunnelFilter): Either<MiruError.PersistenceError, RequestFunnelReportRecord> =
        RequestFunnelReportRecord.EMPTY.right()

    override suspend fun analyzePersonalRequestFunnel(
        filter: PersonalRequestFunnelFilter,
    ): Either<MiruError.PersistenceError, PersonalRequestFunnelReportRecord> = PersonalRequestFunnelReportRecord.EMPTY.right()

    override suspend fun findMediaRequestContext(
        input: MediaSeerrLookupInput,
    ): Either<MiruError.PersistenceError, MediaRequestContextRecord> = MediaRequestContextRecord.EMPTY.right()
}

private class StubMediaRequestClient(
    var onTestConnection: suspend (String, String) -> Either<MiruError, ExternalIntegrationTestResult> = { _, _ ->
        ExternalIntegrationTestResult(ok = true, version = "2.3.0", message = "Connected to Seerr v2.3.0").right()
    },
) : MediaRequestClientPort {
    var lastTestBaseUrl: String? = null
    var lastTestApiKey: String? = null

    override suspend fun testConnection(
        baseUrl: String,
        apiKey: String,
    ): Either<MiruError, ExternalIntegrationTestResult> {
        lastTestBaseUrl = baseUrl
        lastTestApiKey = apiKey
        return onTestConnection(baseUrl, apiKey)
    }

    override suspend fun fetchRequestsPage(
        baseUrl: String,
        apiKey: String,
        take: Int,
        skip: Int,
    ): Either<MiruError, ExternalMediaRequestPage> = ExternalMediaRequestPage(1, 1, 0, emptyList()).right()
}

class SeerrIntegrationServiceTest :
    FunSpec({
        fun newHarness(
            encryptionKey: String? = TEST_ENCRYPTION_KEY,
            client: StubMediaRequestClient = StubMediaRequestClient(),
            reportedIssueRepo: InMemoryReportedIssueRepository? = null,
        ): Triple<SeerrIntegrationService, InMemoryMediaRequestRepo, IntArray> {
            val integrationRepo = InMemoryExternalIntegrationRepo()
            val mediaRequestRepo = InMemoryMediaRequestRepo()
            val externalService =
                ExternalIntegrationService(
                    repository = integrationRepo,
                    encryptionKey = encryptionKey,
                    validateSsrfDns = false,
                    clock = { 10_000L },
                )
            val invalidations = intArrayOf(0)
            val service =
                SeerrIntegrationService(
                    externalIntegrationService = externalService,
                    mediaRequestRepository = mediaRequestRepo,
                    mediaRequestClient = client,
                    encryptionKey = encryptionKey,
                    onConfigChanged = { invalidations[0] += 1 },
                    reportedIssueRepository = reportedIssueRepo,
                )
            return Triple(service, mediaRequestRepo, invalidations)
        }

        test("reports unconfigured status and detects missing encryption key") {
            val (serviceNoKey, _, _) = newHarness(encryptionKey = null)
            val status = serviceNoKey.getConfig().shouldBeRight()
            status.configured shouldBe false
            status.baseUrl shouldBe null
            status.enabled shouldBe false
            status.hasApiKey shouldBe false
            status.encryptionKeyConfigured shouldBe false
            status.cachedRequestCount shouldBe 0L

            val (serviceWithKey, _, _) = newHarness()
            serviceWithKey.getConfig().shouldBeRight().encryptionKeyConfigured shouldBe true
        }

        test("saves initial config, remaps missing apiKey field error, and preserves stored key on update") {
            val client = StubMediaRequestClient()
            val (service, requestRepo, invalidations) = newHarness(client = client)

            // Initial save without API key fails with apiKey field error
            val missingKey =
                service
                    .saveConfig(baseUrl = "http://seerr.local:5055", apiKey = "   ", enabled = true)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            missingKey.message shouldBe "Seerr API key is required"
            missingKey.fieldErrors shouldContainKey "apiKey"

            // Initial save with API key succeeds and syncs unified source settings
            val initialApiKey = TestCredentials.apiKey(prefix = "seerr")
            val created =
                service
                    .saveConfig(baseUrl = "http://seerr.local:5055/", apiKey = initialApiKey, enabled = true)
                    .shouldBeRight()
            created.configured shouldBe true
            created.baseUrl shouldBe "http://seerr.local:5055"
            created.enabled shouldBe true
            created.hasApiKey shouldBe true
            invalidations[0] shouldBe 1
            requestRepo.settings.values.single().syncEnabled shouldBe true

            // Update URL & pause sync while leaving apiKey blank preserves stored key
            val updated =
                service
                    .saveConfig(baseUrl = "https://requests.example.com", apiKey = null, enabled = false)
                    .shouldBeRight()
            updated.baseUrl shouldBe "https://requests.example.com"
            updated.enabled shouldBe false
            updated.hasApiKey shouldBe true
            invalidations[0] shouldBe 2
            requestRepo.settings.values.single().syncEnabled shouldBe false

            // Re-enabling clears a stale requestsEnabled=false source status
            val sourceInstanceId = requestRepo.settings.keys.single().second
            requestRepo.upsertSourceStatus(
                MediaRequestSourceStatusRecord(
                    sourceType = "seerr",
                    sourceInstanceId = sourceInstanceId,
                    requestsEnabled = false,
                    lastSyncedAtMs = 10_000L,
                ),
            )
            service.saveConfig(baseUrl = "https://requests.example.com", apiKey = null, enabled = true).shouldBeRight()
            requestRepo.findSourceStatus("seerr", sourceInstanceId).shouldBeRight().shouldBeNull()

            // Stored key is still resolved for testConnection when no override is supplied
            val testOutcome = service.testConnection().shouldBeRight()
            testOutcome.ok shouldBe true
            testOutcome.version shouldBe "2.3.0"
            client.lastTestBaseUrl shouldBe "https://requests.example.com"
            client.lastTestApiKey shouldBe initialApiKey

            // Control-character API key returns remapped apiKey validation error
            val badKey =
                service
                    .saveConfig(baseUrl = "https://requests.example.com", apiKey = "bad\nkey", enabled = true)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            badKey.fieldErrors shouldContainKey "apiKey"
        }

        test("testConnection validates missing inputs, prefers draft overrides, and surfaces upstream errors") {
            val client = StubMediaRequestClient()
            val (service, _, _) = newHarness(client = client)

            // Unconfigured with no overrides -> ValidationError on baseUrl
            service
                .testConnection()
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors shouldContainKey "baseUrl"

            // Base URL provided without key -> ValidationError on apiKey
            service
                .testConnection(baseUrlOverride = "http://seerr.local:5055", apiKeyOverride = null)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors shouldContainKey "apiKey"

            // Draft overrides take precedence over stored settings
            val savedKey = TestCredentials.apiKey(prefix = "seerr")
            val draftKey = TestCredentials.apiKey(prefix = "seerr")
            service.saveConfig(baseUrl = "http://saved.local:5055", apiKey = savedKey, enabled = true).shouldBeRight()
            service
                .testConnection(baseUrlOverride = "http://draft.local:5055", apiKeyOverride = draftKey)
                .shouldBeRight()
            client.lastTestBaseUrl shouldBe "http://draft.local:5055"
            client.lastTestApiKey shouldBe draftKey

            // Upstream failure propagates
            client.onTestConnection = { _, _ ->
                MiruError.UpstreamAuthError("seerr", "Invalid API key").left()
            }
            service.testConnection().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
        }

        test("deleteConfig removes settings and optionally clears cached Seerr requests without touching other sources") {
            val (service, requestRepo, invalidations) = newHarness()
            service
                .saveConfig(
                    baseUrl = "http://seerr.local:5055",
                    apiKey = TestCredentials.apiKey(prefix = "seerr"),
                    enabled = true,
                ).shouldBeRight()
            val savedInstanceId = requestRepo.settings.keys.single { it.first == "seerr" }.second
            requestRepo.upsertBatch(
                listOf(
                    MediaRequestCacheRecord(
                        id = "seerr-$savedInstanceId-10",
                        sourceType = "seerr",
                        sourceInstanceId = savedInstanceId,
                        externalRequestId = "10",
                        requestStatus = CanonicalRequestStatus.APPROVED,
                        mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                        is4k = false,
                        mediaType = CanonicalRequestMediaType.MOVIE,
                        requestedAtMs = 1_000L,
                        syncedAtMs = 2_000L,
                    ),
                    MediaRequestCacheRecord(
                        id = "seerr-env-orphan-11",
                        sourceType = "seerr",
                        sourceInstanceId = "env:seerr",
                        externalRequestId = "11",
                        requestStatus = CanonicalRequestStatus.APPROVED,
                        mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                        is4k = false,
                        mediaType = CanonicalRequestMediaType.MOVIE,
                        requestedAtMs = 1_000L,
                        syncedAtMs = 2_000L,
                    ),
                    MediaRequestCacheRecord(
                        id = "silo-srv-1-99",
                        sourceType = "silo",
                        sourceInstanceId = "srv-1",
                        serverId = "srv-1",
                        externalRequestId = "99",
                        requestStatus = CanonicalRequestStatus.PENDING,
                        mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                        is4k = false,
                        mediaType = CanonicalRequestMediaType.MOVIE,
                        requestedAtMs = 1_000L,
                        syncedAtMs = 2_000L,
                    ),
                ),
            ).shouldBeRight()
            service.getConfig().shouldBeRight().cachedRequestCount shouldBe 1L

            // Delete preserving cache
            val preserveRes = service.deleteConfig(clearCache = false).shouldBeRight()
            preserveRes.deletedConfig shouldBe true
            preserveRes.clearedCachedRequests shouldBe 0
            requestRepo.countBySourceType("seerr").shouldBeRight() shouldBe 2L
            requestRepo.countBySourceType("silo").shouldBeRight() shouldBe 1L

            // Re-save and delete clearing cache removes only Seerr rows (active + orphaned env:seerr)
            service
                .saveConfig(
                    baseUrl = "http://seerr.local:5055",
                    apiKey = TestCredentials.apiKey(prefix = "seerr"),
                    enabled = true,
                ).shouldBeRight()
            val clearRes = service.deleteConfig(clearCache = true).shouldBeRight()
            clearRes.deletedConfig shouldBe true
            clearRes.clearedCachedRequests shouldBe 2
            requestRepo.countBySourceType("seerr").shouldBeRight() shouldBe 0L
            requestRepo.countBySourceType("silo").shouldBeRight() shouldBe 1L
            requestRepo.findById("silo-srv-1-99").shouldBeRight().shouldNotBeNull()
            service.getConfig().shouldBeRight().configured shouldBe false
            invalidations[0] shouldBe 4
        }

        test("deleteConfig with clearCache clears Seerr reported issues and source statuses without touching Silo") {
            val issueRepo = InMemoryReportedIssueRepository()
            val (service, _, _) = newHarness(reportedIssueRepo = issueRepo)
            service
                .saveConfig(
                    baseUrl = "http://seerr.local:5055",
                    apiKey = TestCredentials.apiKey(prefix = "seerr"),
                    enabled = true,
                ).shouldBeRight()
            val seerrIssue =
                ReportedIssueCacheRecord(
                    id = "seerr-iss-1",
                    sourceType = "seerr",
                    sourceInstanceId = "int-1",
                    externalIssueId = "1",
                    status = CanonicalIssueStatus.OPEN,
                    category = CanonicalIssueCategory.AUDIO,
                    mediaType = CanonicalMediaType.MOVIE,
                    reportedAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                    firstSeenAtMs = 1_000L,
                    syncedAtMs = 2_000L,
                )
            val siloIssue =
                seerrIssue.copy(
                    id = "silo-iss-1",
                    sourceType = "silo",
                    sourceInstanceId = "srv-1",
                    serverId = "srv-1",
                )
            issueRepo.upsertBatch(listOf(seerrIssue, siloIssue)).shouldBeRight()
            issueRepo
                .upsertSourceStatus(
                    ReportedIssueSourceStatusRecord(
                        sourceType = "seerr",
                        sourceInstanceId = "int-1",
                        reportingEnabled = true,
                        accessMode = CanonicalAccessMode.FULL,
                        lastSyncedAtMs = 2_000L,
                    ),
                ).shouldBeRight()
            issueRepo
                .upsertSourceStatus(
                    ReportedIssueSourceStatusRecord(
                        sourceType = "silo",
                        sourceInstanceId = "srv-1",
                        serverId = "srv-1",
                        reportingEnabled = true,
                        accessMode = CanonicalAccessMode.FULL,
                        lastSyncedAtMs = 2_000L,
                    ),
                ).shouldBeRight()

            service.deleteConfig(clearCache = false).shouldBeRight()
            issueRepo.findById("seerr-iss-1").shouldBeRight().shouldNotBeNull()
            issueRepo.findSourceStatus("seerr", "int-1").shouldBeRight().shouldNotBeNull()

            service
                .saveConfig(
                    baseUrl = "http://seerr.local:5055",
                    apiKey = TestCredentials.apiKey(prefix = "seerr"),
                    enabled = true,
                ).shouldBeRight()
            service.deleteConfig(clearCache = true).shouldBeRight()
            issueRepo.findById("seerr-iss-1").shouldBeRight().shouldBeNull()
            issueRepo.findSourceStatus("seerr", "int-1").shouldBeRight().shouldBeNull()
            issueRepo.findById("silo-iss-1").shouldBeRight().shouldNotBeNull()
            issueRepo.findSourceStatus("silo", "srv-1").shouldBeRight().shouldNotBeNull()
        }

        test("persists, updates, validates, and clears externalUrl and showExternalUrlToViewers without re-entering API key") {
            val (service, _, _) = newHarness()
            val seerrKey = TestCredentials.apiKey(prefix = "seerr")

            // Reject invalid externalUrl with externalUrl field error
            val invalidExt =
                service
                    .saveConfig(
                        baseUrl = "http://seerr.local:5055",
                        apiKey = seerrKey,
                        enabled = true,
                        externalUrl = "https://seerr.example.com?bad=query",
                        showExternalUrlToViewers = true,
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            invalidExt.fieldErrors shouldContainKey "externalUrl"

            // Initial save with normalized externalUrl and default viewer flag (false)
            val created =
                service
                    .saveConfig(
                        baseUrl = "http://seerr.local:5055",
                        apiKey = seerrKey,
                        enabled = true,
                        externalUrl = "https://requests.example.com/",
                        showExternalUrlToViewers = false,
                    ).shouldBeRight()
            created.externalUrl shouldBe "https://requests.example.com"
            created.showExternalUrlToViewers shouldBe false

            // Toggle viewer visibility on without re-entering API key
            val enabledForViewers =
                service
                    .saveConfig(
                        baseUrl = "http://seerr.local:5055",
                        apiKey = null,
                        enabled = true,
                        externalUrl = "https://requests.example.com",
                        showExternalUrlToViewers = true,
                    ).shouldBeRight()
            enabledForViewers.hasApiKey shouldBe true
            enabledForViewers.externalUrl shouldBe "https://requests.example.com"
            enabledForViewers.showExternalUrlToViewers shouldBe true
            service.getConfig().shouldBeRight().showExternalUrlToViewers shouldBe true

            // Clearing externalUrl resets showExternalUrlToViewers back to false even if true was sent
            val cleared =
                service
                    .saveConfig(
                        baseUrl = "http://seerr.local:5055",
                        apiKey = null,
                        enabled = true,
                        externalUrl = "   ",
                        showExternalUrlToViewers = true,
                    ).shouldBeRight()
            cleared.externalUrl shouldBe null
            cleared.showExternalUrlToViewers shouldBe false
            cleared.hasApiKey shouldBe true
        }

        test("invokes onConfigEnabled callback only when saved with enabled=true") {
            val extRepo = InMemoryExternalIntegrationRepo()
            val extService =
                ExternalIntegrationService(
                    repository = extRepo,
                    encryptionKey = TEST_ENCRYPTION_KEY,
                    validateSsrfDns = false,
                    clock = { 10_000L },
                )
            var enabledTriggers = 0
            val service =
                SeerrIntegrationService(
                    externalIntegrationService = extService,
                    mediaRequestRepository = InMemoryMediaRequestRepo(),
                    mediaRequestClient = StubMediaRequestClient(),
                    encryptionKey = TEST_ENCRYPTION_KEY,
                    onConfigEnabled = { enabledTriggers += 1 },
                )

            service
                .saveConfig(
                    baseUrl = "http://seerr.local:5055",
                    apiKey = TestCredentials.apiKey(prefix = "seerr"),
                    enabled = false,
                ).shouldBeRight()
            enabledTriggers shouldBe 0

            service
                .saveConfig(
                    baseUrl = "http://seerr.local:5055",
                    apiKey = null,
                    enabled = true,
                ).shouldBeRight()
            enabledTriggers shouldBe 1
        }

        test(
            "env-managed Seerr exposes feature flags, allows override-free testConnection, " +
                "and rejects save/delete/override tests with 409",
        ) {
            val envSecret = TestCredentials.apiKey(prefix = "seerr-env")
            val declared =
                app.hononeko.miru.integration.DeclaredExternalIntegration(
                    type = IntegrationType.SEERR,
                    baseUrl = "http://seerr.local:5055",
                    secret = envSecret,
                    enabled = true,
                    configJson = """{"externalUrl":"https://requests.example.com","showExternalUrlToViewers":true,"issuesEnabled":false}""",
                )
            val extService =
                ExternalIntegrationService(
                    repository = InMemoryExternalIntegrationRepo(),
                    encryptionKey = null,
                    validateSsrfDns = false,
                    declaredIntegrations = mapOf(IntegrationType.SEERR to declared),
                )
            val service =
                SeerrIntegrationService(
                    externalIntegrationService = extService,
                    mediaRequestRepository = InMemoryMediaRequestRepo(),
                    mediaRequestClient = StubMediaRequestClient(),
                    encryptionKey = null,
                    allowTriageByConfig = false,
                )

            val cfg = service.getConfig().shouldBeRight()
            cfg.configured shouldBe true
            cfg.envManaged shouldBe true
            cfg.requestsEnabled shouldBe true
            cfg.issuesEnabled shouldBe false
            cfg.allowTriage shouldBe false
            cfg.externalUrl shouldBe "https://requests.example.com"
            cfg.showExternalUrlToViewers shouldBe true
            cfg.encryptionKeyConfigured shouldBe false

            // Override-free connection test succeeds
            service.testConnection(baseUrlOverride = null, apiKeyOverride = null).shouldBeRight().ok shouldBe true

            // Override connection test, save, and delete all fail with 409 Conflict
            service
                .testConnection(baseUrlOverride = "http://other:5055", apiKeyOverride = null)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            service
                .saveConfig(baseUrl = "http://other:5055", apiKey = envSecret, enabled = true)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            service
                .deleteConfig(clearCache = true)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
        }

        test("clamps response feature flags, skips disabled counts, and suppresses disabled callbacks") {
            val extRepo = InMemoryExternalIntegrationRepo()
            val extService =
                ExternalIntegrationService(
                    repository = extRepo,
                    encryptionKey = TEST_ENCRYPTION_KEY,
                    validateSsrfDns = false,
                    clock = { 10_000L },
                )
            var requestCountCalls = 0
            val reqRepo =
                object : InMemoryMediaRequestRepo() {
                    override suspend fun countBySource(): Either<MiruError.PersistenceError, Map<Pair<String, String>, Long>> {
                        requestCountCalls += 1
                        return Either.Right(mapOf("seerr" to "int-1" to 9L))
                    }
                }
            var reqEnabledCallbacks = 0
            var issueEnabledCallbacks = 0
            val service =
                SeerrIntegrationService(
                    externalIntegrationService = extService,
                    mediaRequestRepository = reqRepo,
                    mediaRequestClient = StubMediaRequestClient(),
                    encryptionKey = TEST_ENCRYPTION_KEY,
                    mediaRequestsEnabledByConfig = false,
                    reportedIssuesEnabledByConfig = true,
                    onConfigEnabled = { reqEnabledCallbacks += 1 },
                    onIssuesEnabled = { issueEnabledCallbacks += 1 },
                )

            val saved =
                service
                    .saveConfig(
                        baseUrl = "http://seerr.local:5055",
                        apiKey = TestCredentials.apiKey(prefix = "seerr-clamp"),
                        enabled = true,
                        requestsEnabled = true,
                        issuesEnabled = true,
                    ).shouldBeRight()
            saved.requestsEnabled shouldBe false
            saved.issuesEnabled shouldBe true
            saved.enabled shouldBe true
            saved.cachedRequestCount shouldBe 0L
            reqEnabledCallbacks shouldBe 0
            issueEnabledCallbacks shouldBe 1
            requestCountCalls shouldBe 0

            val fetched = service.getConfig().shouldBeRight()
            fetched.requestsEnabled shouldBe false
            fetched.issuesEnabled shouldBe true
            fetched.enabled shouldBe true
            fetched.cachedRequestCount shouldBe 0L
            requestCountCalls shouldBe 0
        }

        test("saveConfig preserves raw persisted DB feature flags when env feature flags are disabled") {
            val extRepo = InMemoryExternalIntegrationRepo()
            val reqRepo = InMemoryMediaRequestRepo()
            val extService =
                ExternalIntegrationService(
                    repository = extRepo,
                    encryptionKey = TEST_ENCRYPTION_KEY,
                    validateSsrfDns = false,
                    clock = { 10_000L },
                )
            val fullService =
                SeerrIntegrationService(
                    externalIntegrationService = extService,
                    mediaRequestRepository = reqRepo,
                    mediaRequestClient = StubMediaRequestClient(),
                    encryptionKey = TEST_ENCRYPTION_KEY,
                    mediaRequestsEnabledByConfig = true,
                    reportedIssuesEnabledByConfig = true,
                )
            // 1. Seed initial config with requestsEnabled=true, issuesEnabled=true and baselineRequired=false
            fullService
                .saveConfig(
                    baseUrl = "http://seerr.local:5055",
                    apiKey = TestCredentials.apiKey(prefix = "seerr-preserve"),
                    enabled = true,
                    requestsEnabled = true,
                    issuesEnabled = true,
                ).shouldBeRight()
            val initialSettings = reqRepo.settings.values.single()
            initialSettings.syncEnabled shouldBe true
            initialSettings.baselineRequired shouldBe false

            // 2. Restart with ENABLE_MEDIA_REQUESTS=false; getConfig() masks requestsEnabled=false
            val requestsOffService =
                SeerrIntegrationService(
                    externalIntegrationService = extService,
                    mediaRequestRepository = reqRepo,
                    mediaRequestClient = StubMediaRequestClient(),
                    encryptionKey = TEST_ENCRYPTION_KEY,
                    mediaRequestsEnabledByConfig = false,
                    reportedIssuesEnabledByConfig = true,
                )
            val masked = requestsOffService.getConfig().shouldBeRight()
            masked.requestsEnabled shouldBe false
            masked.issuesEnabled shouldBe true

            // Saving an unrelated field (round-tripping masked requestsEnabled=false) preserves
            // persisted DB syncEnabled=true and baselineRequired=false.
            requestsOffService
                .saveConfig(
                    baseUrl = "http://seerr.local:5055",
                    externalUrl = "https://requests.example.com",
                    enabled = true,
                    requestsEnabled = masked.requestsEnabled,
                    issuesEnabled = true,
                ).shouldBeRight()
            reqRepo.settings.values.single().syncEnabled shouldBe true
            reqRepo.settings.values.single().baselineRequired shouldBe false
            fullService.getConfig().shouldBeRight().requestsEnabled shouldBe true

            // 3. Disable requestsEnabled in DB, then save with ENABLE_MEDIA_REQUESTS=false omitting requestsEnabled
            fullService
                .saveConfig(
                    baseUrl = "http://seerr.local:5055",
                    enabled = true,
                    requestsEnabled = false,
                    issuesEnabled = true,
                ).shouldBeRight()
            val sourceId = reqRepo.settings.keys.single().second
            reqRepo.upsertSourceStatus(
                MediaRequestSourceStatusRecord(
                    sourceType = "seerr",
                    sourceInstanceId = sourceId,
                    requestsEnabled = false,
                    lastSyncedAtMs = 10_000L,
                ),
            )
            requestsOffService
                .saveConfig(
                    baseUrl = "http://seerr.local:5055",
                    externalUrl = "https://requests2.example.com",
                    enabled = true,
                    requestsEnabled = null,
                    issuesEnabled = true,
                ).shouldBeRight()
            reqRepo.settings.values.single().syncEnabled shouldBe false
            reqRepo.findSourceStatus("seerr", sourceId).shouldBeRight().shouldNotBeNull()
        }
    })
