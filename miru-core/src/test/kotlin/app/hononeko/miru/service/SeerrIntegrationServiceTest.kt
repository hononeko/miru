package app.hononeko.miru.service

import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalIntegrationTestResult
import app.hononeko.miru.integration.ExternalMediaRequestPage
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.integration.MediaRequestClientPort
import app.hononeko.miru.persistence.model.ExternalIntegrationRecord
import app.hononeko.miru.persistence.model.RequestFunnelFilter
import app.hononeko.miru.persistence.model.RequestFunnelReportRecord
import app.hononeko.miru.persistence.model.SeerrRequestCacheRecord
import app.hononeko.miru.persistence.model.ZombieRequestFilter
import app.hononeko.miru.persistence.model.ZombieRequestReportRecord
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository
import app.hononeko.miru.persistence.repository.SeerrRequestRepository
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldContainKey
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

private class InMemorySeerrRequestRepo : SeerrRequestRepository {
    val store = LinkedHashMap<Long, SeerrRequestCacheRecord>()

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<SeerrRequestCacheRecord>> =
        store.values.sortedWith(compareByDescending<SeerrRequestCacheRecord> { it.requestedAtMs }.thenByDescending { it.requestId }).right()

    override suspend fun findByRequestId(requestId: Long): Either<MiruError.PersistenceError, SeerrRequestCacheRecord?> =
        store[requestId].right()

    override suspend fun upsertBatch(records: Collection<SeerrRequestCacheRecord>): Either<MiruError.PersistenceError, Int> {
        for (record in records) {
            store[record.requestId] = record
        }
        return records.size.right()
    }

    override suspend fun pruneNotIn(activeRequestIds: Set<Long>): Either<MiruError.PersistenceError, Int> {
        val stale = store.keys.filter { it !in activeRequestIds }
        stale.forEach { store.remove(it) }
        return stale.size.right()
    }

    override suspend fun deleteAll(): Either<MiruError.PersistenceError, Int> {
        val size = store.size
        store.clear()
        return size.right()
    }

    override suspend fun count(): Either<MiruError.PersistenceError, Long> = store.size.toLong().right()

    override suspend fun findZombieRequests(filter: ZombieRequestFilter): Either<MiruError.PersistenceError, ZombieRequestReportRecord> =
        ZombieRequestReportRecord.EMPTY.right()

    override suspend fun analyzeRequestFunnel(filter: RequestFunnelFilter): Either<MiruError.PersistenceError, RequestFunnelReportRecord> =
        RequestFunnelReportRecord.EMPTY.right()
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
        ): Triple<SeerrIntegrationService, InMemorySeerrRequestRepo, IntArray> {
            val integrationRepo = InMemoryExternalIntegrationRepo()
            val seerrRepo = InMemorySeerrRequestRepo()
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
                    seerrRequestRepository = seerrRepo,
                    mediaRequestClient = client,
                    encryptionKey = encryptionKey,
                    onConfigChanged = { invalidations[0] += 1 },
                )
            return Triple(service, seerrRepo, invalidations)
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
            val (service, _, invalidations) = newHarness(client = client)

            // Initial save without API key fails with apiKey field error
            val missingKey =
                service
                    .saveConfig(baseUrl = "http://seerr.local:5055", apiKey = "   ", enabled = true)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            missingKey.message shouldBe "Seerr API key is required"
            missingKey.fieldErrors shouldContainKey "apiKey"

            // Initial save with API key succeeds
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

            // Update URL & pause sync while leaving apiKey blank preserves stored key
            val updated =
                service
                    .saveConfig(baseUrl = "https://requests.example.com", apiKey = null, enabled = false)
                    .shouldBeRight()
            updated.baseUrl shouldBe "https://requests.example.com"
            updated.enabled shouldBe false
            updated.hasApiKey shouldBe true
            invalidations[0] shouldBe 2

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

        test("deleteConfig removes settings and optionally clears cached requests") {
            val (service, seerrRepo, invalidations) = newHarness()
            service
                .saveConfig(
                    baseUrl = "http://seerr.local:5055",
                    apiKey = TestCredentials.apiKey(prefix = "seerr"),
                    enabled = true,
                ).shouldBeRight()
            seerrRepo.upsertBatch(
                listOf(
                    SeerrRequestCacheRecord(
                        requestId = 10L,
                        requestStatus = app.hononeko.miru.integration.ExternalRequestStatus.APPROVED,
                        mediaStatus = app.hononeko.miru.integration.ExternalMediaAvailabilityStatus.AVAILABLE,
                        is4k = false,
                        mediaType = app.hononeko.miru.integration.ExternalMediaType.MOVIE,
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
            seerrRepo.count().shouldBeRight() shouldBe 1L

            // Re-save and delete clearing cache
            service
                .saveConfig(
                    baseUrl = "http://seerr.local:5055",
                    apiKey = TestCredentials.apiKey(prefix = "seerr"),
                    enabled = true,
                ).shouldBeRight()
            val clearRes = service.deleteConfig(clearCache = true).shouldBeRight()
            clearRes.deletedConfig shouldBe true
            clearRes.clearedCachedRequests shouldBe 1
            seerrRepo.count().shouldBeRight() shouldBe 0L
            service.getConfig().shouldBeRight().configured shouldBe false
            invalidations[0] shouldBe 4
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
    })
