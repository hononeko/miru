package app.hononeko.miru.service

import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.canonical.CanonicalSourceAvailability
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.canonical.CanonicalUnconfiguredSource
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.persistence.model.AuthAccountProfileRecord
import app.hononeko.miru.persistence.model.ExternalIntegrationRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.RequestFunnelFilter
import app.hononeko.miru.persistence.model.RequestFunnelReportRecord
import app.hononeko.miru.persistence.model.SeerrRequestCacheRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.ZombieRequestFilter
import app.hononeko.miru.persistence.model.ZombieRequestItemRecord
import app.hononeko.miru.persistence.model.ZombieRequestReportRecord
import app.hononeko.miru.persistence.model.ZombieRequestScope
import app.hononeko.miru.persistence.model.ZombieRequestSort
import app.hononeko.miru.persistence.model.ZombieRequesterBreakdownRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.SeerrRequestRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.lang.reflect.Proxy

private const val DAY_MS = 86_400_000L
private const val FIXED_NOW_MS = 1_760_000_000_000L

private val ADMIN_PRINCIPAL =
    MiruPrincipal(
        accountId = "acc-admin",
        username = "admin",
        role = MiruRole.ADMIN,
        authSource = AuthSource.SESSION_COOKIE,
    )

private val USER_PRINCIPAL =
    MiruPrincipal(
        accountId = "acc-user",
        username = "viewer",
        role = MiruRole.USER,
        authSource = AuthSource.SESSION_COOKIE,
    )

private class FakeExternalIntegrationRepo(
    var record: ExternalIntegrationRecord? = null,
) : ExternalIntegrationRepository {
    override suspend fun findAll(): Either<MiruError.PersistenceError, List<ExternalIntegrationRecord>> =
        listOfNotNull(record).right()

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, ExternalIntegrationRecord?> =
        record?.takeIf { it.id == id }.right()

    override suspend fun findByType(type: IntegrationType): Either<MiruError.PersistenceError, ExternalIntegrationRecord?> =
        record?.takeIf { it.integrationType == type }.right()

    override suspend fun upsert(record: ExternalIntegrationRecord): Either<MiruError.PersistenceError, ExternalIntegrationRecord> {
        this.record = record
        return record.right()
    }

    override suspend fun deleteByType(type: IntegrationType): Either<MiruError.PersistenceError, Boolean> {
        val existed = record?.integrationType == type
        if (existed) record = null
        return existed.right()
    }
}

private class FakeZombieSeerrRepo(
    var cachedCount: Long = 0L,
    var report: ZombieRequestReportRecord = ZombieRequestReportRecord.EMPTY,
) : SeerrRequestRepository {
    var lastFilter: ZombieRequestFilter? = null
    var queryCount: Int = 0

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<SeerrRequestCacheRecord>> =
        emptyList<SeerrRequestCacheRecord>().right()

    override suspend fun findByRequestId(requestId: Long): Either<MiruError.PersistenceError, SeerrRequestCacheRecord?> = null.right()

    override suspend fun upsertBatch(records: Collection<SeerrRequestCacheRecord>): Either<MiruError.PersistenceError, Int> = 0.right()

    override suspend fun pruneNotIn(activeRequestIds: Set<Long>): Either<MiruError.PersistenceError, Int> = 0.right()

    override suspend fun deleteAll(): Either<MiruError.PersistenceError, Int> = 0.right()

    override suspend fun count(): Either<MiruError.PersistenceError, Long> = cachedCount.right()

    override suspend fun findZombieRequests(filter: ZombieRequestFilter): Either<MiruError.PersistenceError, ZombieRequestReportRecord> {
        lastFilter = filter
        queryCount += 1
        return report.right()
    }

    override suspend fun analyzeRequestFunnel(filter: RequestFunnelFilter): Either<MiruError.PersistenceError, RequestFunnelReportRecord> =
        RequestFunnelReportRecord.EMPTY.right()
}

@Suppress("UNCHECKED_CAST")
private fun stubMediaServerRepo(servers: List<MediaServerRecord>): MediaServerRepository =
    Proxy.newProxyInstance(
        MediaServerRepository::class.java.classLoader,
        arrayOf(MediaServerRepository::class.java),
    ) { _, method, args ->
        when (method.name) {
            "findAll" -> servers.right()
            "findByIdOrSlug" -> {
                val ref = args[0] as String
                servers.firstOrNull { it.id == ref || it.slug == ref }.right()
            }
            else -> error("Unexpected MediaServerRepository method: ${method.name}")
        }
    } as MediaServerRepository

