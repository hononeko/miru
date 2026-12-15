package app.hononeko.miru.service

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalIntegrationTestResult
import app.hononeko.miru.integration.ExternalIntegrationUpsertInput
import app.hononeko.miru.integration.ExternalMediaAvailabilityStatus
import app.hononeko.miru.integration.ExternalMediaRequest
import app.hononeko.miru.integration.ExternalMediaRequestPage
import app.hononeko.miru.integration.ExternalMediaRequester
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.ExternalRequestStatus
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.integration.MediaRequestClientPort
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.ExternalIntegrationRecord
import app.hononeko.miru.persistence.model.RequestFunnelFilter
import app.hononeko.miru.persistence.model.RequestFunnelReportRecord
import app.hononeko.miru.persistence.model.SeerrRequestCacheRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.ZombieRequestFilter
import app.hononeko.miru.persistence.model.ZombieRequestReportRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.SeerrRequestRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.yield
import java.lang.reflect.Proxy

private const val SYNC_TEST_KEY = "seerr-request-sync-service-test-encryption-key-32!!"

private class SyncTestIntegrationRepo : ExternalIntegrationRepository {
    val store = LinkedHashMap<IntegrationType, ExternalIntegrationRecord>()

    override suspend fun findAll() = store.values.toList().right()

    override suspend fun findById(id: String) = store.values.firstOrNull { it.id == id }.right()

    override suspend fun findByType(type: IntegrationType) = store[type].right()

    override suspend fun upsert(record: ExternalIntegrationRecord): Either<MiruError.PersistenceError, ExternalIntegrationRecord> {
        store[record.integrationType] = record
        return record.right()
    }

    override suspend fun deleteByType(type: IntegrationType) = (store.remove(type) != null).right()
}

private class SyncTestSeerrRequestRepo : SeerrRequestRepository {
    val store = LinkedHashMap<Long, SeerrRequestCacheRecord>()

    override suspend fun findAll() =
        store.values.sortedWith(compareByDescending<SeerrRequestCacheRecord> { it.requestedAtMs }.thenByDescending { it.requestId }).right()

    override suspend fun findByRequestId(requestId: Long) = store[requestId].right()

    override suspend fun upsertBatch(records: Collection<SeerrRequestCacheRecord>): Either<MiruError.PersistenceError, Int> {
        records.forEach { store[it.requestId] = it }
        return records.size.right()
    }

    override suspend fun pruneNotIn(activeRequestIds: Set<Long>): Either<MiruError.PersistenceError, Int> {
        val stale = store.keys.filter { it !in activeRequestIds }
        stale.forEach { store.remove(it) }
        return stale.size.right()
    }

    override suspend fun deleteAll(): Either<MiruError.PersistenceError, Int> {
        val count = store.size
        store.clear()
        return count.right()
    }

    override suspend fun count() = store.size.toLong().right()

    override suspend fun findZombieRequests(filter: ZombieRequestFilter) = ZombieRequestReportRecord.EMPTY.right()

    override suspend fun analyzeRequestFunnel(filter: RequestFunnelFilter) = RequestFunnelReportRecord.EMPTY.right()
}

@Suppress("UNCHECKED_CAST")
private fun stubLibraryRepository(
    guidMapByType: Map<String, Map<String, Long>> = emptyMap(),
    keyMapByType: Map<String, Map<String, Long>> = emptyMap(),
): LibraryRepository =
    Proxy.newProxyInstance(
        LibraryRepository::class.java.classLoader,
        arrayOf(LibraryRepository::class.java),
    ) { _, method, args ->
        when (method.name) {
            "resolveMediaEntityIdsByExternalGuids" -> {
                val mediaType = args[0] as String
                val guids = args[1] as Collection<String>
                val table = guidMapByType[mediaType].orEmpty()
                guids.mapNotNull { g -> table[g]?.let { g to it } }.toMap().right()
            }
            "resolveMediaEntityIdsByRatingKeys" -> {
                val mediaType = args[0] as String
                val keys = args[1] as Collection<String>
                val table = keyMapByType[mediaType].orEmpty()
                keys.mapNotNull { k -> table[k]?.let { k to it } }.toMap().right()
            }
            else -> error("Unexpected LibraryRepository call: ${method.name}")
        }
    } as LibraryRepository

