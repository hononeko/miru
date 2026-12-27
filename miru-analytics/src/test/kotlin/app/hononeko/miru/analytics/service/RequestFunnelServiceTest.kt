package app.hononeko.miru.analytics.service

import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.analytics.cache.AnalyticsReadBulkhead
import app.hononeko.miru.analytics.cache.StatsHttpResponse
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.canonical.CanonicalSourceAvailability
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.canonical.CanonicalUnconfiguredSource
import app.hononeko.miru.domain.buildThumbUrl
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.persistence.model.AuthAccountProfileRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.ExternalIntegrationRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PersonalRequestFunnelFilter
import app.hononeko.miru.persistence.model.PersonalRequestFunnelReportRecord
import app.hononeko.miru.persistence.model.PersonalWaitingRequestRecord
import app.hononeko.miru.persistence.model.RequestFunnelFilter
import app.hononeko.miru.persistence.model.RequestFunnelReportRecord
import app.hononeko.miru.persistence.model.RequestFunnelRequesterRecord
import app.hononeko.miru.persistence.model.RequestFunnelRequesterSort
import app.hononeko.miru.persistence.model.RequestFunnelStagesRecord
import app.hononeko.miru.persistence.model.SeerrRequestCacheRecord
import app.hononeko.miru.persistence.model.TimeToFirstPlayBucketKey
import app.hononeko.miru.persistence.model.TimeToFirstPlayBucketRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.ZombieRequestFilter
import app.hononeko.miru.persistence.model.ZombieRequestReportRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.SeerrRequestRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import app.hononeko.miru.service.MediaSectionAccessChecker
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger

private val ADMIN =
    MiruPrincipal(
        accountId = "acc-admin",
        username = "admin",
        role = MiruRole.ADMIN,
        authSource = AuthSource.SESSION_COOKIE,
    )

private val VIEWER =
    MiruPrincipal(
        accountId = "acc-user",
        username = "viewer",
        role = MiruRole.USER,
        authSource = AuthSource.SESSION_COOKIE,
    )

private class FunnelFakeIntegrationRepo(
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

    override suspend fun deleteByType(type: IntegrationType): Either<MiruError.PersistenceError, Boolean> =
        (record?.integrationType == type).also { if (it) record = null }.right()
}

private class FunnelFakeSeerrRepo(
    var cachedCount: Long = 0L,
    var report: RequestFunnelReportRecord = RequestFunnelReportRecord.EMPTY,
    var personalReport: PersonalRequestFunnelReportRecord = PersonalRequestFunnelReportRecord.EMPTY,
) : SeerrRequestRepository {
    var queryCount: Int = 0
    var personalQueryCount: Int = 0
    var lastFilter: RequestFunnelFilter? = null
    var lastPersonalFilter: PersonalRequestFunnelFilter? = null

    override suspend fun findAll() = emptyList<SeerrRequestCacheRecord>().right()

    override suspend fun findByRequestId(requestId: Long) = null.right()

    override suspend fun upsertBatch(records: Collection<SeerrRequestCacheRecord>) = 0.right()

    override suspend fun pruneNotIn(activeRequestIds: Set<Long>) = 0.right()

    override suspend fun deleteAll() = 0.right()

    override suspend fun count() = cachedCount.right()

    override suspend fun findZombieRequests(filter: ZombieRequestFilter) = ZombieRequestReportRecord.EMPTY.right()

    override suspend fun analyzeRequestFunnel(filter: RequestFunnelFilter): Either<MiruError.PersistenceError, RequestFunnelReportRecord> {
        queryCount += 1
        lastFilter = filter
        return report.right()
    }

    override suspend fun analyzePersonalRequestFunnel(
        filter: PersonalRequestFunnelFilter,
    ): Either<MiruError.PersistenceError, PersonalRequestFunnelReportRecord> {
        personalQueryCount += 1
        lastPersonalFilter = filter
        return personalReport.right()
    }
}