@Suppress("UNCHECKED_CAST")
private fun stubUserRepo(users: List<UserRecord>): UserRepository =
    Proxy.newProxyInstance(
        UserRepository::class.java.classLoader,
        arrayOf(UserRepository::class.java),
    ) { _, method, args ->
        when (method.name) {
            "findByIds" -> {
                val ids = (args[0] as Collection<String>).toSet()
                users.filter { it.id in ids }.right()
            }
            else -> error("Unexpected UserRepository method: ${method.name}")
        }
    } as UserRepository

@Suppress("UNCHECKED_CAST")
private fun stubAuthAccountRepo(
    profiles: Map<String, AuthAccountProfileRecord>,
    mediaUserToAccount: Map<String, String> = emptyMap(),
): AuthAccountRepository =
    Proxy.newProxyInstance(
        AuthAccountRepository::class.java.classLoader,
        arrayOf(AuthAccountRepository::class.java),
    ) { _, method, args ->
        when (method.name) {
            "findProfilesByIds" -> {
                val ids = (args[0] as Collection<String>).toSet()
                profiles.filterKeys { it in ids }.right()
            }
            "findAccountIdsByMediaUserIds" -> {
                val ids = (args[0] as Collection<String>).toSet()
                mediaUserToAccount.filterKeys { it in ids }.right()
            }
            "findLinkedMediaUserIds" -> {
                val accountId = args[0] as String
                mediaUserToAccount.entries
                    .filter { it.value == accountId }
                    .mapTo(LinkedHashSet()) { it.key }
                    .right()
            }
            "findAllMediaUserLinks" -> mediaUserToAccount.right()
            else -> error("Unexpected AuthAccountRepository method: ${method.name}")
        }
    } as AuthAccountRepository