@Suppress("UNCHECKED_CAST")
private fun stubUserRepository(users: List<UserRecord>): UserRepository =
    Proxy.newProxyInstance(
        UserRepository::class.java.classLoader,
        arrayOf(UserRepository::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "findAll" -> users.right()
            else -> error("Unexpected UserRepository call: ${method.name}")
        }
    } as UserRepository

@Suppress("UNCHECKED_CAST")
private fun stubAuthAccountRepository(
    links: Map<String, String>,
    accounts: List<AuthAccountRecord>,
): AuthAccountRepository =
    Proxy.newProxyInstance(
        AuthAccountRepository::class.java.classLoader,
        arrayOf(AuthAccountRepository::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "findAllMediaUserLinks" -> links.right()
            "findAll" -> accounts.right()
            else -> error("Unexpected AuthAccountRepository call: ${method.name}")
        }
    } as AuthAccountRepository

class SeerrRequestSyncServiceTest :
    FunSpec({
        test("skips cleanly when unconfigured or disabled and errors if stored secret is missing") {
            val integrationRepo = SyncTestIntegrationRepo()
            val externalService =
                ExternalIntegrationService(
                    repository = integrationRepo,
                    encryptionKey = SYNC_TEST_KEY,
                    validateSsrfDns = false,
                )
            val seerrRepo = SyncTestSeerrRequestRepo()
            val client =
                object : MediaRequestClientPort {
                    override suspend fun testConnection(baseUrl: String, apiKey: String) =
                        ExternalIntegrationTestResult(ok = true).right()

                    override suspend fun fetchRequestsPage(baseUrl: String, apiKey: String, take: Int, skip: Int) =
                        error("should not fetch when skipped")
                }

            val syncService =
                SeerrRequestSyncService(
                    externalIntegrationService = externalService,
                    mediaRequestClient = client,
                    seerrRequestRepository = seerrRepo,
                    libraryRepository = stubLibraryRepository(),
                    userRepository = stubUserRepository(emptyList()),
                    authAccountRepository = stubAuthAccountRepository(emptyMap(), emptyList()),
                )

            syncService.runScheduledSync().shouldBeRight() shouldBe "Seerr integration is not configured"

            externalService
                .upsert(
                    IntegrationType.SEERR,
                    ExternalIntegrationUpsertInput(baseUrl = "http://seerr.local:5055", secret = "key-1", enabled = false),
                ).shouldBeRight()
            syncService.runScheduledSync().shouldBeRight() shouldBe "Seerr integration is disabled"

            // Record enabled without encrypted secret fails cleanly
            externalService
                .upsert(
                    IntegrationType.SEERR,
                    ExternalIntegrationUpsertInput(baseUrl = "http://seerr.local:5055", clearSecret = true, enabled = true),
                ).shouldBeRight()
            syncService.syncAll().shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
        }

        test("paginates requests, resolves media graph GUIDs/ratingKeys and users/accounts, prunes stale rows, and invalidates cache") {
            val integrationRepo = SyncTestIntegrationRepo()
            val externalService =
                ExternalIntegrationService(
                    repository = integrationRepo,
                    encryptionKey = SYNC_TEST_KEY,
                    validateSsrfDns = false,
                )
            externalService
                .upsert(
                    IntegrationType.SEERR,
                    ExternalIntegrationUpsertInput(baseUrl = "http://seerr.local:5055", secret = "seerr-key", enabled = true),
                ).shouldBeRight()

            val seerrRepo = SyncTestSeerrRequestRepo()
            // Pre-existing stale request that should be pruned after sync
            seerrRepo.upsertBatch(
                listOf(
                    SeerrRequestCacheRecord(
                        requestId = 999L,
                        requestStatus = ExternalRequestStatus.APPROVED,
                        mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                        is4k = false,
                        mediaType = ExternalMediaType.MOVIE,
                        requestedAtMs = 1_000L,
                        syncedAtMs = 1_000L,
                    ),
                ),
            ).shouldBeRight()

            val page1Requests =
                listOf(
                    // Matched via tmdb:// + plexId -> linked auth account
                    ExternalMediaRequest(
                        requestId = 101L,
                        status = ExternalRequestStatus.APPROVED,
                        mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                        is4k = false,
                        mediaType = ExternalMediaType.MOVIE,
                        tmdbId = 603L,
                        requester =
                            ExternalMediaRequester(
                                externalUserId = 1L,
                                plexId = "42001",
                                email = "alice@example.com",
                                displayName = "Alice",
                            ),
                        requestedAtMs = 10_000L,
                        availableAtMs = 12_000L,
                    ),
                    // Matched via tvdb:// (TV -> show) + hyphenated Jellyfin UUID -> compact UUID user
                    ExternalMediaRequest(
                        requestId = 102L,
                        status = ExternalRequestStatus.COMPLETED,
                        mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                        is4k = false,
                        mediaType = ExternalMediaType.TV,
                        tvdbId = 81189L,
                        requester =
                            ExternalMediaRequester(
                                externalUserId = 2L,
                                jellyfinUserId = "a1b2c3d4-e5f6-4708-8901-23456789abcd",
                                displayName = "Bob",
                            ),
                        requestedAtMs = 20_000L,
                        availableAtMs = 25_000L,
                    ),
                )
            val page2Requests =
                listOf(
                    // Matched via 4K ratingKey fallback + email fallback to account without media user
                    ExternalMediaRequest(
                        requestId = 103L,
                        status = ExternalRequestStatus.APPROVED,
                        mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                        is4k = true,
                        mediaType = ExternalMediaType.MOVIE,
                        tmdbId = 999999L,
                        ratingKey4k = "rk-4k-dune",
                        requester =
                            ExternalMediaRequester(
                                externalUserId = 3L,
                                email = "CAROL@EXAMPLE.COM",
                                displayName = "Carol",
                            ),
                        requestedAtMs = 30_000L,
                        availableAtMs = 35_000L,
                    ),
                    // Unmatched media + unmatched user
                    ExternalMediaRequest(
                        requestId = 104L,
                        status = ExternalRequestStatus.PENDING,
                        mediaStatus = ExternalMediaAvailabilityStatus.PENDING,
                        is4k = false,
                        mediaType = ExternalMediaType.MOVIE,
                        tmdbId = 777777L,
                        requester = ExternalMediaRequester(externalUserId = 4L, displayName = "Ghost"),
                        requestedAtMs = 40_000L,
                        availableAtMs = null,
                    ),
                )

            val client =
                object : MediaRequestClientPort {
                    override suspend fun testConnection(baseUrl: String, apiKey: String) =
                        ExternalIntegrationTestResult(ok = true).right()

                    override suspend fun fetchRequestsPage(
                        baseUrl: String,
                        apiKey: String,
                        take: Int,
                        skip: Int,
                    ): Either<MiruError, ExternalMediaRequestPage> {
                        baseUrl shouldBe "http://seerr.local:5055"
                        apiKey shouldBe "seerr-key"
                        return when (skip) {
                            0 -> ExternalMediaRequestPage(page = 1, totalPages = 2, totalResults = 4, results = page1Requests).right()
                            2 -> ExternalMediaRequestPage(page = 2, totalPages = 2, totalResults = 4, results = page2Requests).right()
                            else -> ExternalMediaRequestPage(page = 3, totalPages = 2, totalResults = 4, results = emptyList()).right()
                        }
                    }
                }

            val libraryRepo =
                stubLibraryRepository(
                    guidMapByType =
                        mapOf(
                            "movie" to mapOf("tmdb://603" to 5001L),
                            "show" to mapOf("tvdb://81189" to 5002L),
                        ),
                    keyMapByType =
                        mapOf(
                            "movie" to mapOf("rk-4k-dune" to 5003L),
                        ),
                )
            val users =
                listOf(
                    // Deactivated user with same external id should lose to active user
                    UserRecord(
                        id = "u-alice-old",
                        serverId = "srv-plex",
                        externalUserId = "42001",
                        username = "alice_old",
                        email = "alice@example.com",
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                        deactivatedAtMs = 5L,
                    ),
                    UserRecord(
                        id = "u-alice-active",
                        serverId = "srv-plex",
                        externalUserId = "42001",
                        username = "alice",
                        email = "alice@example.com",
                        createdAtMs = 2L,
                        updatedAtMs = 2L,
                    ),
                    UserRecord(
                        id = "u-bob-jf",
                        serverId = "srv-jf",
                        externalUserId = "a1b2c3d4e5f64708890123456789abcd",
                        username = "bob",
                        createdAtMs = 3L,
                        updatedAtMs = 3L,
                    ),
                )
            val accounts =
                listOf(
                    AuthAccountRecord(
                        id = "acc-alice",
                        username = "alice",
                        usernameNormalized = "alice",
                        email = "alice@example.com",
                        passwordHash = "h",
                        role = "USER",
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                    AuthAccountRecord(
                        id = "acc-carol",
                        username = "carol",
                        usernameNormalized = "carol",
                        email = "carol@example.com",
                        passwordHash = "h",
                        role = "USER",
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                )

            var cacheInvalidated = 0
            val syncService =
                SeerrRequestSyncService(
                    externalIntegrationService = externalService,
                    mediaRequestClient = client,
                    seerrRequestRepository = seerrRepo,
                    libraryRepository = libraryRepo,
                    userRepository = stubUserRepository(users),
                    authAccountRepository = stubAuthAccountRepository(mapOf("u-alice-active" to "acc-alice"), accounts),
                    onSyncCompleted = { cacheInvalidated += 1 },
                    pageSize = 2,
                    clock = { 99_000L },
                )

            val summary = syncService.syncAll().shouldBeRight()
            summary.syncedCount shouldBe 4
            summary.matchedMediaCount shouldBe 3
            summary.matchedUserCount shouldBe 3
            summary.prunedCount shouldBe 1
            summary.pagesFetched shouldBe 2
            summary.formatJobSummary() shouldBe "Synced 4 Seerr requests (3 matched media, 3 matched users), pruned 1 removed"
            cacheInvalidated shouldBe 1

            seerrRepo.findByRequestId(999L).shouldBeRight() shouldBe null

            val r101 = seerrRepo.findByRequestId(101L).shouldBeRight().shouldNotBeNull()
            r101.mediaEntityId shouldBe 5001L
            r101.miruUserId shouldBe "u-alice-active"
            r101.miruAccountId shouldBe "acc-alice"
            r101.syncedAtMs shouldBe 99_000L

            val r102 = seerrRepo.findByRequestId(102L).shouldBeRight().shouldNotBeNull()
            r102.mediaEntityId shouldBe 5002L
            r102.miruUserId shouldBe "u-bob-jf"
            r102.miruAccountId shouldBe null

            val r103 = seerrRepo.findByRequestId(103L).shouldBeRight().shouldNotBeNull()
            r103.mediaEntityId shouldBe 5003L
            r103.miruUserId shouldBe null
            r103.miruAccountId shouldBe "acc-carol"

            val r104 = seerrRepo.findByRequestId(104L).shouldBeRight().shouldNotBeNull()
            r104.mediaEntityId shouldBe null
            r104.miruUserId shouldBe null
            r104.miruAccountId shouldBe null
        }

        test("rejects overlapping syncAll runs with Conflict") {
            val integrationRepo = SyncTestIntegrationRepo()
            val externalService =
                ExternalIntegrationService(
                    repository = integrationRepo,
                    encryptionKey = SYNC_TEST_KEY,
                    validateSsrfDns = false,
                )
            externalService
                .upsert(
                    IntegrationType.SEERR,
                    ExternalIntegrationUpsertInput(baseUrl = "http://seerr.local:5055", secret = "seerr-key", enabled = true),
                ).shouldBeRight()

            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val blockingClient =
                object : MediaRequestClientPort {
                    override suspend fun testConnection(baseUrl: String, apiKey: String) =
                        ExternalIntegrationTestResult(ok = true).right()

                    override suspend fun fetchRequestsPage(
                        baseUrl: String,
                        apiKey: String,
                        take: Int,
                        skip: Int,
                    ): Either<MiruError, ExternalMediaRequestPage> {
                        started.complete(Unit)
                        release.await()
                        return ExternalMediaRequestPage(1, 1, 0, emptyList()).right()
                    }
                }
            val syncService =
                SeerrRequestSyncService(
                    externalIntegrationService = externalService,
                    mediaRequestClient = blockingClient,
                    seerrRequestRepository = SyncTestSeerrRequestRepo(),
                    libraryRepository = stubLibraryRepository(),
                    userRepository = stubUserRepository(emptyList()),
                    authAccountRepository = stubAuthAccountRepository(emptyMap(), emptyList()),
                )

            val first = async { syncService.syncAll() }
            started.await()
            yield()
            syncService.syncAll().shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
            release.complete(Unit)
            first.await().shouldBeRight().formatJobSummary() shouldBe "Synced 0 Seerr requests (0 matched media, 0 matched users)"
        }
    })