class RequestFunnelServiceTest :
    FunSpec({
        val nowMs = 1_800_000_000_000L
        val dayMs = 86_400_000L

        fun seerrRecord(enabled: Boolean = true) =
            ExternalIntegrationRecord(
                id = "int-seerr",
                integrationType = IntegrationType.SEERR,
                baseUrl = "http://seerr.local:5055",
                encryptedSecret = "enc",
                enabled = enabled,
                createdAtMs = nowMs - dayMs,
                updatedAtMs = nowMs,
            )

        fun serverRepo(servers: List<MediaServerRecord> = emptyList()): MediaServerRepository =
            mockk<MediaServerRepository>(relaxed = true).also { repo ->
                coEvery { repo.findAll() } returns servers.right()
                coEvery { repo.findById(any()) } answers {
                    val id = firstArg<String>()
                    servers.firstOrNull { server -> server.id == id }.right()
                }
                coEvery { repo.findBySlug(any()) } answers {
                    val slug = firstArg<String>()
                    servers.firstOrNull { server -> server.slug == slug }.right()
                }
                coEvery { repo.findByIdOrSlug(any()) } answers {
                    val ref = firstArg<String>()
                    servers.firstOrNull { server -> server.id == ref || server.slug == ref }.right()
                }
            }

        fun userRepo(users: List<UserRecord> = emptyList()): UserRepository =
            mockk<UserRepository>(relaxed = true).also { repo ->
                coEvery { repo.findByIds(any()) } answers {
                    val ids = firstArg<Collection<String>>().toSet()
                    users.filter { user -> user.id in ids }.right()
                }
            }

        fun accountRepo(
            accounts: List<AuthAccountRecord> = emptyList(),
            linksByMediaUser: Map<String, String> = emptyMap(),
        ): AuthAccountRepository =
            mockk<AuthAccountRepository>(relaxed = true).also { repo ->
                coEvery { repo.findProfilesByIds(any()) } answers {
                    val ids = firstArg<Collection<String>>().toSet()
                    accounts
                        .filter { acc -> acc.id in ids }
                        .associate { acc ->
                            acc.id to
                                AuthAccountProfileRecord(
                                    id = acc.id,
                                    username = acc.username,
                                    displayName = acc.displayName,
                                    avatarUpdatedAtMs = acc.avatarUpdatedAtMs,
                                )
                        }.right()
                }
                coEvery { repo.findAccountIdsByMediaUserIds(any()) } answers {
                    val ids = firstArg<Collection<String>>().toSet()
                    linksByMediaUser.filterKeys { mediaId -> mediaId in ids }.right()
                }
                coEvery { repo.findLinkedMediaUserIds(any()) } answers {
                    val accountId = firstArg<String>()
                    linksByMediaUser.entries
                        .filter { entry -> entry.value == accountId }
                        .map { entry -> entry.key }
                        .toSet()
                        .right()
                }
                coEvery { repo.findAllMediaUserLinks() } returns linksByMediaUser.right()
            }

        fun sampleReport(): RequestFunnelReportRecord =
            RequestFunnelReportRecord(
                stages =
                    RequestFunnelStagesRecord(
                        requestedCount = 10,
                        availableCount = 8,
                        startedByAnyoneCount = 6,
                        completedByAnyoneCount = 4,
                        startedByRequesterCount = 5,
                        completedByRequesterCount = 3,
                    ),
                totalRequestedBytes = 250_000_000_000L,
                medianTimeToFirstPlaySec = 172_800L,
                p90TimeToFirstPlaySec = 1_209_600L,
                requesterMedianTimeToFirstPlaySec = 259_200L,
                requesterP90TimeToFirstPlaySec = 1_728_000L,
                timeToFirstPlayBuckets =
                    listOf(
                        TimeToFirstPlayBucketRecord(TimeToFirstPlayBucketKey.UNDER_24H, 2, 25.0),
                        TimeToFirstPlayBucketRecord(TimeToFirstPlayBucketKey.ONE_TO_7D, 2, 25.0),
                        TimeToFirstPlayBucketRecord(TimeToFirstPlayBucketKey.EIGHT_TO_30D, 1, 12.5),
                        TimeToFirstPlayBucketRecord(TimeToFirstPlayBucketKey.OVER_30D, 1, 12.5),
                        TimeToFirstPlayBucketRecord(TimeToFirstPlayBucketKey.NEVER_WATCHED, 2, 25.0),
                    ),
                requesterTimeToFirstPlayBuckets =
                    listOf(
                        TimeToFirstPlayBucketRecord(TimeToFirstPlayBucketKey.UNDER_24H, 1, 12.5),
                        TimeToFirstPlayBucketRecord(TimeToFirstPlayBucketKey.ONE_TO_7D, 2, 25.0),
                        TimeToFirstPlayBucketRecord(TimeToFirstPlayBucketKey.EIGHT_TO_30D, 1, 12.5),
                        TimeToFirstPlayBucketRecord(TimeToFirstPlayBucketKey.OVER_30D, 1, 12.5),
                        TimeToFirstPlayBucketRecord(TimeToFirstPlayBucketKey.NEVER_WATCHED, 3, 37.5),
                    ),
                requesters =
                    listOf(
                        RequestFunnelRequesterRecord(
                            requesterKey = "account:acc-alice",
                            requesterDisplayName = "Seerr Alice",
                            miruUserId = "u-alice",
                            miruAccountId = "acc-alice",
                            requesterMatched = true,
                            totalRequests = 5,
                            availableCount = 4,
                            watchedByRequesterCount = 4,
                            completedByRequesterCount = 3,
                            watchedByAnyoneCount = 4,
                            completedByAnyoneCount = 3,
                            unwatchedCount = 0,
                            medianTimeToFirstPlaySec = 7_200L,
                            requesterMedianTimeToFirstPlaySec = 7_200L,
                            totalRequestedBytes = 120_000_000_000L,
                        ),
                        RequestFunnelRequesterRecord(
                            requesterKey = "user:u-bob",
                            requesterDisplayName = "Seerr Bob",
                            miruUserId = "u-bob",
                            miruAccountId = null,
                            requesterMatched = true,
                            totalRequests = 3,
                            availableCount = 3,
                            watchedByRequesterCount = 1,
                            completedByRequesterCount = 0,
                            watchedByAnyoneCount = 2,
                            completedByAnyoneCount = 1,
                            unwatchedCount = 1,
                            medianTimeToFirstPlaySec = 432_000L,
                            requesterMedianTimeToFirstPlaySec = 432_000L,
                            totalRequestedBytes = 90_000_000_000L,
                        ),
                        RequestFunnelRequesterRecord(
                            requesterKey = "seerr:77",
                            requesterDisplayName = "Guest User",
                            miruUserId = null,
                            miruAccountId = null,
                            requesterMatched = false,
                            totalRequests = 2,
                            availableCount = 1,
                            watchedByRequesterCount = 0,
                            completedByRequesterCount = 0,
                            watchedByAnyoneCount = 0,
                            completedByAnyoneCount = 0,
                            unwatchedCount = 1,
                            medianTimeToFirstPlaySec = null,
                            requesterMedianTimeToFirstPlaySec = null,
                            totalRequestedBytes = 40_000_000_000L,
                        ),
                    ),
            )

        test("rejects non-admin callers and invalid parameters") {
            val service =
                RequestFunnelService(
                    externalIntegrationRepository = FunnelFakeIntegrationRepo(seerrRecord()),
                    seerrRequestRepository = FunnelFakeSeerrRepo(),
                    mediaServerRepository = serverRepo(),
                    userRepository = userRepo(),
                    authAccountRepository = accountRepo(),
                    clock = { nowMs },
                )

            service.getRequestFunnel(VIEWER).shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            service.getRequestFunnelRequesters(VIEWER).shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()

            service.getRequestFunnel(ADMIN, rangeRaw = "7d").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            service.getRequestFunnel(ADMIN, mediaTypeRaw = "music").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            service.getRequestFunnelRequesters(ADMIN, sortRaw = "bogus").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            service.getRequestFunnelRequesters(ADMIN, limit = 0).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            service.getRequestFunnelRequesters(ADMIN, offset = -1).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
        }

        test("returns unconfigured state cleanly without scanning requests") {
            val seerrRepo = FunnelFakeSeerrRepo(cachedCount = 10L)
            val service =
                RequestFunnelService(
                    externalIntegrationRepository = FunnelFakeIntegrationRepo(null),
                    seerrRequestRepository = seerrRepo,
                    mediaServerRepository = serverRepo(),
                    userRepository = userRepo(),
                    authAccountRepository = accountRepo(),
                    clock = { nowMs },
                )

            val funnel = service.getRequestFunnel(ADMIN, rangeRaw = "30d").shouldBeRight()
            funnel.seerrConfigured shouldBe false
            funnel.stages.requestedCount shouldBe 0
            funnel.stages.availableRatePercent.shouldBeNull()
            funnel.timeToFirstPlayBuckets.size shouldBe 5

            val requesters = service.getRequestFunnelRequesters(ADMIN).shouldBeRight()
            requesters.seerrConfigured shouldBe false
            requesters.totalRequesters shouldBe 0
            seerrRepo.queryCount shouldBe 0
        }

        test("computes conversion percentages, enriches requester display names, and sorts with nulls last") {
            val seerrRepo = FunnelFakeSeerrRepo(cachedCount = 10L, report = sampleReport())
            val plexServer =
                MediaServerRecord(
                    id = "srv-1",
                    slug = "home-plex",
                    name = "Home Plex",
                    serverType = "PLEX",
                    machineId = "m-1",
                    baseUrl = "http://plex:32400",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            val service =
                RequestFunnelService(
                    externalIntegrationRepository = FunnelFakeIntegrationRepo(seerrRecord()),
                    seerrRequestRepository = seerrRepo,
                    mediaServerRepository = serverRepo(listOf(plexServer)),
                    userRepository =
                        userRepo(
                            listOf(
                                UserRecord(
                                    id = "u-alice",
                                    serverId = "srv-1",
                                    externalUserId = "e-a",
                                    username = "alice",
                                    createdAtMs = 1L,
                                    updatedAtMs = 1L,
                                ),
                                UserRecord(
                                    id = "u-bob",
                                    serverId = "srv-1",
                                    externalUserId = "e-b",
                                    username = "bob",
                                    alias = "Robert",
                                    createdAtMs = 1L,
                                    updatedAtMs = 1L,
                                ),
                            ),
                        ),
                    authAccountRepository =
                        accountRepo(
                            accounts =
                                listOf(
                                    AuthAccountRecord(
                                        id = "acc-alice",
                                        username = "alice",
                                        usernameNormalized = "alice",
                                        displayName = "Alice Prime",
                                        passwordHash = "h",
                                        role = "USER",
                                        createdAtMs = 1L,
                                        updatedAtMs = 1L,
                                    ),
                                ),
                            linksByMediaUser = mapOf("u-alice" to "acc-alice"),
                        ),
                    clock = { nowMs },
                )

            val funnel =
                service
                    .getRequestFunnel(ADMIN, rangeRaw = "90d", serverId = "home-plex", mediaTypeRaw = "movie")
                    .shouldBeRight()
            seerrRepo.lastFilter shouldBe
                RequestFunnelFilter(
                    fromMs = nowMs - 90L * dayMs,
                    serverId = "srv-1",
                    mediaType = ExternalMediaType.MOVIE,
                )
            funnel.stages.availableRatePercent shouldBe 80.0
            funnel.stages.watchedByAnyoneRatePercent shouldBe 75.0
            funnel.stages.completedByAnyoneRatePercent shouldBe 50.0
            funnel.stages.watchedByRequesterRatePercent shouldBe 62.5
            funnel.stages.completedByRequesterRatePercent shouldBe 37.5

            val byReqRateAsc =
                service.getRequestFunnelRequesters(ADMIN, sortRaw = "requester_watch_rate_asc").shouldBeRight()
            // Bob (33.3%) -> Alice (100.0%) -> Guest (null always last!)
            byReqRateAsc.requesters.map { it.displayName } shouldContainExactly listOf("Robert", "Alice Prime", "Guest User")
            byReqRateAsc.requesters[0].watchedByRequesterPercent shouldBe 33.3
            byReqRateAsc.requesters[1].watchedByRequesterPercent shouldBe 100.0
            byReqRateAsc.requesters[2].watchedByRequesterPercent.shouldBeNull()

            val byMedianAsc =
                service.getRequestFunnelRequesters(ADMIN, sortRaw = "median_time_asc").shouldBeRight()
            byMedianAsc.requesters.map { it.displayName } shouldContainExactly listOf("Alice Prime", "Robert", "Guest User")

            val bySizeAscPaged =
                service.getRequestFunnelRequesters(ADMIN, sortRaw = "size_asc", limit = 2, offset = 1).shouldBeRight()
            bySizeAscPaged.totalRequesters shouldBe 3
            bySizeAscPaged.requesters.map { it.displayName } shouldContainExactly listOf("Robert", "Alice Prime")
        }

        test("caches encoded responses in StatsResultCache and invalidates on playback, library, user, and global mutations") {
            val cache = StatsResultCache(clock = { nowMs })
            val seerrRepo = FunnelFakeSeerrRepo(cachedCount = 10L, report = sampleReport())
            val service =
                RequestFunnelService(
                    externalIntegrationRepository = FunnelFakeIntegrationRepo(seerrRecord()),
                    seerrRequestRepository = seerrRepo,
                    mediaServerRepository = serverRepo(),
                    userRepository = userRepo(),
                    authAccountRepository = accountRepo(),
                    statsCache = cache,
                    clock = { nowMs },
                )

            val first = service.getRequestFunnelEncoded(ADMIN, rangeRaw = "90d").shouldBeRight()
            first.shouldBeInstanceOf<StatsHttpResponse.PreEncoded<RequestFunnelResult>>()
            seerrRepo.queryCount shouldBe 1

            // Cache hit avoids querying repo
            service.getRequestFunnelEncoded(ADMIN, rangeRaw = "90d").shouldBeRight()
            seerrRepo.queryCount shouldBe 1

            // Playback mutation invalidates request funnel
            cache.invalidatePlayback(serverId = "srv-1", userId = "u-alice", nowMs = nowMs)
            service.getRequestFunnelEncoded(ADMIN, rangeRaw = "90d").shouldBeRight()
            seerrRepo.queryCount shouldBe 2

            // Library sync mutation invalidates request funnel
            cache.invalidateLibrary(serverId = "srv-1", nowMs = nowMs)
            service.getRequestFunnelEncoded(ADMIN, rangeRaw = "90d").shouldBeRight()
            seerrRepo.queryCount shouldBe 3

            // User alias mutation invalidates request funnel
            cache.invalidateUser(userId = "u-alice", serverId = "srv-1", nowMs = nowMs)
            service.getRequestFunnelEncoded(ADMIN, rangeRaw = "90d").shouldBeRight()
            seerrRepo.queryCount shouldBe 4

            // Requesters endpoint caches and invalidates on global Seerr sync / account relink
            service.getRequestFunnelRequestersEncoded(ADMIN, rangeRaw = "90d").shouldBeRight()
            seerrRepo.queryCount shouldBe 5
            service.getRequestFunnelRequestersEncoded(ADMIN, rangeRaw = "90d").shouldBeRight()
            seerrRepo.queryCount shouldBe 5
            cache.invalidateAll()
            service.getRequestFunnelRequestersEncoded(ADMIN, rangeRaw = "90d").shouldBeRight()
            seerrRepo.queryCount shouldBe 6

            cache.close()
        }

        test("getPersonalRequestFunnel fails closed for unlinked accounts, validates range, and handles unconfigured Seerr") {
            val seerrRepo = FunnelFakeSeerrRepo()
            val integrationRepo = FunnelFakeIntegrationRepo(seerrRecord())
            val service =
                RequestFunnelService(
                    externalIntegrationRepository = integrationRepo,
                    seerrRequestRepository = seerrRepo,
                    mediaServerRepository = serverRepo(),
                    userRepository = userRepo(),
                    authAccountRepository = accountRepo(),
                    clock = { nowMs },
                )

            // Invalid range still fails with 400 ValidationError even when unlinked
            service.getPersonalRequestFunnel(VIEWER, rangeRaw = "7d").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            service.getPersonalRequestFunnelEncoded(VIEWER, rangeRaw = "7d").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()

            // Unlinked caller (both USER and ADMIN) fails closed without hitting DB
            val unlinkedUserRes = service.getPersonalRequestFunnel(VIEWER).shouldBeRight()
            unlinkedUserRes.hasAnyRequests shouldBe false
            unlinkedUserRes.range shouldBe "all"
            val unlinkedEncoded = service.getPersonalRequestFunnelEncoded(ADMIN).shouldBeRight()
            unlinkedEncoded.shouldBeInstanceOf<StatsHttpResponse.Direct<PersonalRequestFunnelResult>>()
            seerrRepo.personalQueryCount shouldBe 0

            // Linked caller when Seerr is unconfigured
            val linkedViewer = VIEWER.copy(linkedMediaUserIds = setOf("u-alice"))
            integrationRepo.record = null
            val unconfigured = service.getPersonalRequestFunnel(linkedViewer).shouldBeRight()
            unconfigured.seerrConfigured shouldBe false
            unconfigured.hasAnyRequests shouldBe false
            seerrRepo.personalQueryCount shouldBe 0
        }

        test("getPersonalRequestFunnel enforces section RBAC for USER, caps waitingToWatch at 5, and isolates cache per viewer") {
            val linkedViewer = VIEWER.copy(linkedMediaUserIds = setOf("u-alice"))
            val linkedAdmin = ADMIN.copy(linkedMediaUserIds = setOf("u-admin"))
            val waitingItems =
                (1..7).map { idx ->
                    PersonalWaitingRequestRecord(
                        requestId = idx.toLong(),
                        mediaType = if (idx % 2 == 0) ExternalMediaType.TV else ExternalMediaType.MOVIE,
                        is4k = idx == 1,
                        serverId = "srv-1",
                        ratingKey = "rk-$idx",
                        sectionKey = if (idx == 2) "sec-restricted" else "sec-allowed",
                        title = "Title $idx",
                        year = 2020 + idx,
                        thumbPath = if (idx == 1) "/library/metadata/rk-1/thumb/99?X-Plex-Token=secret" else null,
                        requestedAtMs = nowMs - (100 - idx) * dayMs,
                        availableAtMs = nowMs - (90 - idx) * dayMs,
                    )
                }
            val seerrRepo =
                FunnelFakeSeerrRepo(
                    personalReport =
                        PersonalRequestFunnelReportRecord(
                            hasAnyRequests = true,
                            requestedCount = 12,
                            availableCount = 10,
                            watchedByYouCount = 3,
                            completedByYouCount = 2,
                            unwatchedAvailableCount = 7,
                            medianTimeToFirstPlaySec = 86_400L,
                            waitingCandidates = waitingItems,
                        ),
                )
            val checker =
                mockk<MediaSectionAccessChecker> {
                    coEvery { canAccessKnownSection(linkedViewer, "srv-1", "sec-allowed") } returns true.right()
                    coEvery { canAccessKnownSection(linkedViewer, "srv-1", "sec-restricted") } returns false.right()
                }
            val cache = StatsResultCache(clock = { nowMs })
            val service =
                RequestFunnelService(
                    externalIntegrationRepository = FunnelFakeIntegrationRepo(seerrRecord()),
                    seerrRequestRepository = seerrRepo,
                    mediaServerRepository = serverRepo(),
                    userRepository = userRepo(),
                    authAccountRepository = accountRepo(),
                    statsCache = cache,
                    sectionAccessCheckerProvider = { checker },
                    clock = { nowMs },
                )

            // Default range is "all"
            val userResult = service.getPersonalRequestFunnel(linkedViewer).shouldBeRight()
            seerrRepo.lastPersonalFilter shouldBe
                PersonalRequestFunnelFilter(
                    accountId = linkedViewer.accountId,
                    linkedMediaUserIds = setOf("u-alice"),
                    fromMs = null,
                )
            userResult.seerrConfigured shouldBe true
            userResult.seerrEnabled shouldBe true
            userResult.hasAnyRequests shouldBe true
            userResult.range shouldBe "all"
            userResult.pendingCount shouldBe 2
            userResult.availableRatePercent shouldBe 83.3
            userResult.watchedByYouRatePercent shouldBe 30.0
            userResult.completedByYouRatePercent shouldBe 20.0
            // 7 candidates minus 1 restricted = 6 accessible, capped to 5 in preview
            userResult.waitingToWatchTotalCount shouldBe 6
            userResult.waitingToWatch.map { it.requestId } shouldContainExactly listOf(1L, 3L, 4L, 5L, 6L)
            userResult.waitingToWatch[0].thumbUrl shouldBe
                buildThumbUrl("rk-1", "/library/metadata/rk-1/thumb/99?X-Plex-Token=secret", "srv-1")
            userResult.waitingToWatch[1].thumbUrl.shouldBeNull()

            // Unrelated user playback does NOT evict Alice's cache entry
            seerrRepo.personalQueryCount shouldBe 1
            cache.invalidatePlayback(serverId = "srv-1", userId = "u-other", nowMs = nowMs)
            service.getPersonalRequestFunnelEncoded(linkedViewer).shouldBeRight()
                .shouldBeInstanceOf<StatsHttpResponse.PreEncoded<PersonalRequestFunnelResult>>()
            seerrRepo.personalQueryCount shouldBe 1

            // Alice's own playback DOES evict Alice's cache entry
            cache.invalidatePlayback(serverId = "srv-1", userId = "u-alice", nowMs = nowMs)
            service.getPersonalRequestFunnel(linkedViewer).shouldBeRight()
            seerrRepo.personalQueryCount shouldBe 2

            // Explicit limit=10 returns all 6 accessible waiting items without colliding with limit=5 cache entry
            val expandedUserResult = service.getPersonalRequestFunnel(linkedViewer, limit = 10).shouldBeRight()
            expandedUserResult.waitingToWatchTotalCount shouldBe 6
            expandedUserResult.waitingToWatch.map { it.requestId } shouldContainExactly listOf(1L, 3L, 4L, 5L, 6L, 7L)
            seerrRepo.personalQueryCount shouldBe 3

            // Encoded endpoint with limit=10 hits cache for limit=10 and limit=2 computes separately
            service.getPersonalRequestFunnelEncoded(linkedViewer, limit = 10).shouldBeRight()
                .shouldBeInstanceOf<StatsHttpResponse.PreEncoded<PersonalRequestFunnelResult>>()
            seerrRepo.personalQueryCount shouldBe 3
            val narrowUserResult = service.getPersonalRequestFunnel(linkedViewer, limit = 2).shouldBeRight()
            narrowUserResult.waitingToWatchTotalCount shouldBe 6
            narrowUserResult.waitingToWatch.map { it.requestId } shouldContainExactly listOf(1L, 3L)

            // Out-of-bounds limits return ValidationError on limit
            val zeroLimitErr =
                service.getPersonalRequestFunnel(linkedViewer, limit = 0).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            zeroLimitErr.fieldErrors.keys shouldContainExactly setOf("limit")
            val overMaxLimitErr =
                service.getPersonalRequestFunnelEncoded(linkedViewer, limit = 101).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            overMaxLimitErr.fieldErrors.keys shouldContainExactly setOf("limit")

            // ADMIN bypasses section filtering -> sees all 7 accessible (capped at 5 by default, or all 7 with limit=100)
            val adminResult = service.getPersonalRequestFunnel(linkedAdmin, rangeRaw = "90d").shouldBeRight()
            seerrRepo.lastPersonalFilter?.fromMs shouldBe nowMs - 90L * dayMs
            adminResult.waitingToWatchTotalCount shouldBe 7
            adminResult.waitingToWatch.map { it.requestId } shouldContainExactly listOf(1L, 2L, 3L, 4L, 5L)
            val adminExpanded =
                service.getPersonalRequestFunnel(linkedAdmin, rangeRaw = "90d", limit = 100).shouldBeRight()
            adminExpanded.waitingToWatchTotalCount shouldBe 7
            adminExpanded.waitingToWatch.map { it.requestId } shouldContainExactly listOf(1L, 2L, 3L, 4L, 5L, 6L, 7L)

            // Narrowed range with 0 requests preserves hasAnyRequests = true
            seerrRepo.personalReport = PersonalRequestFunnelReportRecord.EMPTY.copy(hasAnyRequests = true)
            val emptyWindow = service.getPersonalRequestFunnel(linkedViewer, rangeRaw = "30d").shouldBeRight()
            emptyWindow.hasAnyRequests shouldBe true
            emptyWindow.requestedCount shouldBe 0
            emptyWindow.waitingToWatch shouldBe emptyList()

            // Uncached encoded path also respects explicit limit
            val uncachedService =
                RequestFunnelService(
                    externalIntegrationRepository = FunnelFakeIntegrationRepo(seerrRecord()),
                    seerrRequestRepository =
                        FunnelFakeSeerrRepo(
                            personalReport =
                                PersonalRequestFunnelReportRecord(
                                    hasAnyRequests = true,
                                    requestedCount = 7,
                                    availableCount = 7,
                                    watchedByYouCount = 0,
                                    completedByYouCount = 0,
                                    unwatchedAvailableCount = 7,
                                    waitingCandidates = waitingItems,
                                ),
                        ),
                    mediaServerRepository = serverRepo(),
                    userRepository = userRepo(),
                    authAccountRepository = accountRepo(),
                    statsCache = null,
                    sectionAccessCheckerProvider = { checker },
                    clock = { nowMs },
                )
            val uncachedEncoded =
                uncachedService.getPersonalRequestFunnelEncoded(linkedAdmin, limit = 7).shouldBeRight()
                    .shouldBeInstanceOf<StatsHttpResponse.Direct<PersonalRequestFunnelResult>>()
            uncachedEncoded.value.waitingToWatch.map { it.requestId } shouldContainExactly listOf(1L, 2L, 3L, 4L, 5L, 6L, 7L)

            // Missing checker fails closed for USER (waitingToWatch empty)
            val noCheckerService =
                RequestFunnelService(
                    externalIntegrationRepository = FunnelFakeIntegrationRepo(seerrRecord()),
                    seerrRequestRepository =
                        FunnelFakeSeerrRepo(
                            personalReport =
                                PersonalRequestFunnelReportRecord(
                                    hasAnyRequests = true,
                                    requestedCount = 1,
                                    availableCount = 1,
                                    watchedByYouCount = 0,
                                    completedByYouCount = 0,
                                    unwatchedAvailableCount = 1,
                                    waitingCandidates = waitingItems.take(1),
                                ),
                        ),
                    mediaServerRepository = serverRepo(),
                    userRepository = userRepo(),
                    authAccountRepository = accountRepo(),
                    sectionAccessCheckerProvider = { null },
                    clock = { nowMs },
                )
            val failClosed = noCheckerService.getPersonalRequestFunnel(linkedViewer).shouldBeRight()
            failClosed.waitingToWatchTotalCount shouldBe 0
            failClosed.waitingToWatch shouldBe emptyList()

            // Exercise all requester sort orders, ALL range, TV mediaType, and cached encoded responses
            val fullService =
                RequestFunnelService(
                    externalIntegrationRepository = FunnelFakeIntegrationRepo(seerrRecord()),
                    seerrRequestRepository = FunnelFakeSeerrRepo(cachedCount = 10L, report = sampleReport()),
                    mediaServerRepository = serverRepo(),
                    userRepository = userRepo(),
                    authAccountRepository = accountRepo(),
                    statsCache = cache,
                    clock = { nowMs },
                )
            for (sort in RequestFunnelRequesterSort.entries) {
                fullService
                    .getRequestFunnelRequestersEncoded(
                        ADMIN,
                        rangeRaw = "all",
                        mediaTypeRaw = "tv",
                        sortRaw = sort.wireValue,
                    ).shouldBeRight()
            }
            fullService.getRequestFunnelEncoded(ADMIN, rangeRaw = "all", mediaTypeRaw = "tv").shouldBeRight()
            fullService.getRequestFunnelEncoded(ADMIN, rangeRaw = "all", mediaTypeRaw = "tv").shouldBeRight()

            cache.close()
        }

        test("coalesces concurrent admin and personal funnel calls on standby follower and disabled caches") {
            val nowMs = 1_750_000_000_000L
            val followerCache = StatsResultCache(isCacheActive = { false })
            val disabledCache = StatsResultCache(maxBytes = 0L)
            try {
                val adminComputes = AtomicInteger(0)
                val adminStarted = CompletableDeferred<Unit>()
                val adminGate = CompletableDeferred<Unit>()
                val personalComputes = AtomicInteger(0)
                val personalStarted = CompletableDeferred<Unit>()
                val personalGate = CompletableDeferred<Unit>()
                val gatedSeerrRepo =
                    object : SeerrRequestRepository by FunnelFakeSeerrRepo(
                        cachedCount = 10L,
                        report = sampleReport(),
                        personalReport =
                            PersonalRequestFunnelReportRecord(
                                hasAnyRequests = true,
                                requestedCount = 2,
                                availableCount = 2,
                                watchedByYouCount = 1,
                                completedByYouCount = 1,
                                unwatchedAvailableCount = 1,
                            ),
                    ) {
                        override suspend fun analyzeRequestFunnel(
                            filter: RequestFunnelFilter,
                        ): Either<MiruError.PersistenceError, RequestFunnelReportRecord> {
                            adminComputes.incrementAndGet()
                            adminStarted.complete(Unit)
                            adminGate.await()
                            return sampleReport().right()
                        }

                        override suspend fun analyzePersonalRequestFunnel(
                            filter: PersonalRequestFunnelFilter,
                        ): Either<MiruError.PersistenceError, PersonalRequestFunnelReportRecord> {
                            personalComputes.incrementAndGet()
                            personalStarted.complete(Unit)
                            personalGate.await()
                            return PersonalRequestFunnelReportRecord(
                                hasAnyRequests = true,
                                requestedCount = 2,
                                availableCount = 2,
                                watchedByYouCount = 1,
                                completedByYouCount = 1,
                                unwatchedAvailableCount = 1,
                            ).right()
                        }
                    }

                val followerService =
                    RequestFunnelService(
                        externalIntegrationRepository = FunnelFakeIntegrationRepo(seerrRecord()),
                        seerrRequestRepository = gatedSeerrRepo,
                        mediaServerRepository = serverRepo(),
                        userRepository = userRepo(),
                        authAccountRepository = accountRepo(),
                        statsCache = followerCache,
                        clock = { nowMs },
                    )
                val adminResults =
                    coroutineScope {
                        val deferreds =
                            (1..6).map { idx ->
                                async(Dispatchers.Default) {
                                    if (idx % 2 == 0) {
                                        followerService.getRequestFunnelEncoded(ADMIN, rangeRaw = "90d")
                                    } else {
                                        followerService.getRequestFunnel(ADMIN, rangeRaw = "90d").map { StatsHttpResponse.Direct(it) }
                                    }
                                }
                            }
                        withTimeout(5_000L) { adminStarted.await() }
                        delay(50L)
                        adminGate.complete(Unit)
                        deferreds.awaitAll()
                    }
                adminComputes.get() shouldBe 1
                followerCache.entryCount() shouldBe 0
                adminResults.forEach { res ->
                    res.shouldBeRight().shouldBeInstanceOf<StatsHttpResponse.Direct<RequestFunnelResult>>()
                }

                val disabledService =
                    RequestFunnelService(
                        externalIntegrationRepository = FunnelFakeIntegrationRepo(seerrRecord()),
                        seerrRequestRepository = gatedSeerrRepo,
                        mediaServerRepository = serverRepo(),
                        userRepository = userRepo(),
                        authAccountRepository = accountRepo(),
                        statsCache = disabledCache,
                        clock = { nowMs },
                    )
                val linkedViewer = VIEWER.copy(linkedMediaUserIds = setOf("u-alice"))
                val personalResults =
                    coroutineScope {
                        val deferreds =
                            (1..6).map {
                                async(Dispatchers.Default) {
                                    disabledService.getPersonalRequestFunnelEncoded(linkedViewer, rangeRaw = "all")
                                }
                            }
                        withTimeout(5_000L) { personalStarted.await() }
                        delay(50L)
                        personalGate.complete(Unit)
                        deferreds.awaitAll()
                    }
                personalComputes.get() shouldBe 1
                disabledCache.entryCount() shouldBe 0
                personalResults.forEach { res ->
                    res.shouldBeRight().shouldBeInstanceOf<StatsHttpResponse.Direct<PersonalRequestFunnelResult>>()
                }
            } finally {
                followerCache.close()
                disabledCache.close()
            }
        }

        test(
            "coalesces concurrent requester leaderboard calls on follower cache " +
                "and routes uncached calls through bulkhead and telemetry",
        ) {
            val nowMs = 1_750_000_000_000L
            val followerCache = StatsResultCache(isCacheActive = { false })
            try {
                val requesterComputes = AtomicInteger(0)
                val requesterStarted = CompletableDeferred<Unit>()
                val requesterGate = CompletableDeferred<Unit>()
                val gatedRepo =
                    object : SeerrRequestRepository by FunnelFakeSeerrRepo(cachedCount = 10L, report = sampleReport()) {
                        override suspend fun analyzeRequestFunnel(
                            filter: RequestFunnelFilter,
                        ): Either<MiruError.PersistenceError, RequestFunnelReportRecord> {
                            requesterComputes.incrementAndGet()
                            requesterStarted.complete(Unit)
                            requesterGate.await()
                            return sampleReport().right()
                        }
                    }
                val followerService =
                    RequestFunnelService(
                        externalIntegrationRepository = FunnelFakeIntegrationRepo(seerrRecord()),
                        seerrRequestRepository = gatedRepo,
                        mediaServerRepository = serverRepo(),
                        userRepository = userRepo(),
                        authAccountRepository = accountRepo(),
                        statsCache = followerCache,
                        clock = { nowMs },
                    )
                val results =
                    coroutineScope {
                        val deferreds =
                            (1..4).map { idx ->
                                async(Dispatchers.Default) {
                                    if (idx % 2 == 0) {
                                        followerService.getRequestFunnelRequestersEncoded(ADMIN, rangeRaw = "90d")
                                    } else {
                                        followerService
                                            .getRequestFunnelRequesters(ADMIN, rangeRaw = "90d")
                                            .map { StatsHttpResponse.Direct(it) }
                                    }
                                }
                            }
                        withTimeout(5_000L) { requesterStarted.await() }
                        delay(50L)
                        requesterGate.complete(Unit)
                        deferreds.awaitAll()
                    }
                requesterComputes.get() shouldBe 1
                followerCache.entryCount() shouldBe 0
                results.forEach { res ->
                    res.shouldBeRight().shouldBeInstanceOf<StatsHttpResponse.Direct<RequestFunnelRequestersResult>>()
                }
            } finally {
                followerCache.close()
            }

            val observedMetrics = mutableListOf<Pair<String, String>>()
            val bulkhead = AnalyticsReadBulkhead(maxConcurrent = 2, acquireTimeoutMs = 5_000L)
            val telemetry =
                AnalyticsQueryTelemetry(
                    slowQueryThresholdMs = 60_000L,
                    listener = { endpoint, range, _ -> observedMetrics += endpoint to range },
                )
            val uncachedService =
                RequestFunnelService(
                    externalIntegrationRepository = FunnelFakeIntegrationRepo(seerrRecord()),
                    seerrRequestRepository = FunnelFakeSeerrRepo(cachedCount = 10L, report = sampleReport()),
                    mediaServerRepository = serverRepo(),
                    userRepository = userRepo(),
                    authAccountRepository = accountRepo(),
                    statsCache = null,
                    readBulkhead = bulkhead,
                    analyticsTelemetry = telemetry,
                    clock = { nowMs },
                )
            uncachedService.getRequestFunnel(ADMIN, rangeRaw = "30d").shouldBeRight()
            uncachedService.getRequestFunnelEncoded(ADMIN, rangeRaw = "30d").shouldBeRight()
            uncachedService.getRequestFunnelRequesters(ADMIN, rangeRaw = "90d").shouldBeRight()
            uncachedService.getRequestFunnelRequestersEncoded(ADMIN, rangeRaw = "90d").shouldBeRight()
            observedMetrics shouldContainExactly
                listOf(
                    "request_funnel" to "30d",
                    "request_funnel" to "30d",
                    "request_funnel_requesters" to "90d",
                    "request_funnel_requesters" to "90d",
                )
        }

        test("unified pipeline serves Silo + Seerr admin and personal funnels and returns 409 when no source is active") {
            val nowMs = 1_750_000_000_000L
            val dayMs = 86_400_000L
            val linkedViewer = VIEWER.copy(linkedMediaUserIds = setOf("u-alice"))
            val siloProvider =
                mockk<CanonicalRequestProvider> {
                    every { source } returns
                        CanonicalSourceRef(
                            providerType = "silo",
                            instanceId = "srv-silo",
                            displayName = "Home Silo",
                            serverId = "srv-silo",
                        )
                }
            val unifiedRepo =
                mockk<MediaRequestRepository> {
                    coEvery { count() } returns 5L.right()
                    coEvery { analyzeRequestFunnel(any()) } returns sampleReport().right()
                    coEvery { analyzePersonalRequestFunnel(any()) } returns
                        PersonalRequestFunnelReportRecord(
                            hasAnyRequests = true,
                            requestedCount = 3,
                            availableCount = 2,
                            watchedByYouCount = 1,
                            completedByYouCount = 1,
                            unwatchedAvailableCount = 1,
                            medianTimeToFirstPlaySec = 3_600L,
                            waitingCandidates =
                                listOf(
                                    PersonalWaitingRequestRecord(
                                        requestId = 9001L,
                                        canonicalId = "silo-srv-silo-uuid-1",
                                        sourceType = "silo",
                                        sourceInstanceId = "srv-silo",
                                        mediaType = ExternalMediaType.MOVIE,
                                        is4k = true,
                                        serverId = "srv-1",
                                        ratingKey = "rk-1",
                                        sectionKey = "sec-allowed",
                                        title = "Past Lives",
                                        year = 2023,
                                        requestedAtMs = nowMs - 10 * dayMs,
                                        availableAtMs = nowMs - 5 * dayMs,
                                    ),
                                ),
                        ).right()
                }
            val checker =
                mockk<MediaSectionAccessChecker> {
                    coEvery { canAccessKnownSection(linkedViewer, "srv-1", "sec-allowed") } returns true.right()
                }

            val emptyRegistry =
                mockk<CanonicalRequestSourceRegistry> {
                    coEvery { availability() } returns
                        CanonicalSourceAvailability(configuredSourceCount = 0, enabledSourceCount = 0).right()
                }
            val noSourceService =
                RequestFunnelService(
                    externalIntegrationRepository = FunnelFakeIntegrationRepo(null),
                    seerrRequestRepository = FunnelFakeSeerrRepo(),
                    mediaServerRepository = serverRepo(),
                    userRepository = userRepo(),
                    authAccountRepository = accountRepo(),
                    mediaRequestRepository = unifiedRepo,
                    canonicalRequestSourceRegistry = emptyRegistry,
                    clock = { nowMs },
                )
            noSourceService.getRequestFunnel(ADMIN).shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
            noSourceService.getPersonalRequestFunnel(linkedViewer).shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()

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
                RequestFunnelService(
                    externalIntegrationRepository = FunnelFakeIntegrationRepo(null),
                    seerrRequestRepository = FunnelFakeSeerrRepo(),
                    mediaServerRepository = serverRepo(),
                    userRepository = userRepo(),
                    authAccountRepository = accountRepo(),
                    mediaRequestRepository = unifiedRepo,
                    canonicalRequestSourceRegistry = unconfiguredRegistry,
                    clock = { nowMs },
                )
            unconfiguredService.getRequestFunnel(ADMIN).shouldBeRight().seerrConfigured shouldBe false
            unconfiguredService.getPersonalRequestFunnel(linkedViewer).shouldBeRight().seerrConfigured shouldBe false

            val activeRegistry =
                mockk<CanonicalRequestSourceRegistry> {
                    coEvery { availability() } returns
                        CanonicalSourceAvailability(configuredSourceCount = 1, enabledSourceCount = 1).right()
                    coEvery { listSources() } returns listOf(siloProvider).right()
                }
            val activeService =
                RequestFunnelService(
                    externalIntegrationRepository = FunnelFakeIntegrationRepo(null),
                    seerrRequestRepository = FunnelFakeSeerrRepo(),
                    mediaServerRepository = serverRepo(),
                    userRepository = userRepo(),
                    authAccountRepository = accountRepo(),
                    sectionAccessCheckerProvider = { checker },
                    mediaRequestRepository = unifiedRepo,
                    canonicalRequestSourceRegistry = activeRegistry,
                    clock = { nowMs },
                )
            val adminRes = activeService.getRequestFunnel(ADMIN).shouldBeRight()
            adminRes.seerrConfigured shouldBe true
            adminRes.cachedRequestCount shouldBe 5L

            val personalRes = activeService.getPersonalRequestFunnel(linkedViewer).shouldBeRight()
            personalRes.seerrConfigured shouldBe true
            personalRes.waitingToWatch.single().id shouldBe "silo-srv-silo-uuid-1"
            personalRes.waitingToWatch.single().sourceType shouldBe "silo"
            personalRes.waitingToWatch.single().sourceName shouldBe "Home Silo"
        }
    })