class ZombieRequestServiceTest :
    FunSpec({
        test("rejects non-admin callers with Forbidden") {
            val service =
                ZombieRequestService(
                    externalIntegrationRepository = FakeExternalIntegrationRepo(),
                    seerrRequestRepository = FakeZombieSeerrRepo(),
                    mediaServerRepository = stubMediaServerRepo(emptyList()),
                    userRepository = stubUserRepo(emptyList()),
                    authAccountRepository = stubAuthAccountRepo(emptyMap()),
                    clock = { FIXED_NOW_MS },
                )

            service.getZombieRequests(USER_PRINCIPAL).shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
        }

        test("validates unwatchedDays, scope, mediaType, sort, limit, and offset") {
            val service =
                ZombieRequestService(
                    externalIntegrationRepository = FakeExternalIntegrationRepo(),
                    seerrRequestRepository = FakeZombieSeerrRepo(),
                    mediaServerRepository = stubMediaServerRepo(emptyList()),
                    userRepository = stubUserRepo(emptyList()),
                    authAccountRepository = stubAuthAccountRepo(emptyMap()),
                    clock = { FIXED_NOW_MS },
                )

            service.getZombieRequests(ADMIN_PRINCIPAL, unwatchedDays = 0).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            service.getZombieRequests(ADMIN_PRINCIPAL, unwatchedDays = 4_000).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            service.getZombieRequests(ADMIN_PRINCIPAL, limit = 0).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            service.getZombieRequests(ADMIN_PRINCIPAL, limit = 501).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            service.getZombieRequests(ADMIN_PRINCIPAL, offset = -1).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            service.getZombieRequests(ADMIN_PRINCIPAL, scopeRaw = "everyone").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            service
                .getZombieRequests(ADMIN_PRINCIPAL, mediaTypeRaw = "music")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            service.getZombieRequests(ADMIN_PRINCIPAL, sortRaw = "title_asc").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
        }

        test("returns unconfigured result without querying cache when Seerr is not configured") {
            val seerrRepo = FakeZombieSeerrRepo(cachedCount = 42L)
            val service =
                ZombieRequestService(
                    externalIntegrationRepository = FakeExternalIntegrationRepo(record = null),
                    seerrRequestRepository = seerrRepo,
                    mediaServerRepository = stubMediaServerRepo(emptyList()),
                    userRepository = stubUserRepo(emptyList()),
                    authAccountRepository = stubAuthAccountRepo(emptyMap()),
                    clock = { FIXED_NOW_MS },
                )

            val result = service.getZombieRequests(ADMIN_PRINCIPAL, unwatchedDays = 90).shouldBeRight()
            result.seerrConfigured shouldBe false
            result.seerrEnabled shouldBe false
            result.cachedRequestCount shouldBe 0L
            result.unwatchedDays shouldBe 90
            result.scope shouldBe ZombieRequestScope.ANYONE
            result.sort shouldBe ZombieRequestSort.SIZE_DESC
            result.items.shouldBeEmpty()
            seerrRepo.queryCount shouldBe 0
        }

        test("resolves server slug, canonical Miru display names, and daysSinceAvailable") {
            val server =
                MediaServerRecord(
                    id = "srv-plex-uuid",
                    slug = "home-plex",
                    name = "Home Plex",
                    serverType = "PLEX",
                    machineId = "mach-1",
                    baseUrl = "http://plex:32400",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            val userAlice =
                UserRecord(
                    id = "u-alice",
                    serverId = server.id,
                    externalUserId = "ext-alice",
                    username = "alice_plex",
                    displayName = "Alice P.",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            val userBob =
                UserRecord(
                    id = "u-bob",
                    serverId = server.id,
                    externalUserId = "ext-bob",
                    username = "bob_plex",
                    displayName = "Bob Raw",
                    alias = "Bobby",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            val accountAlice =
                AuthAccountProfileRecord(
                    id = "acc-alice",
                    username = "alice",
                    displayName = "Alice Unified",
                )
            val seerrRepo =
                FakeZombieSeerrRepo(
                    cachedCount = 25L,
                    report =
                        ZombieRequestReportRecord(
                            totalZombieCount = 3,
                            totalReclaimableBytes = 60_000L,
                            requesterBreakdown =
                                listOf(
                                    ZombieRequesterBreakdownRecord(
                                        requesterKey = "account:acc-alice",
                                        requesterDisplayName = "Seerr Alice",
                                        miruUserId = "u-alice",
                                        miruAccountId = "acc-alice",
                                        requesterMatched = true,
                                        zombieCount = 1,
                                        totalReclaimableBytes = 40_000L,
                                    ),
                                    ZombieRequesterBreakdownRecord(
                                        requesterKey = "user:u-bob",
                                        requesterDisplayName = "Seerr Bob",
                                        miruUserId = "u-bob",
                                        miruAccountId = null,
                                        requesterMatched = true,
                                        zombieCount = 1,
                                        totalReclaimableBytes = 15_000L,
                                    ),
                                    ZombieRequesterBreakdownRecord(
                                        requesterKey = "unknown",
                                        requesterDisplayName = null,
                                        miruUserId = null,
                                        miruAccountId = null,
                                        requesterMatched = false,
                                        zombieCount = 1,
                                        totalReclaimableBytes = 5_000L,
                                    ),
                                ),
                            items =
                                listOf(
                                    ZombieRequestItemRecord(
                                        requestId = 10L,
                                        mediaEntityId = 100L,
                                        mediaType = ExternalMediaType.MOVIE,
                                        is4k = true,
                                        tmdbId = 438631L,
                                        title = "Dune",
                                        year = 2021,
                                        serverId = server.id,
                                        ratingKey = "rk-1",
                                        thumbPath = "/thumb/1",
                                        fileSizeBytes = 40_000L,
                                        videoResolution = "4k",
                                        requesterKey = "account:acc-alice",
                                        requesterDisplayName = "Seerr Alice",
                                        miruUserId = "u-alice",
                                        miruAccountId = "acc-alice",
                                        requesterMatched = true,
                                        requestedAtMs = FIXED_NOW_MS - 100 * DAY_MS,
                                        availableAtMs = FIXED_NOW_MS - 90 * DAY_MS,
                                        totalPlayCount = 0L,
                                        requesterPlayCount = 0L,
                                    ),
                                    ZombieRequestItemRecord(
                                        requestId = 11L,
                                        mediaEntityId = 101L,
                                        mediaType = ExternalMediaType.TV,
                                        is4k = false,
                                        tmdbId = 83867L,
                                        title = "Andor",
                                        year = 2022,
                                        serverId = server.id,
                                        ratingKey = "rk-2",
                                        fileSizeBytes = 15_000L,
                                        episodeCount = 12,
                                        requesterKey = "user:u-bob",
                                        requesterDisplayName = "Seerr Bob",
                                        miruUserId = "u-bob",
                                        miruAccountId = null,
                                        requesterMatched = true,
                                        requestedAtMs = FIXED_NOW_MS - 70 * DAY_MS,
                                        availableAtMs = FIXED_NOW_MS - 65 * DAY_MS,
                                        totalPlayCount = 2L,
                                        requesterPlayCount = 0L,
                                    ),
                                    ZombieRequestItemRecord(
                                        requestId = 12L,
                                        mediaEntityId = 102L,
                                        mediaType = ExternalMediaType.MOVIE,
                                        is4k = false,
                                        title = "Mystery",
                                        serverId = server.id,
                                        ratingKey = "rk-3",
                                        fileSizeBytes = 5_000L,
                                        requesterKey = "unknown",
                                        requesterDisplayName = null,
                                        miruUserId = null,
                                        miruAccountId = null,
                                        requesterMatched = false,
                                        requestedAtMs = FIXED_NOW_MS - 65 * DAY_MS,
                                        availableAtMs = FIXED_NOW_MS - 61 * DAY_MS,
                                        totalPlayCount = 0L,
                                        requesterPlayCount = 0L,
                                    ),
                                ),
                        ),
                )
            val service =
                ZombieRequestService(
                    externalIntegrationRepository =
                        FakeExternalIntegrationRepo(
                            ExternalIntegrationRecord(
                                id = "int-1",
                                integrationType = IntegrationType.SEERR,
                                baseUrl = "https://seerr.example.com",
                                enabled = true,
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ),
                    seerrRequestRepository = seerrRepo,
                    mediaServerRepository = stubMediaServerRepo(listOf(server)),
                    userRepository = stubUserRepo(listOf(userAlice, userBob)),
                    authAccountRepository =
                        stubAuthAccountRepo(
                            profiles = mapOf("acc-alice" to accountAlice),
                            mediaUserToAccount = mapOf("u-alice" to "acc-alice"),
                        ),
                    clock = { FIXED_NOW_MS },
                )

            val result =
                service
                    .getZombieRequests(
                        principal = ADMIN_PRINCIPAL,
                        serverId = "home-plex",
                        unwatchedDays = 60,
                        scopeRaw = "requester",
                        mediaTypeRaw = "tv",
                        sortRaw = "age_desc",
                        limit = 25,
                        offset = 5,
                    ).shouldBeRight()

            seerrRepo.lastFilter shouldBe
                ZombieRequestFilter(
                    unwatchedCutoffMs = FIXED_NOW_MS - 60 * DAY_MS,
                    scope = ZombieRequestScope.REQUESTER,
                    serverId = "srv-plex-uuid",
                    requesterId = null,
                    mediaType = ExternalMediaType.TV,
                    sort = ZombieRequestSort.AGE_DESC,
                    limit = 25,
                    offset = 5,
                )

            result.seerrConfigured shouldBe true
            result.seerrEnabled shouldBe true
            result.cachedRequestCount shouldBe 25L
            result.items.shouldHaveSize(3)
            result.items[0].requesterDisplayName shouldBe "Alice Unified"
            result.items[0].serverName shouldBe "Home Plex"
            result.items[0].serverType shouldBe "plex"
            result.items[0].daysSinceAvailable shouldBe 90
            result.items[0].tmdbId shouldBe 438631L
            // Never falls back to internal baseUrl when externalUrl is unset
            result.items[0].seerrUrl shouldBe null
            result.items[1].requesterDisplayName shouldBe "Bobby"
            result.items[1].daysSinceAvailable shouldBe 65
            result.items[1].tmdbId shouldBe 83867L
            result.items[1].seerrUrl shouldBe null
            result.items[2].requesterDisplayName shouldBe "Unknown requester"
            result.items[2].tmdbId shouldBe null
            result.items[2].seerrUrl shouldBe null
            result.requesterBreakdown.map { it.displayName } shouldBe listOf("Alice Unified", "Bobby", "Unknown requester")

            // When explicit externalUrl is configured, builds /movie/{tmdbId} and /tv/{tmdbId} links
            val serviceWithExternalUrl =
                ZombieRequestService(
                    externalIntegrationRepository =
                        FakeExternalIntegrationRepo(
                            ExternalIntegrationRecord(
                                id = "int-1",
                                integrationType = IntegrationType.SEERR,
                                baseUrl = "http://seerr-internal:5055",
                                configJson = """{"externalUrl":"https://requests.example.com/","showExternalUrlToViewers":false}""",
                                enabled = true,
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ),
                    seerrRequestRepository = seerrRepo,
                    mediaServerRepository = stubMediaServerRepo(listOf(server)),
                    userRepository = stubUserRepo(listOf(userAlice, userBob)),
                    authAccountRepository =
                        stubAuthAccountRepo(
                            profiles = mapOf("acc-alice" to accountAlice),
                            mediaUserToAccount = mapOf("u-alice" to "acc-alice"),
                        ),
                    clock = { FIXED_NOW_MS },
                )
            val withLinks = serviceWithExternalUrl.getZombieRequests(principal = ADMIN_PRINCIPAL).shouldBeRight()
            withLinks.items[0].seerrUrl shouldBe "https://requests.example.com/movie/438631"
            withLinks.items[1].seerrUrl shouldBe "https://requests.example.com/tv/83867"
            withLinks.items[2].seerrUrl shouldBe null
        }

        test("unified pipeline resolves Silo + Seerr zombie requests and gates with 409 when no source is active") {
            val server =
                MediaServerRecord(
                    id = "srv-plex",
                    name = "Home Plex",
                    serverType = "PLEX",
                    machineId = "mach-1",
                    baseUrl = "http://plex.local",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            val siloProvider =
                mockk<CanonicalRequestProvider> {
                    every { source } returns
                        CanonicalSourceRef(
                            providerType = "silo",
                            instanceId = "srv-silo",
                            displayName = "Home Silo",
                            serverId = "srv-silo",
                        )
                    every { buildDeepLinkUrl("uuid-1", CanonicalRequestMediaType.MOVIE, 693134L) } returns
                        "https://silo.example.com/requests/uuid-1"
                }
            val seerrProvider =
                mockk<CanonicalRequestProvider> {
                    every { source } returns
                        CanonicalSourceRef(
                            providerType = "seerr",
                            instanceId = "int-seerr",
                            displayName = "Seerr",
                        )
                    every { buildDeepLinkUrl("77", CanonicalRequestMediaType.TV, 83867L) } returns
                        "https://seerr.example.com/tv/83867"
                }
            val unifiedRepo =
                mockk<MediaRequestRepository> {
                    coEvery { count() } returns 12L.right()
                    coEvery { findZombieRequests(any()) } returns
                        ZombieRequestReportRecord(
                            totalZombieCount = 2,
                            totalReclaimableBytes = 55_000L,
                            requesterBreakdown = emptyList(),
                            items =
                                listOf(
                                    ZombieRequestItemRecord(
                                        requestId = 1001L,
                                        canonicalId = "silo-srv-silo-uuid-1",
                                        sourceType = "silo",
                                        sourceInstanceId = "srv-silo",
                                        externalRequestId = "uuid-1",
                                        mediaEntityId = 1L,
                                        mediaType = ExternalMediaType.MOVIE,
                                        is4k = true,
                                        tmdbId = 693134L,
                                        title = "Dune: Part Two",
                                        year = 2024,
                                        serverId = server.id,
                                        ratingKey = "rk-1",
                                        fileSizeBytes = 40_000L,
                                        requesterKey = "name:alice",
                                        requesterDisplayName = "Alice",
                                        miruUserId = null,
                                        miruAccountId = null,
                                        requesterMatched = false,
                                        requestedAtMs = FIXED_NOW_MS - 100 * DAY_MS,
                                        availableAtMs = FIXED_NOW_MS - 80 * DAY_MS,
                                        totalPlayCount = 0L,
                                        requesterPlayCount = 0L,
                                    ),
                                    ZombieRequestItemRecord(
                                        requestId = 77L,
                                        canonicalId = "seerr-int-seerr-77",
                                        sourceType = "seerr",
                                        sourceInstanceId = "int-seerr",
                                        externalRequestId = "77",
                                        mediaEntityId = 2L,
                                        mediaType = ExternalMediaType.TV,
                                        is4k = false,
                                        tmdbId = 83867L,
                                        title = "Andor",
                                        year = 2022,
                                        serverId = server.id,
                                        ratingKey = "rk-2",
                                        fileSizeBytes = 15_000L,
                                        requesterKey = "name:bob",
                                        requesterDisplayName = "Bob",
                                        miruUserId = null,
                                        miruAccountId = null,
                                        requesterMatched = false,
                                        requestedAtMs = FIXED_NOW_MS - 90 * DAY_MS,
                                        availableAtMs = FIXED_NOW_MS - 70 * DAY_MS,
                                        totalPlayCount = 0L,
                                        requesterPlayCount = 0L,
                                    ),
                                ),
                        ).right()
                }

            val noSourceRegistry =
                mockk<CanonicalRequestSourceRegistry> {
                    coEvery { availability() } returns
                        CanonicalSourceAvailability(configuredSourceCount = 0, enabledSourceCount = 0).right()
                }
            val noSourceService =
                ZombieRequestService(
                    externalIntegrationRepository = FakeExternalIntegrationRepo(null),
                    seerrRequestRepository = FakeZombieSeerrRepo(),
                    mediaServerRepository = stubMediaServerRepo(listOf(server)),
                    userRepository = stubUserRepo(emptyList()),
                    authAccountRepository = stubAuthAccountRepo(emptyMap()),
                    clock = { FIXED_NOW_MS },
                    mediaRequestRepository = unifiedRepo,
                    canonicalRequestSourceRegistry = noSourceRegistry,
                )
            noSourceService
                .getZombieRequests(ADMIN_PRINCIPAL)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            val unconfiguredRegistry =
                mockk<CanonicalRequestSourceRegistry> {
                    coEvery { availability() } returns
                        CanonicalSourceAvailability(
                            configuredSourceCount = 0,
                            enabledSourceCount = 0,
                            unconfiguredEnabledIntegrations = listOf(CanonicalUnconfiguredSource("seerr", "Seerr")),
                        ).right()
                }
            val unconfiguredService =
                ZombieRequestService(
                    externalIntegrationRepository = FakeExternalIntegrationRepo(null),
                    seerrRequestRepository = FakeZombieSeerrRepo(),
                    mediaServerRepository = stubMediaServerRepo(listOf(server)),
                    userRepository = stubUserRepo(emptyList()),
                    authAccountRepository = stubAuthAccountRepo(emptyMap()),
                    clock = { FIXED_NOW_MS },
                    mediaRequestRepository = unifiedRepo,
                    canonicalRequestSourceRegistry = unconfiguredRegistry,
                )
            unconfiguredService.getZombieRequests(ADMIN_PRINCIPAL).shouldBeRight().seerrConfigured shouldBe false

            val activeRegistry =
                mockk<CanonicalRequestSourceRegistry> {
                    coEvery { availability() } returns
                        CanonicalSourceAvailability(configuredSourceCount = 2, enabledSourceCount = 2).right()
                    coEvery { listSources() } returns listOf(siloProvider, seerrProvider).right()
                }
            val activeService =
                ZombieRequestService(
                    externalIntegrationRepository = FakeExternalIntegrationRepo(null),
                    seerrRequestRepository = FakeZombieSeerrRepo(),
                    mediaServerRepository = stubMediaServerRepo(listOf(server)),
                    userRepository = stubUserRepo(emptyList()),
                    authAccountRepository = stubAuthAccountRepo(emptyMap()),
                    clock = { FIXED_NOW_MS },
                    mediaRequestRepository = unifiedRepo,
                    canonicalRequestSourceRegistry = activeRegistry,
                )
            val res = activeService.getZombieRequests(ADMIN_PRINCIPAL).shouldBeRight()
            res.seerrConfigured shouldBe true
            res.seerrEnabled shouldBe true
            res.cachedRequestCount shouldBe 12L
            res.items shouldHaveSize 2
            res.items[0].sourceType shouldBe "silo"
            res.items[0].sourceName shouldBe "Home Silo"
            res.items[0].externalUrl shouldBe "https://silo.example.com/requests/uuid-1"
            res.items[0].seerrUrl.shouldBeNull()
            res.items[1].sourceType shouldBe "seerr"
            res.items[1].seerrUrl shouldBe "https://seerr.example.com/tv/83867"
            res.items[1].externalUrl shouldBe "https://seerr.example.com/tv/83867"
        }
    })
