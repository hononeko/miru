package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalActorRef
import app.hononeko.miru.canonical.CanonicalExternalIds
import app.hononeko.miru.canonical.CanonicalMirrorRef
import app.hononeko.miru.canonical.CanonicalPage
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.canonical.CanonicalSourceAvailability
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.notification.NotificationChannel
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.notification.UserNotificationKind
import app.hononeko.miru.notification.UserNotificationSeverity
import app.hononeko.miru.webhook.RecordingWebhookEmitter
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import app.hononeko.miru.canonical.CanonicalUnconfiguredSource
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.persistence.model.AuthAccountProfileRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.MediaRequestCacheRecord
import app.hononeko.miru.persistence.model.MediaRequestContextRecord
import app.hononeko.miru.persistence.model.MediaRequestEntityMetadata
import app.hononeko.miru.persistence.model.MediaRequestSourceSettingsRecord
import app.hononeko.miru.persistence.model.MediaRequestSourceStatusRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.MediaSeerrLookupInput
import app.hononeko.miru.persistence.model.PersonalRequestFunnelFilter
import app.hononeko.miru.persistence.model.PersonalRequestFunnelReportRecord
import app.hononeko.miru.persistence.model.RequestFunnelFilter
import app.hononeko.miru.persistence.model.RequestFunnelReportRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.ZombieRequestFilter
import app.hononeko.miru.persistence.model.ZombieRequestReportRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalMediaRequest
import app.hononeko.miru.requests.CanonicalMediaTitleInfo
import app.hononeko.miru.requests.CanonicalRequestCapabilities
import app.hononeko.miru.requests.CanonicalRequestDecision
import app.hononeko.miru.requests.CanonicalRequestDecisionKind
import app.hononeko.miru.requests.CanonicalRequestDecisionOutcome
import app.hononeko.miru.requests.CanonicalRequestEvent
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import app.hononeko.miru.requests.CanonicalRequestSourceStatus
import app.hononeko.miru.requests.CanonicalRequestStatus
import app.hononeko.miru.requests.CanonicalRequestTarget
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import app.hononeko.miru.persistence.repository.resolveOptionalServerId

private class InMemoryMediaRequestRepository(
    private val entityMeta: Map<Long, MediaRequestEntityMetadata> = emptyMap(),
) : MediaRequestRepository {
    val records = LinkedHashMap<String, MediaRequestCacheRecord>()
    val statuses = LinkedHashMap<Pair<String, String>, MediaRequestSourceStatusRecord>()
    val settings = LinkedHashMap<Pair<String, String>, MediaRequestSourceSettingsRecord>()
    var findAllCalls = 0
    var upsertBatchCalls = 0
    var pruneCalls = 0

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<MediaRequestCacheRecord>> {
        findAllCalls += 1
        return records.values.sortedByDescending { it.requestedAtMs }.right()
    }

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, MediaRequestCacheRecord?> = records[id].right()

    override suspend fun findByExternalKey(
        sourceType: String,
        sourceInstanceId: String,
        externalRequestId: String,
    ): Either<MiruError.PersistenceError, MediaRequestCacheRecord?> =
        records.values
            .firstOrNull {
                it.sourceType.equals(sourceType, ignoreCase = true) &&
                    it.sourceInstanceId == sourceInstanceId &&
                    it.externalRequestId == externalRequestId
            }.right()

    override suspend fun upsertBatch(records: Collection<MediaRequestCacheRecord>): Either<MiruError.PersistenceError, Int> {
        upsertBatchCalls += 1
        records.forEach { upsertOne(it) }
        return records.size.right()
    }

    override suspend fun upsertOne(record: MediaRequestCacheRecord): Either<MiruError.PersistenceError, MediaRequestCacheRecord> {
        val normType = record.sourceType.lowercase(Locale.ROOT)
        val existing =
            this.records.values.firstOrNull {
                it.sourceType == normType &&
                    it.sourceInstanceId == record.sourceInstanceId &&
                    it.externalRequestId == record.externalRequestId
            }
        val effective = record.copy(id = existing?.id ?: record.id, sourceType = normType)
        this.records[effective.id] = effective
        return effective.right()
    }

    override suspend fun deleteById(id: String): Either<MiruError.PersistenceError, Boolean> = (records.remove(id) != null).right()

    override suspend fun pruneNotInForSource(
        sourceType: String,
        sourceInstanceId: String,
        activeExternalIds: Set<String>,
    ): Either<MiruError.PersistenceError, Int> {
        pruneCalls += 1
        val normType = sourceType.lowercase(Locale.ROOT)
        val toRemove =
            records.values
                .filter {
                    it.sourceType == normType &&
                        it.sourceInstanceId == sourceInstanceId &&
                        it.externalRequestId !in activeExternalIds
                }.map { it.id }
        toRemove.forEach { records.remove(it) }
        return toRemove.size.right()
    }

    override suspend fun deleteBySourceType(sourceType: String): Either<MiruError.PersistenceError, Int> {
        val normType = sourceType.lowercase(Locale.ROOT)
        val toRemove = records.values.filter { it.sourceType == normType }.map { it.id }
        toRemove.forEach { records.remove(it) }
        return toRemove.size.right()
    }

    override suspend fun count(): Either<MiruError.PersistenceError, Long> = records.size.toLong().right()

    override suspend fun countBySourceType(sourceType: String): Either<MiruError.PersistenceError, Long> =
        records.values.count { it.sourceType.equals(sourceType, ignoreCase = true) }.toLong().right()

    override suspend fun countBySource(): Either<MiruError.PersistenceError, Map<Pair<String, String>, Long>> =
        records.values
            .groupingBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
            .eachCount()
            .mapValues { it.value.toLong() }
            .right()

    override suspend fun findAllSourceStatuses(): Either<MiruError.PersistenceError, List<MediaRequestSourceStatusRecord>> =
        statuses.values.toList().right()

    override suspend fun findSourceStatus(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, MediaRequestSourceStatusRecord?> =
        statuses[sourceType.lowercase(Locale.ROOT) to sourceInstanceId].right()

    override suspend fun upsertSourceStatus(
        status: MediaRequestSourceStatusRecord,
    ): Either<MiruError.PersistenceError, MediaRequestSourceStatusRecord> {
        val norm = status.copy(sourceType = status.sourceType.lowercase(Locale.ROOT))
        statuses[norm.sourceType to norm.sourceInstanceId] = norm
        return norm.right()
    }

    override suspend fun deleteSourceStatus(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Boolean> =
        (statuses.remove(sourceType.lowercase(Locale.ROOT) to sourceInstanceId) != null).right()

    override suspend fun deleteSourceStatusesByType(sourceType: String): Either<MiruError.PersistenceError, Int> {
        val keys = statuses.keys.filter { it.first.equals(sourceType, ignoreCase = true) }
        keys.forEach { statuses.remove(it) }
        return keys.size.right()
    }

    override suspend fun findAllSourceSettings(): Either<MiruError.PersistenceError, List<MediaRequestSourceSettingsRecord>> =
        settings.values.toList().right()

    override suspend fun findSourceSettings(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, MediaRequestSourceSettingsRecord?> =
        settings[sourceType.lowercase(Locale.ROOT) to sourceInstanceId].right()

    override suspend fun upsertSourceSettings(
        settings: MediaRequestSourceSettingsRecord,
    ): Either<MiruError.PersistenceError, MediaRequestSourceSettingsRecord> {
        val norm = settings.copy(sourceType = settings.sourceType.lowercase(Locale.ROOT))
        this.settings[norm.sourceType to norm.sourceInstanceId] = norm
        return norm.right()
    }

    override suspend fun deleteSourceSettings(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Boolean> =
        (settings.remove(sourceType.lowercase(Locale.ROOT) to sourceInstanceId) != null).right()

    override suspend fun resolveMediaMetadataForEntities(
        entityIds: Collection<Long>,
    ): Either<MiruError.PersistenceError, Map<Long, MediaRequestEntityMetadata>> =
        entityIds.mapNotNull { id -> entityMeta[id]?.let { id to it } }.toMap().right()

    override suspend fun findZombieRequests(filter: ZombieRequestFilter) = ZombieRequestReportRecord.EMPTY.right()

    override suspend fun analyzeRequestFunnel(filter: RequestFunnelFilter) = RequestFunnelReportRecord.EMPTY.right()

    override suspend fun analyzePersonalRequestFunnel(filter: PersonalRequestFunnelFilter) =
        PersonalRequestFunnelReportRecord.EMPTY.right()

    override suspend fun findMediaRequestContext(input: MediaSeerrLookupInput) = MediaRequestContextRecord.EMPTY.right()
}

private class FakeCanonicalRequestProvider(
    override val source: CanonicalSourceRef,
    override val capabilities: CanonicalRequestCapabilities =
        CanonicalRequestCapabilities(
            supportedDecisions =
                setOf(
                    CanonicalRequestDecisionKind.APPROVE,
                    CanonicalRequestDecisionKind.DECLINE,
                    CanonicalRequestDecisionKind.RETRY,
                    CanonicalRequestDecisionKind.CANCEL,
                ),
            supportsDeclineReason = true,
            supportsCancelReason = true,
            supportsEvents = true,
        ),
    var statusResult: Either<MiruError, CanonicalRequestSourceStatus> =
        CanonicalRequestSourceStatus(
            enabled = true,
            accessMode = CanonicalAccessMode.FULL,
            effectiveDecisions = capabilities.supportedDecisions,
        ).right(),
    var statusCalls: Int = 0,
    override var isEnabled: Boolean = true,
    override var isTriageAllowed: Boolean = true,
    var pages: Map<String?, Either<MiruError, CanonicalPage<CanonicalMediaRequest>>> = emptyMap(),
    var eventsResult: Either<MiruError, List<CanonicalRequestEvent>> = emptyList<CanonicalRequestEvent>().right(),
    var titleLookupHandler: (CanonicalRequestMediaType, Long) -> Either<MiruError, CanonicalMediaTitleInfo?> = { _, _ -> null.right() },
    var decisionHandler: (CanonicalRequestDecision) -> Either<MiruError, CanonicalRequestDecisionOutcome> = {
        MiruError.UpstreamUnavailable(source.providerType, "not stubbed").left()
    },
) : CanonicalRequestProvider {
    override suspend fun fetchStatus(): Either<MiruError, CanonicalRequestSourceStatus> {
        statusCalls += 1
        return statusResult
    }

    override suspend fun fetchRequestsPage(
        cursor: String?,
        pageSize: Int,
    ) = pages[cursor] ?: CanonicalPage<CanonicalMediaRequest>(emptyList()).right()

    override suspend fun fetchRequestEvents(externalRequestId: String) = eventsResult

    override suspend fun fetchMediaTitleInfo(
        mediaType: CanonicalRequestMediaType,
        tmdbId: Long,
    ) = titleLookupHandler(mediaType, tmdbId)

    override fun buildDeepLinkUrl(
        externalRequestId: String?,
        mediaType: CanonicalRequestMediaType?,
        tmdbId: Long?,
        forAdmin: Boolean,
    ): String? {
        val base = source.validatedExternalBaseUrl ?: return null
        return if (externalRequestId != null) "$base/requests/$externalRequestId" else "$base/requests"
    }

    override suspend fun applyDecision(decision: CanonicalRequestDecision) = decisionHandler(decision)
}

private class FakeRequestSourceRegistry(
    var providers: List<CanonicalRequestProvider> = emptyList(),
    var unconfigured: List<CanonicalUnconfiguredSource> = emptyList(),
) : CanonicalRequestSourceRegistry {
    override suspend fun listSources() = providers.right()

    override suspend fun findSource(
        providerType: String,
        instanceId: String,
    ) = providers
        .firstOrNull {
            it.source.providerType.equals(providerType, ignoreCase = true) && it.source.instanceId == instanceId
        }.right()

    override suspend fun availability() =
        CanonicalSourceAvailability(
            configuredSourceCount = providers.size,
            enabledSourceCount = providers.size,
            unconfiguredEnabledIntegrations = unconfigured,
        ).right()
}

class MediaRequestServicesTest :
    FunSpec({
        val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)
        val viewer = MiruPrincipal(accountId = "acc-user", username = "viewer", role = MiruRole.USER)

        fun buildBaseMocks(): Triple<MediaGraphReadRepository, UserRepository, AuthAccountRepository> {
            val mediaGraph = mockk<MediaGraphReadRepository>()
            coEvery { mediaGraph.resolveMediaEntityIdsByExternalGuids("movie", any()) } returns
                mapOf("tmdb://550" to 101L).right()
            coEvery { mediaGraph.resolveMediaEntityIdsByExternalGuids("show", any()) } returns emptyMap<String, Long>().right()
            coEvery { mediaGraph.resolveMediaEntityIdsByRatingKeys(any(), any()) } returns emptyMap<String, Long>().right()

            val userRepo = mockk<UserRepository>()
            coEvery { userRepo.findAll() } returns
                listOf(
                    UserRecord(
                        id = "u-silo-1",
                        serverId = "srv-silo",
                        externalUserId = "silo-user-1",
                        username = "alice",
                        displayName = "Alice",
                        email = "alice@example.com",
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                ).right()
            coEvery { userRepo.findByIds(any()) } returns
                listOf(
                    UserRecord(
                        id = "u-silo-1",
                        serverId = "srv-silo",
                        externalUserId = "silo-user-1",
                        username = "alice",
                        displayName = "Alice",
                        email = "alice@example.com",
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                ).right()

            val accountRepo = mockk<AuthAccountRepository>()
            coEvery { accountRepo.findAll() } returns
                listOf(
                    AuthAccountRecord(
                        id = "acc-alice",
                        username = "alice",
                        usernameNormalized = "alice",
                        displayName = "Alice Prime",
                        email = "alice@example.com",
                        passwordHash = "synthetic-hash",
                        role = "USER",
                        authProvider = "LOCAL",
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                ).right()
            coEvery { accountRepo.findAllMediaUserLinks() } returns mapOf("u-silo-1" to "acc-alice").right()
            coEvery { accountRepo.findAccountIdsByMediaUserIds(any()) } returns mapOf("u-silo-1" to "acc-alice").right()
            coEvery { accountRepo.findLinkedMediaUserIds(any()) } returns setOf("u-silo-1").right()
            coEvery { accountRepo.findProfilesByIds(any()) } returns
                mapOf(
                    "acc-alice" to
                        AuthAccountProfileRecord(
                            id = "acc-alice",
                            username = "alice",
                            displayName = "Alice Prime",
                        ),
                ).right()

            return Triple(mediaGraph, userRepo, accountRepo)
        }

        test("MediaRequestSyncService isolates failing source, backfills Seerr title from media_entities, and deduplicates in query") {
            val (mediaGraph, userRepo, accountRepo) = buildBaseMocks()
            val serverRepo = mockk<MediaServerRepository>()
            coEvery { serverRepo.findAll() } returns emptyList<app.hononeko.miru.persistence.model.MediaServerRecord>().right()
            val entityMeta =
                mapOf(
                    101L to
                        MediaRequestEntityMetadata(
                            entityId = 101L,
                            title = "Fight Club",
                            year = 1999,
                            liveServerId = "srv-silo",
                            liveRatingKey = "rk-550",
                            thumbPath = "/thumb/550",
                            isAvailable = true,
                        ),
                )
            val repo = InMemoryMediaRequestRepository(entityMeta)

            val siloProvider =
                FakeCanonicalRequestProvider(
                    source =
                        CanonicalSourceRef(
                            providerType = "silo",
                            instanceId = "srv-silo",
                            displayName = "My Silo",
                            serverId = "srv-silo",
                            externalBaseUrl = "https://silo.example.com",
                        ),
                    pages =
                        mapOf(
                            null to
                                CanonicalPage(
                                    items =
                                        listOf(
                                            CanonicalMediaRequest(
                                                externalId = "silo-1",
                                                status = CanonicalRequestStatus.PENDING,
                                                mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                                                mediaType = CanonicalRequestMediaType.MOVIE,
                                                title = "Fight Club",
                                                year = 1999,
                                                externalIds = CanonicalExternalIds(tmdbId = 550L),
                                                requester = CanonicalActorRef(externalUserId = "silo-user-1", displayName = "alice"),
                                                mirrorRefs = listOfNotNull(CanonicalMirrorRef.of("seerr", "42")),
                                                requestedAtMs = 5_000L,
                                            ),
                                        ),
                                ).right(),
                        ),
                    eventsResult =
                        listOf(
                            CanonicalRequestEvent(id = "ev-1", type = "created", actorUsername = "alice", createdAtMs = 5_000L),
                        ).right(),
                )
            val seerrProvider =
                FakeCanonicalRequestProvider(
                    source =
                        CanonicalSourceRef(
                            providerType = "seerr",
                            instanceId = "int-seerr",
                            displayName = "Seerr",
                            externalBaseUrl = "https://seerr.example.com",
                        ),
                    pages =
                        mapOf(
                            null to
                                CanonicalPage(
                                    items =
                                        listOf(
                                            // Mirrored request (null title/year resolved from media_entities!)
                                            CanonicalMediaRequest(
                                                externalId = "42",
                                                status = CanonicalRequestStatus.PENDING,
                                                mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                                                mediaType = CanonicalRequestMediaType.MOVIE,
                                                title = null,
                                                year = null,
                                                externalIds = CanonicalExternalIds(tmdbId = 550L),
                                                requester = CanonicalActorRef(email = "alice@example.com"),
                                                requestedAtMs = 5_000L,
                                            ),
                                            // Distinct Seerr-only failed request
                                            CanonicalMediaRequest(
                                                externalId = "99",
                                                status = CanonicalRequestStatus.FAILED,
                                                mediaStatus = CanonicalMediaAvailabilityStatus.UNKNOWN,
                                                mediaType = CanonicalRequestMediaType.MOVIE,
                                                title = null,
                                                year = null,
                                                externalIds = CanonicalExternalIds(tmdbId = 550L),
                                                requester = CanonicalActorRef(email = "alice@example.com"),
                                                requestedAtMs = 6_000L,
                                            ),
                                        ),
                                ).right(),
                        ),
                )
            val brokenProvider =
                FakeCanonicalRequestProvider(
                    source =
                        CanonicalSourceRef(
                            providerType = "silo",
                            instanceId = "srv-broken",
                            displayName = "Offline Silo",
                            serverId = "srv-broken",
                        ),
                    statusResult = MiruError.UpstreamUnavailable("silo", "connection refused").left(),
                )

            val registry = FakeRequestSourceRegistry(providers = listOf(siloProvider, seerrProvider, brokenProvider))
            var invalidatedCount = 0
            val syncService =
                MediaRequestSyncService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    onSyncCompleted = { invalidatedCount += 1 },
                    clock = { 10_000L },
                )

            val syncSummary = syncService.syncAll().shouldBeRight()
            syncSummary.sourcesAttempted shouldBe 3
            syncSummary.sourcesSucceeded shouldBe 2
            syncSummary.sourcesFailed shouldBe 1
            syncSummary.syncedCount shouldBe 3
            invalidatedCount shouldBe 1

            // Seerr row 99 backfilled title/year from media_entities without any N+1 calls
            val seerr99 = repo.findByExternalKey("seerr", "int-seerr", "99").shouldBeRight().shouldNotBeNull()
            seerr99.title shouldBe "Fight Club"
            seerr99.year shouldBe 1999

            // Broken source recorded UNAVAILABLE without blocking healthy sources
            val brokenStatus = repo.findSourceStatus("silo", "srv-broken").shouldBeRight().shouldNotBeNull()
            brokenStatus.accessMode shouldBe CanonicalAccessMode.UNAVAILABLE
            brokenStatus.lastError.shouldNotBeNull()

            // QueryService deduplicates mirrored pair (silo-1 + seerr-42 -> 1 pending + 1 failed = 2 total)
            val queryService =
                MediaRequestQueryService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaServerRepository = serverRepo,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                )

            queryService.getSummary(viewer).shouldBeLeft()
            val summary = queryService.getSummary(admin).shouldBeRight()
            summary.hasSources shouldBe true
            summary.counts.needsApproval shouldBe 1
            summary.counts.failed shouldBe 1
            summary.counts.total shouldBe 2

            val list = queryService.listRequests(admin, viewRaw = "all").shouldBeRight()
            list.items shouldHaveSize 2
            val mirroredItem = list.items.first { it.externalRequestId == "silo-1" }
            mirroredItem.mirroredSources shouldHaveSize 1
            mirroredItem.mirroredSources.single().externalUrl shouldBe "https://seerr.example.com/requests/42"
            mirroredItem.requesterDisplayName shouldBe "Alice Prime"
            mirroredItem.availableDecisions shouldContainExactlyInAnyOrder
                listOf(
                    CanonicalRequestDecisionKind.APPROVE,
                    CanonicalRequestDecisionKind.DECLINE,
                    CanonicalRequestDecisionKind.CANCEL,
                )

            val detail = queryService.getRequestDetail(admin, mirroredItem.id).shouldBeRight()
            detail.eventsSupported shouldBe true
            detail.events shouldHaveSize 1
            detail.events.single().type shouldBe "created"
        }

        test(
            "MediaRequestTriageService dispatches decisions, refreshes cache, " +
                "and distinguishes INSUFFICIENT_SCOPE vs INVALID_CREDENTIALS",
        ) {
            val (mediaGraph, userRepo, accountRepo) = buildBaseMocks()
            val serverRepo = mockk<MediaServerRepository>()
            val repo = InMemoryMediaRequestRepository()

            val provider =
                FakeCanonicalRequestProvider(
                    source =
                        CanonicalSourceRef(
                            providerType = "silo",
                            instanceId = "srv-silo",
                            displayName = "My Silo",
                            serverId = "srv-silo",
                            externalBaseUrl = "https://silo.example.com",
                        ),
                )
            val registry = FakeRequestSourceRegistry(providers = listOf(provider))
            val queryService =
                MediaRequestQueryService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaServerRepository = serverRepo,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                )
            var invalidations = 0
            val triageService =
                MediaRequestTriageService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    queryService = queryService,
                    onMutationCompleted = { invalidations += 1 },
                    clock = { 20_000L },
                )

            repo
                .upsertOne(
                    MediaRequestCacheRecord(
                        id = "req-1",
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo",
                        serverId = "srv-silo",
                        externalRequestId = "silo-1",
                        requestStatus = CanonicalRequestStatus.PENDING,
                        mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                        mediaType = CanonicalRequestMediaType.MOVIE,
                        title = "Dune",
                        year = 2021,
                        requestedAtMs = 1_000L,
                        syncedAtMs = 2_000L,
                    ),
                ).shouldBeRight()

            // 1. INSUFFICIENT_SCOPE (403) flips source status to READ_ONLY with empty effectiveDecisions
            provider.decisionHandler = {
                MiruError
                    .UpstreamAuthError(
                        provider = "silo",
                        message = "Insufficient scope",
                        detail = "API key requires admin:requests:write scope",
                        reason = UpstreamAuthReason.INSUFFICIENT_SCOPE,
                        httpStatusCode = 403,
                    ).left()
            }
            triageService.applyDecision(admin, "req-1", CanonicalRequestDecisionKind.APPROVE).shouldBeLeft()
            val roStatus = repo.findSourceStatus("silo", "srv-silo").shouldBeRight().shouldNotBeNull()
            roStatus.accessMode shouldBe CanonicalAccessMode.READ_ONLY
            roStatus.effectiveDecisions shouldBe emptySet()

            // 2. INVALID_CREDENTIALS (401) records UNAVAILABLE (never misclassified as READ_ONLY)
            provider.decisionHandler = {
                MiruError
                    .UpstreamAuthError(
                        provider = "silo",
                        message = "Invalid API key",
                        detail = "Invalid API key",
                        reason = UpstreamAuthReason.INVALID_CREDENTIALS,
                        httpStatusCode = 401,
                    ).left()
            }
            triageService.applyDecision(admin, "req-1", CanonicalRequestDecisionKind.APPROVE).shouldBeLeft()
            val unavailStatus = repo.findSourceStatus("silo", "srv-silo").shouldBeRight().shouldNotBeNull()
            unavailStatus.accessMode shouldBe CanonicalAccessMode.UNAVAILABLE

            // 3. Successful approve updates cache immediately, restores FULL status, and invalidates stats cache
            provider.decisionHandler = {
                CanonicalRequestDecisionOutcome
                    .Updated(
                        CanonicalMediaRequest(
                            externalId = "silo-1",
                            status = CanonicalRequestStatus.APPROVED,
                            mediaStatus = CanonicalMediaAvailabilityStatus.PROCESSING,
                            mediaType = CanonicalRequestMediaType.MOVIE,
                            title = "Dune",
                            year = 2021,
                            requestedAtMs = 1_000L,
                            approvedAtMs = 20_000L,
                            updatedAtMs = 20_000L,
                        ),
                    ).right()
            }
            val approved = triageService.applyDecision(admin, "req-1", CanonicalRequestDecisionKind.APPROVE).shouldBeRight()
            approved.id shouldBe "req-1"
            approved.requestStatus shouldBe CanonicalRequestStatus.APPROVED
            invalidations shouldBe 1
            val restoredStatus = repo.findSourceStatus("silo", "srv-silo").shouldBeRight().shouldNotBeNull()
            restoredStatus.accessMode shouldBe CanonicalAccessMode.FULL

            // 4. Removed outcome (e.g. Seerr DELETE /request/{id}) prunes row from cache and returns CANCELLED snapshot
            provider.decisionHandler = { CanonicalRequestDecisionOutcome.Removed.right() }
            val removed = triageService.applyDecision(admin, "req-1", CanonicalRequestDecisionKind.CANCEL).shouldBeRight()
            removed.requestStatus shouldBe CanonicalRequestStatus.CANCELLED
            removed.availableDecisions shouldBe emptySet()
            repo.findById("req-1").shouldBeRight() shouldBe null
            invalidations shouldBe 2

            // 5. Non-admin gets Forbidden
            triageService.applyDecision(viewer, "req-1", CanonicalRequestDecisionKind.DECLINE).shouldBeLeft()
        }

        test("disconnected sources expose zero decisions, search matches entity-hydrated titles, and COUNTS_ONLY skips page fetches") {
            val (mediaGraph, userRepo, accountRepo) = buildBaseMocks()
            val serverRepo = mockk<MediaServerRepository>()
            coEvery { serverRepo.resolveOptionalServerId(any()) } returns null.right()
            val repo =
                InMemoryMediaRequestRepository(
                    entityMeta =
                        mapOf(
                            77L to
                                MediaRequestEntityMetadata(
                                    entityId = 77L,
                                    title = "Interstellar",
                                    year = 2014,
                                    liveServerId = "srv-plex",
                                    liveRatingKey = "rk-77",
                                    isAvailable = true,
                                ),
                        ),
                )

            // 1. Disconnected source has a stale status row with FULL/APPROVE, but is absent from registry
            repo.upsertSourceStatus(
                MediaRequestSourceStatusRecord(
                    sourceType = "silo",
                    sourceInstanceId = "srv-disconnected",
                    accessMode = CanonicalAccessMode.FULL,
                    effectiveDecisions = setOf(CanonicalRequestDecisionKind.APPROVE, CanonicalRequestDecisionKind.DECLINE),
                ),
            ).shouldBeRight()
            repo.upsertOne(
                MediaRequestCacheRecord(
                    id = "req-stale-silo",
                    sourceType = "silo",
                    sourceInstanceId = "srv-disconnected",
                    externalRequestId = "ext-stale",
                    requestStatus = CanonicalRequestStatus.PENDING,
                    mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                    mediaType = CanonicalRequestMediaType.MOVIE,
                    title = "Old Request",
                    requestedAtMs = 1_000L,
                    syncedAtMs = 2_000L,
                ),
            ).shouldBeRight()

            // 2. Seerr row with null cached title whose title comes from media_entities
            repo.upsertOne(
                MediaRequestCacheRecord(
                    id = "req-seerr-notitle",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr",
                    externalRequestId = "404",
                    requestStatus = CanonicalRequestStatus.PENDING,
                    mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                    mediaType = CanonicalRequestMediaType.MOVIE,
                    title = null,
                    mediaEntityId = 77L,
                    requestedAtMs = 3_000L,
                    syncedAtMs = 4_000L,
                ),
            ).shouldBeRight()

            val activeSeerrRegistry =
                FakeRequestSourceRegistry(
                    providers =
                        listOf(
                            FakeCanonicalRequestProvider(
                                source = CanonicalSourceRef("seerr", "int-seerr", "Seerr"),
                            ),
                        ),
                )
            val queryService =
                MediaRequestQueryService(
                    sourceRegistry = activeSeerrRegistry,
                    mediaRequestRepository = repo,
                    mediaServerRepository = serverRepo,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                )

            // Disconnected/unregistered sources are hidden from the active queue
            val allList = queryService.listRequests(admin, viewRaw = "all").shouldBeRight()
            allList.items.none { it.id == "req-stale-silo" } shouldBe true
            queryService.getRequestDetail(admin, "req-stale-silo").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

            // Searching by entity-hydrated title finds the blank-title active Seerr row
            val searched = queryService.listRequests(admin, viewRaw = "all", q = "interstellar").shouldBeRight()
            searched.items shouldHaveSize 1
            searched.items.single().id shouldBe "req-seerr-notitle"
            searched.items.single().title shouldBe "Interstellar"

            // 3. COUNTS_ONLY & UNAVAILABLE status skip fetchRequestsPage cleanly
            var pageFetchCalls = 0
            val countsOnlyProvider =
                object : CanonicalRequestProvider {
                    override val source =
                        CanonicalSourceRef(
                            providerType = "silo",
                            instanceId = "srv-counts",
                            displayName = "Counts Silo",
                            serverId = "srv-counts",
                        )
                    override val capabilities = CanonicalRequestCapabilities()

                    override suspend fun fetchStatus(): Either<MiruError, CanonicalRequestSourceStatus> =
                        CanonicalRequestSourceStatus(
                            enabled = true,
                            accessMode = CanonicalAccessMode.COUNTS_ONLY,
                            effectiveDecisions = emptySet(),
                            needsApproval = 3,
                            inProgress = 1,
                        ).right()

                    override suspend fun fetchRequestsPage(
                        cursor: String?,
                        pageSize: Int,
                    ): Either<MiruError, CanonicalPage<CanonicalMediaRequest>> {
                        pageFetchCalls += 1
                        error("fetchRequestsPage must not be called for COUNTS_ONLY")
                    }

                    override fun buildDeepLinkUrl(
                        externalRequestId: String?,
                        mediaType: CanonicalRequestMediaType?,
                        tmdbId: Long?,
                        forAdmin: Boolean,
                    ): String? = null
                }

            val syncService =
                MediaRequestSyncService(
                    sourceRegistry = FakeRequestSourceRegistry(providers = listOf(countsOnlyProvider)),
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                )
            val summary = syncService.syncAll().shouldBeRight()
            pageFetchCalls shouldBe 0
            summary.sourcesSucceeded shouldBe 1
            summary.sourcesFailed shouldBe 0
            val countsStatus = repo.findSourceStatus("silo", "srv-counts").shouldBeRight().shouldNotBeNull()
            countsStatus.accessMode shouldBe CanonicalAccessMode.COUNTS_ONLY
            countsStatus.needsApprovalCount shouldBe 3
        }

        test("decision gating hides Cancel/Retry on in-flight requests and sync backfills missing Seerr titles once") {
            val (mediaGraph, userRepo, accountRepo) = buildBaseMocks()
            val serverRepo = mockk<MediaServerRepository>()
            coEvery { serverRepo.resolveOptionalServerId(any()) } returns null.right()
            val repo = InMemoryMediaRequestRepository()

            val siloProvider =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("silo", "srv-silo", "Silo", serverId = "srv-silo"),
                    pages =
                        mapOf(
                            null to
                                CanonicalPage(
                                    items =
                                        listOf(
                                            CanonicalMediaRequest(
                                                externalId = "silo-dl",
                                                status = CanonicalRequestStatus.DOWNLOADING,
                                                mediaStatus = CanonicalMediaAvailabilityStatus.PROCESSING,
                                                mediaType = CanonicalRequestMediaType.MOVIE,
                                                title = "Sunrise on the Reaping",
                                                year = 2026,
                                                externalIds = CanonicalExternalIds(tmdbId = 1300968L),
                                                targets = listOf(CanonicalRequestTarget(id = "t-1", status = "downloading")),
                                                requestedAtMs = 5_000L,
                                            ),
                                            CanonicalMediaRequest(
                                                externalId = "silo-approved-sent",
                                                status = CanonicalRequestStatus.APPROVED,
                                                mediaStatus = CanonicalMediaAvailabilityStatus.PROCESSING,
                                                mediaType = CanonicalRequestMediaType.MOVIE,
                                                title = "Sent Movie",
                                                year = 2025,
                                                targets = listOf(CanonicalRequestTarget(id = "t-2", status = "queued")),
                                                requestedAtMs = 4_000L,
                                            ),
                                            CanonicalMediaRequest(
                                                externalId = "silo-failed",
                                                status = CanonicalRequestStatus.FAILED,
                                                mediaStatus = CanonicalMediaAvailabilityStatus.UNKNOWN,
                                                mediaType = CanonicalRequestMediaType.MOVIE,
                                                title = "Failed Movie",
                                                requestedAtMs = 3_000L,
                                            ),
                                        ),
                                ).right(),
                        ),
                )

            var titleLookupCalls = 0
            val seerrProvider =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("seerr", "int-seerr", "Seerr"),
                    pages =
                        mapOf(
                            null to
                                CanonicalPage(
                                    items =
                                        listOf(
                                            // Shares tmdbId 1300968 with Silo -> resolved from cross-source cache (0 lookups)
                                            CanonicalMediaRequest(
                                                externalId = "60",
                                                status = CanonicalRequestStatus.APPROVED,
                                                mediaStatus = CanonicalMediaAvailabilityStatus.PROCESSING,
                                                mediaType = CanonicalRequestMediaType.MOVIE,
                                                title = null,
                                                year = null,
                                                externalIds = CanonicalExternalIds(tmdbId = 1300968L),
                                                requestedAtMs = 6_000L,
                                            ),
                                            // Unique tmdbId 1170608 not in library or Silo -> resolved via fetchMediaTitleInfo
                                            CanonicalMediaRequest(
                                                externalId = "4",
                                                status = CanonicalRequestStatus.APPROVED,
                                                mediaStatus = CanonicalMediaAvailabilityStatus.PROCESSING,
                                                mediaType = CanonicalRequestMediaType.MOVIE,
                                                title = null,
                                                year = null,
                                                externalIds = CanonicalExternalIds(tmdbId = 1170608L),
                                                requestedAtMs = 2_000L,
                                            ),
                                        ),
                                ).right(),
                        ),
                    titleLookupHandler = { _, tmdbId ->
                        titleLookupCalls += 1
                        when (tmdbId) {
                            1170608L -> CanonicalMediaTitleInfo(title = "The Odyssey", year = 2026, posterPath = "/odyssey.jpg").right()
                            1300968L ->
                                CanonicalMediaTitleInfo(
                                    title = "Sunrise on the Reaping",
                                    year = 2026,
                                    posterPath = "/sunrise.jpg",
                                ).right()
                            else -> null.right()
                        }
                    },
                )

            val registry = FakeRequestSourceRegistry(providers = listOf(siloProvider, seerrProvider))
            val syncService =
                MediaRequestSyncService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                )
            syncService.syncAll().shouldBeRight()
            // Both un-added TMDB IDs lacked posters, so each gets enriched once (1300968 still reuses Silo title)
            titleLookupCalls shouldBe 2

            // Second sync reuses persisted titles and posterPaths with zero additional lookups
            syncService.syncAll().shouldBeRight()
            titleLookupCalls shouldBe 2

            val queryService =
                MediaRequestQueryService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaServerRepository = serverRepo,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                )
            val all = queryService.listRequests(admin, viewRaw = "all").shouldBeRight()
            val byExt = all.items.associateBy { it.externalRequestId }

            byExt.getValue("60").title shouldBe "Sunrise on the Reaping"
            byExt.getValue("60").year shouldBe 2026
            byExt.getValue("60").availableDecisions shouldContainExactlyInAnyOrder listOf(CanonicalRequestDecisionKind.CANCEL)

            byExt.getValue("4").title shouldBe "The Odyssey"
            byExt.getValue("4").year shouldBe 2026
            byExt.getValue("4").availableDecisions shouldContainExactlyInAnyOrder listOf(CanonicalRequestDecisionKind.CANCEL)

            byExt.getValue("silo-dl").availableDecisions shouldBe emptySet()
            byExt.getValue("silo-approved-sent").availableDecisions shouldBe emptySet()
            byExt.getValue("silo-failed").availableDecisions shouldContainExactlyInAnyOrder
                listOf(CanonicalRequestDecisionKind.RETRY, CanonicalRequestDecisionKind.CANCEL)
        }

        test("MediaRequestConfigService persists per-source settings and enforces them across sync, query, and triage") {
            val repo = InMemoryMediaRequestRepository()
            val mediaGraph =
                mockk<MediaGraphReadRepository> {
                    coEvery { resolveMediaEntityIdsByExternalGuids(any(), any()) } returns emptyMap<String, Long>().right()
                    coEvery { resolveMediaEntityIdsByRatingKeys(any(), any()) } returns emptyMap<String, Long>().right()
                }
            val userRepo =
                mockk<UserRepository> {
                    coEvery { findAll() } returns emptyList<UserRecord>().right()
                }
            val accountRepo =
                mockk<AuthAccountRepository> {
                    coEvery { findAllMediaUserLinks() } returns emptyMap<String, String>().right()
                    coEvery { findAll() } returns emptyList<AuthAccountRecord>().right()
                    coEvery { findProfilesByIds(any()) } returns emptyMap<String, AuthAccountProfileRecord>().right()
                }
            val serverRepo =
                mockk<MediaServerRepository> {
                    coEvery { findAll() } returns emptyList<MediaServerRecord>().right()
                }

            val siloProvider =
                FakeCanonicalRequestProvider(
                    source =
                        CanonicalSourceRef(
                            providerType = "silo",
                            instanceId = "srv-silo-cfg",
                            displayName = "Home Silo",
                            serverId = "srv-silo-cfg",
                            externalBaseUrl = "https://silo.example.com",
                        ),
                    pages =
                        mapOf(
                            null to
                                CanonicalPage(
                                    items =
                                        listOf(
                                            CanonicalMediaRequest(
                                                externalId = "req-cfg-1",
                                                status = CanonicalRequestStatus.PENDING,
                                                mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                                                mediaType = CanonicalRequestMediaType.MOVIE,
                                                title = "Interstellar",
                                                year = 2014,
                                                externalIds = CanonicalExternalIds(tmdbId = 157336L),
                                                requestedAtMs = 10_000L,
                                            ),
                                        ),
                                ).right(),
                        ),
                    statusResult =
                        CanonicalRequestSourceStatus(
                            enabled = true,
                            accessMode = CanonicalAccessMode.FULL,
                            effectiveDecisions = CanonicalRequestDecisionKind.entries.toSet(),
                            needsApproval = 1,
                        ).right(),
                )
            val seerrProvider =
                FakeCanonicalRequestProvider(
                    source =
                        CanonicalSourceRef(
                            providerType = "seerr",
                            instanceId = "int-seerr-1",
                            displayName = "Seerr",
                            serverId = null,
                        ),
                )
            val registry = FakeRequestSourceRegistry(providers = listOf(siloProvider, seerrProvider))
            var invalidated = 0
            val configService =
                MediaRequestConfigService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    usesManagedRealtimeKeyProvider = { it == "srv-silo-cfg" },
                    onConfigChanged = { invalidated += 1 },
                    clock = { 50_000L },
                )
            val syncService =
                MediaRequestSyncService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                )
            val queryService =
                MediaRequestQueryService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaServerRepository = serverRepo,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                )
            val triageService =
                MediaRequestTriageService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    queryService = queryService,
                )

            // Initial sync succeeds and populates cached request
            syncService.syncAll().shouldBeRight()
            siloProvider.statusCalls shouldBe 1

            // listSourceConfigs returns only media-server sources (Silo), excluding standalone Seerr
            val initialConfig = configService.listSourceConfigs(admin).shouldBeRight()
            initialConfig.sources shouldHaveSize 1
            val siloCfg = initialConfig.sources.single()
            siloCfg.syncEnabled shouldBe true
            siloCfg.allowTriage shouldBe true
            siloCfg.showExternalUrlToViewers shouldBe false
            siloCfg.hasExternalUrl shouldBe true
            siloCfg.cachedRequestCount shouldBe 1L
            siloCfg.usesManagedRealtimeKey shouldBe true

            // Updating Seerr via media-server config endpoint is rejected with ValidationError
            configService
                .updateSourceConfig(
                    principal = admin,
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr-1",
                    syncEnabled = true,
                    showExternalUrlToViewers = false,
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            // allowTriage is deployment-controlled (env-only); updating showExternalUrlToViewers persists while allowTriage stays true
            val updatedCfg =
                configService
                    .updateSourceConfig(
                        principal = admin,
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo-cfg",
                        syncEnabled = true,
                        showExternalUrlToViewers = true,
                    ).shouldBeRight()
            updatedCfg.allowTriage shouldBe true
            updatedCfg.showExternalUrlToViewers shouldBe true
            updatedCfg.accessMode shouldBe CanonicalAccessMode.FULL
            updatedCfg.effectiveDecisions shouldBe CanonicalRequestDecisionKind.entries.toSet()
            invalidated shouldBe 1

            // Deployment-level MEDIA_REQUESTS_ALLOW_TRIAGE=false forces READ_ONLY across config, query, and triage
            val readOnlyConfigService =
                MediaRequestConfigService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    usesManagedRealtimeKeyProvider = { it == "srv-silo-cfg" },
                    allowTriageByConfig = false,
                    clock = { 50_000L },
                )
            val readOnlyQueryService =
                MediaRequestQueryService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaServerRepository = serverRepo,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    allowTriageByConfig = false,
                )
            val readOnlyTriageService =
                MediaRequestTriageService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    queryService = readOnlyQueryService,
                    allowTriageByConfig = false,
                )
            val envReadOnlyCfg = readOnlyConfigService.listSourceConfigs(admin).shouldBeRight().sources.single()
            envReadOnlyCfg.allowTriage shouldBe false
            envReadOnlyCfg.accessMode shouldBe CanonicalAccessMode.READ_ONLY
            envReadOnlyCfg.effectiveDecisions shouldBe emptySet()

            val listedReadOnly = readOnlyQueryService.listRequests(admin, viewRaw = "all").shouldBeRight()
            val siloSourceInfo = listedReadOnly.sources.first { it.sourceType == "silo" }
            siloSourceInfo.accessMode shouldBe CanonicalAccessMode.READ_ONLY
            siloSourceInfo.triageDisabledByAdmin shouldBe true
            siloSourceInfo.effectiveDecisions shouldBe emptySet()
            val reqId = listedReadOnly.items.single().id
            listedReadOnly.items.single().availableDecisions shouldBe emptySet()

            // Triage service blocks write with 409 Conflict when MEDIA_REQUESTS_ALLOW_TRIAGE=false
            readOnlyTriageService
                .applyDecision(admin, reqId, CanonicalRequestDecisionKind.APPROVE)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            // Pause sync -> MediaRequestSyncService skips Silo without calling upstream AND hides its items
            val pausedCfg =
                configService
                    .updateSourceConfig(
                        principal = admin,
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo-cfg",
                        syncEnabled = false,
                        showExternalUrlToViewers = true,
                    ).shouldBeRight()
            pausedCfg.syncEnabled shouldBe false
            pausedCfg.accessMode shouldBe CanonicalAccessMode.DISABLED

            val callsBeforePausedSync = siloProvider.statusCalls
            syncService.syncAll().shouldBeRight()
            siloProvider.statusCalls shouldBe callsBeforePausedSync
            queryService.listRequests(admin, viewRaw = "all").shouldBeRight().items shouldHaveSize 0
            queryService.getRequestDetail(admin, reqId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

            // Summary reflects locally paused media-server source in enabledSourceCount
            val pausedSummary = queryService.getSummary(admin).shouldBeRight()
            pausedSummary.configuredSourceCount shouldBe 2
            pausedSummary.enabledSourceCount shouldBe 1

            // Unpausing immediately restores FULL and marks baselineRequired = true for quiet resync
            val restoredCfg =
                configService
                    .updateSourceConfig(
                        principal = admin,
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo-cfg",
                        syncEnabled = true,
                        showExternalUrlToViewers = true,
                    ).shouldBeRight()
            restoredCfg.accessMode shouldBe CanonicalAccessMode.FULL
            restoredCfg.effectiveDecisions shouldBe CanonicalRequestDecisionKind.entries.toSet()
            repo.findSourceSettings("silo", "srv-silo-cfg").shouldBeRight()?.baselineRequired shouldBe true

            // Keep triageService exercised when enabled
            triageService.applyDecision(viewer, reqId, CanonicalRequestDecisionKind.APPROVE).shouldBeLeft()

            // Pausing and unpausing a genuinely READ_ONLY Silo source never falsely promotes it to FULL
            repo
                .upsertSourceStatus(
                    MediaRequestSourceStatusRecord(
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo-cfg",
                        serverId = "srv-silo-cfg",
                        requestsEnabled = true,
                        accessMode = CanonicalAccessMode.READ_ONLY,
                        effectiveDecisions = emptySet(),
                        needsApprovalCount = 1,
                        lastSyncedAtMs = 45_000L,
                    ),
                ).shouldBeRight()
            configService
                .updateSourceConfig(
                    principal = admin,
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-cfg",
                    syncEnabled = false,
                    showExternalUrlToViewers = false,
                ).shouldBeRight()
            syncService.syncAll().shouldBeRight()
            val unpausedRo =
                configService
                    .updateSourceConfig(
                        principal = admin,
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo-cfg",
                        syncEnabled = true,
                        showExternalUrlToViewers = false,
                    ).shouldBeRight()
            unpausedRo.accessMode shouldBe CanonicalAccessMode.READ_ONLY
            unpausedRo.effectiveDecisions shouldBe emptySet()
            repo.findSourceStatus("silo", "srv-silo-cfg").shouldBeRight()?.needsApprovalCount shouldBe 1

            // Pre-V81 upgraded disabled Seerr (no settings row, stale FULL status) renders DISABLED and blocks triage
            seerrProvider.isEnabled = false
            repo
                .upsertBatch(
                    listOf(
                        MediaRequestCacheRecord(
                            id = "seerr-legacy-1",
                            sourceType = "seerr",
                            sourceInstanceId = "int-seerr-1",
                            serverId = null,
                            externalRequestId = "900",
                            requestStatus = CanonicalRequestStatus.PENDING,
                            mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                            mediaType = CanonicalRequestMediaType.MOVIE,
                            title = "Legacy Disabled Seerr Movie",
                            tmdbId = 999111L,
                            requestedAtMs = 10_000L,
                            syncedAtMs = 10_000L,
                        ),
                    ),
                ).shouldBeRight()
            repo
                .upsertSourceStatus(
                    MediaRequestSourceStatusRecord(
                        sourceType = "seerr",
                        sourceInstanceId = "int-seerr-1",
                        serverId = null,
                        requestsEnabled = true,
                        accessMode = CanonicalAccessMode.FULL,
                        effectiveDecisions = CanonicalRequestDecisionKind.entries.toSet(),
                        lastSyncedAtMs = 10_000L,
                    ),
                ).shouldBeRight()
            val upgradedList = queryService.listRequests(admin, viewRaw = "all").shouldBeRight()
            // Disabled Seerr is hidden from active sources & queue and blocked from detail/triage
            upgradedList.sources.none { it.sourceType == "seerr" } shouldBe true
            upgradedList.items.none { it.id == "seerr-legacy-1" } shouldBe true
            queryService
                .getRequestDetail(admin, "seerr-legacy-1")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.NotFound>()
            triageService
                .applyDecision(admin, "seerr-legacy-1", CanonicalRequestDecisionKind.APPROVE)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            // Coalesced Silo + Seerr 4-state visibility matrix (pre-dedup filtering)
            seerrProvider.isEnabled = true
            repo
                .upsertOne(
                    MediaRequestCacheRecord(
                        id = "silo-coalesced-1",
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo-cfg",
                        serverId = "srv-silo-cfg",
                        externalRequestId = "silo-c-1",
                        requestStatus = CanonicalRequestStatus.PENDING,
                        mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                        mediaType = CanonicalRequestMediaType.MOVIE,
                        title = "Coalesced Film",
                        tmdbId = 999111L,
                        mirroredProviderHint = "seerr",
                        mirroredExternalId = "900",
                        requestedAtMs = 20_000L,
                        syncedAtMs = 20_000L,
                    ),
                ).shouldBeRight()

            // 1. Both ON -> coalesced into Silo primary with Seerr mirror
            val bothOn = queryService.listRequests(admin, viewRaw = "all").shouldBeRight()
            val coalescedItem = bothOn.items.first { it.id == "silo-coalesced-1" }
            coalescedItem.mirroredSources shouldHaveSize 1
            bothOn.items.none { it.id == "seerr-legacy-1" } shouldBe true

            // 2. Silo ON, Seerr OFF -> Silo standalone with zero phantom mirror
            seerrProvider.isEnabled = false
            val siloOnly = queryService.listRequests(admin, viewRaw = "all").shouldBeRight()
            siloOnly.items.first { it.id == "silo-coalesced-1" }.mirroredSources shouldHaveSize 0
            siloOnly.items.none { it.id == "seerr-legacy-1" } shouldBe true

            // 3. Silo OFF, Seerr ON -> Seerr standalone with zero phantom mirror
            seerrProvider.isEnabled = true
            configService
                .updateSourceConfig(
                    principal = admin,
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-cfg",
                    syncEnabled = false,
                    showExternalUrlToViewers = false,
                ).shouldBeRight()
            val seerrOnly = queryService.listRequests(admin, viewRaw = "all").shouldBeRight()
            seerrOnly.items.map { it.id } shouldBe listOf("seerr-legacy-1")
            seerrOnly.items.single().mirroredSources shouldHaveSize 0

            // 4. Both OFF -> empty queue and hasSources = false
            seerrProvider.isEnabled = false
            val bothOff = queryService.listRequests(admin, viewRaw = "all").shouldBeRight()
            bothOff.items shouldHaveSize 0
            queryService.getSummary(admin).shouldBeRight().hasSources shouldBe false
        }

        test("poster metadata backfills for titled and untitled items, persists across resyncs, and APPROVED+AVAILABLE maps to DONE") {
            val (mediaGraph, userRepo, accountRepo) = buildBaseMocks()
            val serverRepo = mockk<MediaServerRepository>()
            coEvery { serverRepo.resolveOptionalServerId(any()) } returns null.right()
            val repo = InMemoryMediaRequestRepository()

            val lookupIds = mutableListOf<Long>()
            val seerrProvider =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("seerr", "int-seerr", "Seerr"),
                    pages =
                        mapOf(
                            null to
                                CanonicalPage(
                                    items =
                                        listOf(
                                            CanonicalMediaRequest(
                                                externalId = "201",
                                                status = CanonicalRequestStatus.APPROVED,
                                                mediaStatus = CanonicalMediaAvailabilityStatus.PROCESSING,
                                                mediaType = CanonicalRequestMediaType.MOVIE,
                                                title = null,
                                                year = null,
                                                externalIds = CanonicalExternalIds(tmdbId = 1170608L),
                                                requestedAtMs = 5_000L,
                                            ),
                                            CanonicalMediaRequest(
                                                externalId = "202",
                                                status = CanonicalRequestStatus.APPROVED,
                                                mediaStatus = CanonicalMediaAvailabilityStatus.PROCESSING,
                                                mediaType = CanonicalRequestMediaType.MOVIE,
                                                title = "Already Titled",
                                                year = 2025,
                                                externalIds = CanonicalExternalIds(tmdbId = 123456L),
                                                requestedAtMs = 4_000L,
                                            ),
                                        ),
                                ).right(),
                        ),
                    titleLookupHandler = { _, tmdbId ->
                        lookupIds += tmdbId
                        when (tmdbId) {
                            1170608L -> CanonicalMediaTitleInfo("The Odyssey", 2026, "/odyssey.jpg").right()
                            123456L -> CanonicalMediaTitleInfo("Already Titled", 2025, "/titled.png").right()
                            else -> null.right()
                        }
                    },
                )
            val siloMirrorProvider =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("silo", "srv-silo", "Home Silo", serverId = "srv-silo"),
                )
            val registry = FakeRequestSourceRegistry(providers = listOf(seerrProvider, siloMirrorProvider))
            val syncService =
                MediaRequestSyncService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                )

            syncService.syncAll().shouldBeRight()
            lookupIds shouldContainExactlyInAnyOrder listOf(1170608L, 123456L)

            // Second sync skips lookups because both title and posterPath are cached
            syncService.syncAll().shouldBeRight()
            lookupIds shouldHaveSize 2

            // Seed a legacy pre-fix cached row with APPROVED + AVAILABLE
            repo.upsertOne(
                MediaRequestCacheRecord(
                    id = "legacy-approved-avail",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr",
                    externalRequestId = "299",
                    requestStatus = CanonicalRequestStatus.APPROVED,
                    mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                    mediaType = CanonicalRequestMediaType.MOVIE,
                    title = "Legacy Available",
                    tmdbId = 777L,
                    detail = app.hononeko.miru.persistence.model.MediaRequestDetailPayload(posterPath = "/legacy.jpg"),
                    requestedAtMs = 6_000L,
                    syncedAtMs = 7_000L,
                ),
            ).shouldBeRight()

            val queryService =
                MediaRequestQueryService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaServerRepository = serverRepo,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                )

            val doneList = queryService.listRequests(admin, viewRaw = "done").shouldBeRight()
            doneList.items.map { it.id } shouldBe listOf("legacy-approved-avail")
            doneList.items.single().queueView shouldBe app.hononeko.miru.requests.CanonicalRequestQueueView.DONE
            doneList.items.single().availableDecisions shouldBe emptySet()

            val inProgressList = queryService.listRequests(admin, viewRaw = "in_progress").shouldBeRight()
            inProgressList.counts.done shouldBe 1
            inProgressList.counts.inProgress shouldBe 2
            val odyssey = inProgressList.items.first { it.externalRequestId == "201" }
            odyssey.title shouldBe "The Odyssey"
            odyssey.thumbUrl shouldBe
                app.hononeko.miru.domain.buildRequestPosterUrl(odyssey.id, "/odyssey.jpg")
            odyssey.liveServerId shouldBe null

            val titled = inProgressList.items.first { it.externalRequestId == "202" }
            titled.thumbUrl shouldBe
                app.hononeko.miru.domain.buildRequestPosterUrl(titled.id, "/titled.png")

            queryService.resolvePosterPath(admin, odyssey.id).shouldBeRight() shouldBe "/odyssey.jpg"
            queryService.resolvePosterPath(viewer, odyssey.id).shouldBeLeft()
            queryService
                .resolvePosterPath(admin, "   ")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            // Deduplicated mirrored partner fallback: Silo primary without poster inherits Seerr partner's posterPath
            repo.upsertBatch(
                listOf(
                    MediaRequestCacheRecord(
                        id = "silo-mirror-no-poster",
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo",
                        serverId = "srv-silo",
                        externalRequestId = "silo-777",
                        requestStatus = CanonicalRequestStatus.PENDING,
                        mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                        mediaType = CanonicalRequestMediaType.MOVIE,
                        title = "Legacy Available",
                        tmdbId = 777L,
                        mirroredProviderHint = "seerr",
                        mirroredExternalId = "299",
                        requestedAtMs = 6_000L,
                        syncedAtMs = 7_000L,
                    ),
                ),
            ).shouldBeRight()
            queryService.resolvePosterPath(admin, "silo-mirror-no-poster").shouldBeRight() shouldBe "/legacy.jpg"
        }

        test("metadata enrichment prioritizes untitled items, cools down 404 and null-poster lookups, and retries transient errors") {
            val (mediaGraph, userRepo, accountRepo) = buildBaseMocks()
            val repo = InMemoryMediaRequestRepository()
            var nowMs = 100_000L
            val cooldownMs = 6L * 60L * 60L * 1_000L

            val lookupLog = mutableListOf<Long>()
            val responses = mutableMapOf<Long, Either<MiruError, CanonicalMediaTitleInfo?>>()
            val seerrProvider =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("seerr", "int-seerr", "Seerr"),
                    pages =
                        mapOf(
                            null to
                                CanonicalPage(
                                    items =
                                        listOf(
                                            // Titled-but-posterless item appears FIRST in queue
                                            CanonicalMediaRequest(
                                                externalId = "r-titled-no-poster",
                                                status = CanonicalRequestStatus.APPROVED,
                                                mediaStatus = CanonicalMediaAvailabilityStatus.PROCESSING,
                                                mediaType = CanonicalRequestMediaType.MOVIE,
                                                title = "Already Titled No Poster",
                                                externalIds = CanonicalExternalIds(tmdbId = 10L),
                                                requestedAtMs = 5_000L,
                                            ),
                                            // Untitled item appears AFTER titled item, must still get priority
                                            CanonicalMediaRequest(
                                                externalId = "r-untitled",
                                                status = CanonicalRequestStatus.APPROVED,
                                                mediaStatus = CanonicalMediaAvailabilityStatus.PROCESSING,
                                                mediaType = CanonicalRequestMediaType.MOVIE,
                                                title = null,
                                                externalIds = CanonicalExternalIds(tmdbId = 20L),
                                                requestedAtMs = 4_000L,
                                            ),
                                        ),
                                ).right(),
                        ),
                    titleLookupHandler = { _, tmdbId ->
                        lookupLog += tmdbId
                        responses[tmdbId] ?: null.right()
                    },
                )
            val siloMirrorProvider =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("silo", "srv-silo", "Home Silo", serverId = "srv-silo"),
                )
            val registry = FakeRequestSourceRegistry(providers = listOf(seerrProvider, siloMirrorProvider))

            // 1. Tight budget of 1 selects untitled item (20) ahead of titled-but-posterless item (10)
            val prioritizedSync =
                MediaRequestSyncService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    clock = { nowMs },
                    maxTitleFallbackLookups = 1,
                    metadataCooldownMs = cooldownMs,
                )
            responses[20L] = MiruError.UpstreamUnavailable("seerr", "502 bad gateway").left()
            prioritizedSync.syncAll().shouldBeRight()
            lookupLog shouldBe listOf(20L)

            // 2. Transient UpstreamUnavailable is NOT cooled down -> retried on next sync!
            responses[20L] = CanonicalMediaTitleInfo("Recovered Title", 2026, "/recovered.jpg").right()
            prioritizedSync.syncAll().shouldBeRight()
            lookupLog shouldBe listOf(20L, 20L)
            repo.findByExternalKey("seerr", "int-seerr", "r-untitled").shouldBeRight()?.title shouldBe "Recovered Title"

            // 3. Item returning null posterPath enters cooldown; skipped within TTL and retried after TTL expires
            responses[10L] = CanonicalMediaTitleInfo("Already Titled No Poster", 2025, null).right()
            prioritizedSync.syncAll().shouldBeRight()
            lookupLog shouldBe listOf(20L, 20L, 10L)

            nowMs += cooldownMs - 1_000L
            prioritizedSync.syncAll().shouldBeRight()
            lookupLog shouldBe listOf(20L, 20L, 10L)

            nowMs += 2_000L
            responses[10L] = MiruError.NotFound("Seerr movie", "10").left()
            prioritizedSync.syncAll().shouldBeRight()
            lookupLog shouldBe listOf(20L, 20L, 10L, 10L)

            // 4. 404 NotFound also enters cooldown and is skipped until TTL passes again
            nowMs += 10_000L
            prioritizedSync.syncAll().shouldBeRight()
            lookupLog shouldBe listOf(20L, 20L, 10L, 10L)
        }

        test("baseline sync suppresses notifications and webhooks, and subsequent new requests fan out to active admins only") {
            val (mediaGraph, userRepo, _) = buildBaseMocks()
            val accountRepo = mockk<AuthAccountRepository>()
            coEvery { accountRepo.findAll() } returns notificationTestAccounts().right()
            coEvery { accountRepo.findAllMediaUserLinks() } returns emptyMap<String, String>().right()

            val repo = InMemoryMediaRequestRepository()
            val notifications = mutableListOf<UserNotification>()
            val webhooks = RecordingWebhookEmitter()
            val pageItems = mutableListOf(canonicalReq("r-historical", title = "Old Historical Movie", requestedAtMs = 1_000L))
            val seerr =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("seerr", "int-seerr", "Main Seerr"),
                    pages = mapOf(null to CanonicalPage(items = pageItems).right()),
                )
            var nowMs = 10_000L
            val svc =
                MediaRequestSyncService(
                    sourceRegistry = FakeRequestSourceRegistry(providers = listOf(seerr)),
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    clock = { nowMs },
                    userNotificationEmitter = UserNotificationEmitter { notifications += it },
                    webhookEmitter = webhooks,
                )

            // 1. Baseline sync (lastSyncedAtMs == null) and subsequent re-sync emit nothing
            svc.syncAll().shouldBeRight()
            nowMs = 20_000L
            svc.syncAll().shouldBeRight()
            notifications shouldHaveSize 0
            webhooks.events shouldHaveSize 0

            // 2. New pending 4K + auto-approved + declined/cancelled requests
            pageItems += listOf(
                canonicalReq(
                    externalId = "r-new-pending",
                    status = CanonicalRequestStatus.PENDING,
                    is4k = true,
                    title = "Dune: Part Two",
                    year = 2024,
                    requester = CanonicalActorRef(displayName = "Alice"),
                    requestedAtMs = 25_000L,
                ),
                canonicalReq(
                    externalId = "r-new-approved",
                    status = CanonicalRequestStatus.APPROVED,
                    mediaStatus = CanonicalMediaAvailabilityStatus.PROCESSING,
                    mediaType = CanonicalRequestMediaType.TV,
                    title = null,
                    seasons = listOf(1, 2),
                    requestedAtMs = 26_000L,
                ),
                canonicalReq("r-new-declined", CanonicalRequestStatus.DECLINED, title = "Skipped Declined", requestedAtMs = 27_000L),
                canonicalReq("r-new-cancelled", CanonicalRequestStatus.CANCELLED, title = "Skipped Cancelled", requestedAtMs = 28_000L),
            )
            nowMs = 30_000L
            svc.syncAll().shouldBeRight()

            webhooks.events shouldHaveSize 2
            val mediaWebhooks = webhooks.events.map { it as WebhookEvent.MediaRequestCreated }
            val pendingWebhook = mediaWebhooks.single { it.externalRequestId == "r-new-pending" }
            pendingWebhook.title shouldBe "Dune: Part Two"
            pendingWebhook.year shouldBe 2024
            pendingWebhook.is4k shouldBe true
            pendingWebhook.needsApproval shouldBe true
            pendingWebhook.requesterName shouldBe "Alice"
            pendingWebhook.sourceDisplayName shouldBe "Main Seerr"
            pendingWebhook.serverId shouldBe null

            val approvedWebhook = mediaWebhooks.single { it.externalRequestId == "r-new-approved" }
            approvedWebhook.title shouldBe "TV Show Request #r-new-approved"
            approvedWebhook.seasons shouldBe listOf(1, 2)
            approvedWebhook.needsApproval shouldBe false
            approvedWebhook.requesterName shouldBe "Unknown requester"

            notifications shouldHaveSize 4
            notifications.map { it.targetAccountId }.toSet() shouldBe setOf("admin-1", "admin-2")
            val pendingNotif = notifications.first { it.targetAccountId == "admin-1" && it.title.startsWith("New request:") }
            pendingNotif.kind shouldBe UserNotificationKind.MEDIA_REQUEST_RECEIVED
            pendingNotif.severity shouldBe UserNotificationSeverity.INFO
            pendingNotif.title shouldBe "New request: Dune: Part Two (2024) · 4K"
            pendingNotif.detail shouldBe "Requested by Alice · Main Seerr · Needs approval"
            pendingNotif.actionHref shouldBe "/requests?request=${pendingWebhook.requestId}"
            pendingNotif.actionLabel shouldBe "Review"
            pendingNotif.dedupeKey shouldBe "media-request:${pendingWebhook.requestId}"
            pendingNotif.channels shouldBe NotificationChannel.IN_APP_AND_PUSH

            val approvedNotif = notifications.first { it.targetAccountId == "admin-1" && it.title.startsWith("Media requested:") }
            approvedNotif.actionLabel shouldBe "View"
            approvedNotif.detail shouldBe "Requested by Unknown requester · Main Seerr"
        }

        test("deduplicates mirrored Silo and Seerr requests across same-sync and staggered syncs") {
            val (mediaGraph, userRepo, accountRepo) = buildBaseMocks()
            coEvery { accountRepo.findAll() } returns listOf(notificationTestAccounts().first()).right()

            val repo = InMemoryMediaRequestRepository()
            val notifications = mutableListOf<UserNotification>()
            val webhooks = RecordingWebhookEmitter()
            val siloItems = mutableListOf<CanonicalMediaRequest>()
            val seerrItems = mutableListOf<CanonicalMediaRequest>()
            val silo =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("silo", "srv-silo", "Home Silo", serverId = "srv-silo"),
                    pages = mapOf(null to CanonicalPage(items = siloItems).right()),
                )
            val seerr =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("seerr", "int-seerr", "Main Seerr"),
                    pages = mapOf(null to CanonicalPage(items = seerrItems).right()),
                )
            var nowMs = 1_000L
            val svc =
                MediaRequestSyncService(
                    sourceRegistry = FakeRequestSourceRegistry(providers = listOf(silo, seerr)),
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    clock = { nowMs },
                    userNotificationEmitter = UserNotificationEmitter { notifications += it },
                    webhookEmitter = webhooks,
                )

            svc.syncAll().shouldBeRight()
            // 1. Same-sync mirrored pair -> ONE notification & ONE webhook with Silo serverId
            val arrivalMirror = listOf(CanonicalMirrorRef(providerHint = "seerr", externalId = "10"))
            siloItems += canonicalReq("silo-10", title = "Arrival", tmdbId = 329865L, mirrorRefs = arrivalMirror, requestedAtMs = 2_000L)
            seerrItems += canonicalReq("10", title = "Arrival", tmdbId = 329865L, requestedAtMs = 2_000L)
            nowMs = 2_000L
            svc.syncAll().shouldBeRight()
            notifications shouldHaveSize 1
            webhooks.events shouldHaveSize 1
            (webhooks.events.single() as WebhookEvent.MediaRequestCreated).serverId shouldBe "srv-silo"

            // 2. Staggered sync: Silo arrives first, Seerr arrives next -> still ONE total
            val brMirror = listOf(CanonicalMirrorRef(providerHint = "seerr", externalId = "20"))
            siloItems += canonicalReq("silo-20", title = "Blade Runner", tmdbId = 335984L, mirrorRefs = brMirror, requestedAtMs = 3_000L)
            nowMs = 3_000L
            svc.syncAll().shouldBeRight()
            seerrItems += canonicalReq("20", title = "Blade Runner", tmdbId = 335984L, requestedAtMs = 3_000L)
            nowMs = 4_000L
            svc.syncAll().shouldBeRight()
            notifications shouldHaveSize 2
            webhooks.events shouldHaveSize 2

            // 3. Reverse staggered sync: Seerr arrives first, Silo mirror arrives next -> still ONE total
            seerrItems += canonicalReq("30", title = "Interstellar", tmdbId = 157336L, requestedAtMs = 5_000L)
            nowMs = 5_000L
            svc.syncAll().shouldBeRight()
            val intMirror = listOf(CanonicalMirrorRef(providerHint = "seerr", externalId = "30"))
            siloItems += canonicalReq("silo-30", title = "Interstellar", tmdbId = 157336L, mirrorRefs = intMirror, requestedAtMs = 5_000L)
            nowMs = 6_000L
            svc.syncAll().shouldBeRight()
            notifications shouldHaveSize 3
            webhooks.events shouldHaveSize 3
        }

        test("coalesces bursts of more than 3 new requests into one summary notification while isolating emitter errors") {
            val (mediaGraph, userRepo, accountRepo) = buildBaseMocks()
            coEvery { accountRepo.findAll() } returns listOf(notificationTestAccounts().first()).right()

            val repo = InMemoryMediaRequestRepository()
            val notifications = mutableListOf<UserNotification>()
            val webhooks = RecordingWebhookEmitter()
            val items = mutableListOf<CanonicalMediaRequest>()
            val seerr =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("seerr", "int-seerr", "Seerr"),
                    pages = mapOf(null to CanonicalPage(items = items).right()),
                )
            val svc =
                MediaRequestSyncService(
                    sourceRegistry = FakeRequestSourceRegistry(providers = listOf(seerr)),
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    userNotificationEmitter = UserNotificationEmitter { notifications += it },
                    webhookEmitter = webhooks,
                )
            svc.syncAll().shouldBeRight()

            for (i in 1..5) {
                val status = if (i <= 2) CanonicalRequestStatus.PENDING else CanonicalRequestStatus.APPROVED
                items += canonicalReq("bulk-$i", status = status, title = "Movie $i", requestedAtMs = 1_000L + i)
            }
            svc.syncAll().shouldBeRight()
            webhooks.events shouldHaveSize 5
            notifications shouldHaveSize 5
            val pendingNotifs =
                notifications.filter { it.topic == app.hononeko.miru.notification.NotificationTopic.MEDIA_REQUESTS_PENDING }
            val autoNotifs =
                notifications.filter { it.topic == app.hononeko.miru.notification.NotificationTopic.MEDIA_REQUESTS_AUTO_APPROVED }
            pendingNotifs shouldHaveSize 2
            autoNotifs shouldHaveSize 3
            pendingNotifs.all { it.inlineScope == "requests:queue" && it.actionLabel == "Review" } shouldBe true
            autoNotifs.all { it.inlineScope == "requests:queue" && it.actionLabel == "View" } shouldBe true

            // Separate bursts (>3 pending + >3 auto-approved) coalesce independently with distinct dedupeKey prefixes
            notifications.clear()
            for (i in 1..4) {
                items +=
                    canonicalReq("p-burst-$i", status = CanonicalRequestStatus.PENDING, title = "Pending $i", requestedAtMs = 1_500L + i)
                items +=
                    canonicalReq("a-burst-$i", status = CanonicalRequestStatus.APPROVED, title = "Auto $i", requestedAtMs = 1_600L + i)
            }
            svc.syncAll().shouldBeRight()
            notifications shouldHaveSize 2
            val pendingBurst =
                notifications.single { it.topic == app.hononeko.miru.notification.NotificationTopic.MEDIA_REQUESTS_PENDING }
            val autoBurst =
                notifications.single { it.topic == app.hononeko.miru.notification.NotificationTopic.MEDIA_REQUESTS_AUTO_APPROVED }
            pendingBurst.title shouldBe "4 new media requests awaiting approval"
            pendingBurst.inlineScope shouldBe "requests:queue"
            pendingBurst.dedupeKey.orEmpty().startsWith("media-request-pending:batch:") shouldBe true
            autoBurst.title shouldBe "4 new media requests"
            autoBurst.inlineScope shouldBe "requests:queue"
            autoBurst.dedupeKey.orEmpty().startsWith("media-request-auto:batch:") shouldBe true

            // Throwing emitters must never fail syncAll()
            val throwingSvc =
                MediaRequestSyncService(
                    sourceRegistry = FakeRequestSourceRegistry(providers = listOf(seerr)),
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    userNotificationEmitter = UserNotificationEmitter { error("sse down") },
                    webhookEmitter = WebhookEmitter { error("webhook down") },
                )
            items += canonicalReq("bulk-6", title = "Movie 6", requestedAtMs = 2_000L)
            throwingSvc.syncAll().shouldBeRight()
        }

        test("treats COUNTS_ONLY to FULL transition as baseline and matches requester display-name precedence") {
            val (mediaGraph, _, _) = buildBaseMocks()
            val userRepo = mockk<UserRepository>()
            val accountRepo = mockk<AuthAccountRepository>()
            val mediaUser =
                UserRecord(
                    id = "u-1",
                    serverId = "srv-silo",
                    externalUserId = "ext-u-1",
                    username = "raw_media_user",
                    displayName = "Shown Media Name",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            val linkedAccount =
                AuthAccountRecord(
                    id = "admin-1",
                    username = "acct_username",
                    usernameNormalized = "acct_username",
                    passwordHash = "h",
                    role = "ADMIN",
                    displayName = null,
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            coEvery { userRepo.findAll() } returns listOf(mediaUser).right()
            coEvery { accountRepo.findAll() } returns listOf(linkedAccount).right()
            coEvery { accountRepo.findAllMediaUserLinks() } returns mapOf("u-1" to "admin-1").right()

            val repo = InMemoryMediaRequestRepository()
            repo
                .upsertSourceStatus(
                    MediaRequestSourceStatusRecord(
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo",
                        serverId = "srv-silo",
                        requestsEnabled = true,
                        accessMode = CanonicalAccessMode.COUNTS_ONLY,
                        lastSyncedAtMs = 5_000L,
                    ),
                ).shouldBeRight()
            val notifications = mutableListOf<UserNotification>()
            val webhooks = RecordingWebhookEmitter()
            val items =
                mutableListOf(
                    canonicalReq("hist-1", title = "Preexisting From Counts Only", requestedAtMs = 1_000L),
                )
            val silo =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("silo", "srv-silo", "Home Silo", serverId = "srv-silo"),
                    pages = mapOf(null to CanonicalPage(items = items).right()),
                )
            val svc =
                MediaRequestSyncService(
                    sourceRegistry = FakeRequestSourceRegistry(providers = listOf(silo)),
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    userNotificationEmitter = UserNotificationEmitter { notifications += it },
                    webhookEmitter = webhooks,
                )

            // Transition COUNTS_ONLY -> FULL establishes baseline with zero notifications/webhooks
            svc.syncAll().shouldBeRight()
            notifications shouldHaveSize 0
            webhooks.events shouldHaveSize 0

            // Next new request notifies and prefers user.shownName over account.username when account.displayName is null
            items +=
                canonicalReq(
                    externalId = "new-after-full",
                    title = null,
                    tmdbId = 550L,
                    requester = CanonicalActorRef(externalUserId = "ext-u-1"),
                    requestedAtMs = 10_000L,
                )
            svc.syncAll().shouldBeRight()
            webhooks.events shouldHaveSize 1
            val ev = webhooks.events.single() as WebhookEvent.MediaRequestCreated
            ev.title shouldBe "Movie #550"
            ev.requesterName shouldBe "Shown Media Name"
            notifications shouldHaveSize 1
            notifications.single().title shouldBe "New request: Movie #550"
            notifications.single().detail shouldBe "Requested by Shown Media Name · Home Silo · Needs approval"
        }

        test("archived/offline entity with stale thumbPath still triggers Seerr posterPath fetch") {
            val (mediaGraph, userRepo, accountRepo) = buildBaseMocks()
            val serverRepo = mockk<MediaServerRepository>()
            coEvery { serverRepo.resolveOptionalServerId(any()) } returns null.right()
            coEvery { mediaGraph.resolveMediaEntityIdsByExternalGuids("movie", any()) } returns
                mapOf("tmdb://990099" to 909L).right()

            val repo =
                InMemoryMediaRequestRepository(
                    entityMeta =
                        mapOf(
                            909L to
                                MediaRequestEntityMetadata(
                                    entityId = 909L,
                                    title = "Archived Movie",
                                    year = 2023,
                                    liveServerId = null,
                                    liveRatingKey = null,
                                    thumbPath = "/library/metadata/99/thumb/1",
                                    isAvailable = false,
                                ),
                        ),
                )

            val lookedUp = mutableListOf<Long>()
            val seerrProvider =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("seerr", "int-seerr", "Seerr"),
                    pages =
                        mapOf(
                            null to
                                CanonicalPage(
                                    items =
                                        listOf(
                                            CanonicalMediaRequest(
                                                externalId = "arch-1",
                                                status = CanonicalRequestStatus.APPROVED,
                                                mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                                                mediaType = CanonicalRequestMediaType.MOVIE,
                                                title = "Archived Movie",
                                                year = 2023,
                                                externalIds = CanonicalExternalIds(tmdbId = 990099L),
                                                requestedAtMs = 5_000L,
                                            ),
                                        ),
                                ).right(),
                        ),
                    titleLookupHandler = { _, tmdbId ->
                        lookedUp += tmdbId
                        CanonicalMediaTitleInfo("Archived Movie", 2023, "/archived-poster.jpg").right()
                    },
                )
            val siloMirrorProvider =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("silo", "srv-silo", "Home Silo", serverId = "srv-silo"),
                )
            val registry = FakeRequestSourceRegistry(providers = listOf(seerrProvider, siloMirrorProvider))
            val syncService =
                MediaRequestSyncService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                )

            syncService.syncAll().shouldBeRight()
            lookedUp shouldBe listOf(990099L)

            val queryService =
                MediaRequestQueryService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaServerRepository = serverRepo,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                )
            val done = queryService.listRequests(admin, viewRaw = "done").shouldBeRight()
            val item = done.items.single()
            item.thumbUrl shouldBe app.hononeko.miru.domain.buildRequestPosterUrl(item.id, "/archived-poster.jpg")
        }

        test("triage decision preserves mirroredSources on the returned MediaRequestItem for deduplicated Silo and Seerr pairs") {
            val (mediaGraph, userRepo, accountRepo) = buildBaseMocks()
            val serverRepo = mockk<MediaServerRepository>()
            coEvery { serverRepo.findAll() } returns emptyList<MediaServerRecord>().right()
            coEvery { serverRepo.findByIdOrSlug(any()) } returns null.right()

            val repo = InMemoryMediaRequestRepository()
            val siloRecord =
                MediaRequestCacheRecord(
                    id = "req-silo-mirror-1",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo",
                    serverId = "srv-silo",
                    externalRequestId = "silo-uuid-1",
                    requestStatus = CanonicalRequestStatus.PENDING,
                    mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                    is4k = false,
                    mediaType = CanonicalRequestMediaType.MOVIE,
                    title = "Arrival",
                    year = 2016,
                    tmdbId = 329865L,
                    mirroredProviderHint = "seerr",
                    mirroredExternalId = "42",
                    requestedAtMs = 1_000L,
                    syncedAtMs = 1_000L,
                )
            val seerrRecord =
                MediaRequestCacheRecord(
                    id = "req-seerr-mirror-42",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr",
                    externalRequestId = "42",
                    requestStatus = CanonicalRequestStatus.PENDING,
                    mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                    is4k = false,
                    mediaType = CanonicalRequestMediaType.MOVIE,
                    title = "Arrival",
                    year = 2016,
                    tmdbId = 329865L,
                    requestedAtMs = 1_000L,
                    syncedAtMs = 1_000L,
                )
            repo.upsertBatch(listOf(siloRecord, seerrRecord)).shouldBeRight()

            val siloProvider =
                FakeCanonicalRequestProvider(
                    source =
                        CanonicalSourceRef(
                            providerType = "silo",
                            instanceId = "srv-silo",
                            displayName = "Home Silo",
                            serverId = "srv-silo",
                            externalBaseUrl = "https://silo.example.com",
                        ),
                    decisionHandler = {
                        CanonicalRequestDecisionOutcome
                            .Updated(
                                canonicalReq(
                                    externalId = "silo-uuid-1",
                                    status = CanonicalRequestStatus.APPROVED,
                                    mediaStatus = CanonicalMediaAvailabilityStatus.PROCESSING,
                                    title = "Arrival",
                                    year = 2016,
                                    tmdbId = 329865L,
                                    mirrorRefs = listOf(CanonicalMirrorRef(providerHint = "seerr", externalId = "42")),
                                ),
                            ).right()
                    },
                )
            val seerrProvider =
                FakeCanonicalRequestProvider(
                    source =
                        CanonicalSourceRef(
                            providerType = "seerr",
                            instanceId = "int-seerr",
                            displayName = "Main Seerr",
                            externalBaseUrl = "https://seerr.example.com",
                        ),
                )
            val registry = FakeRequestSourceRegistry(providers = listOf(siloProvider, seerrProvider))
            val queryService =
                MediaRequestQueryService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaServerRepository = serverRepo,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                )
            val triageService =
                MediaRequestTriageService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    queryService = queryService,
                )

            val updated =
                triageService
                    .applyDecision(admin, siloRecord.id, CanonicalRequestDecisionKind.APPROVE)
                    .shouldBeRight()
            updated.requestStatus shouldBe CanonicalRequestStatus.APPROVED
            updated.mirroredSources shouldHaveSize 1
            updated.mirroredSources.single().sourceType shouldBe "seerr"
            updated.mirroredSources.single().externalRequestId shouldBe "42"
        }

        test("notifies active admins on failed transitions with outcomeReason, burst coalescing, and re-sync idempotency") {
            val (mediaGraph, userRepo, _) = buildBaseMocks()
            val accountRepo = mockk<AuthAccountRepository>()
            coEvery { accountRepo.findAll() } returns notificationTestAccounts().right()
            coEvery { accountRepo.findAllMediaUserLinks() } returns emptyMap<String, String>().right()

            val repo = InMemoryMediaRequestRepository()
            val notifications = mutableListOf<UserNotification>()
            val webhooks = RecordingWebhookEmitter()
            val items =
                mutableListOf(
                    canonicalReq(
                        "f-preexisting-failed",
                        status = CanonicalRequestStatus.FAILED,
                        title = "Already Failed",
                        requestedAtMs = 1_000L,
                    ),
                    canonicalReq(
                        "f-will-fail",
                        status = CanonicalRequestStatus.APPROVED,
                        title = "Dune: Part Two",
                        year = 2024,
                        is4k = true,
                        requestedAtMs = 2_000L,
                    ),
                    canonicalReq("f-no-reason", status = CanonicalRequestStatus.QUEUED, title = "Blade Runner", requestedAtMs = 3_000L),
                    canonicalReq(
                        "f-retry-cycle",
                        status = CanonicalRequestStatus.DOWNLOADING,
                        title = "Andor",
                        mediaType = CanonicalRequestMediaType.TV,
                        seasons = listOf(2),
                        requestedAtMs = 4_000L,
                    ),
                )
            val seerr =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("seerr", "int-seerr", "Main Seerr"),
                    pages = mapOf(null to CanonicalPage(items = items).right()),
                )
            var nowMs = 10_000L
            val svc =
                MediaRequestSyncService(
                    sourceRegistry = FakeRequestSourceRegistry(providers = listOf(seerr)),
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    clock = { nowMs },
                    userNotificationEmitter = UserNotificationEmitter { notifications += it },
                    webhookEmitter = webhooks,
                )

            // 1. Baseline sync suppresses everything (including preexisting failed)
            svc.syncAll().shouldBeRight()
            notifications shouldHaveSize 0
            webhooks.events shouldHaveSize 0

            // 2. Existing requests transition to FAILED; preexisting failed stays silent
            items[1] = items[1].copy(status = CanonicalRequestStatus.FAILED, outcomeReason = "Indexer returned 500")
            items[2] = items[2].copy(status = CanonicalRequestStatus.FAILED, outcomeReason = "   ")
            nowMs = 20_000L
            svc.syncAll().shouldBeRight()

            webhooks.events shouldHaveSize 2
            val failedWebhooks = webhooks.events.map { it as WebhookEvent.MediaRequestFailed }
            val duneWebhook = failedWebhooks.single { it.externalRequestId == "f-will-fail" }
            duneWebhook.outcomeReason shouldBe "Indexer returned 500"
            duneWebhook.serverId shouldBe null
            val brWebhook = failedWebhooks.single { it.externalRequestId == "f-no-reason" }
            brWebhook.outcomeReason shouldBe null

            notifications shouldHaveSize 4
            notifications.map { it.targetAccountId }.toSet() shouldBe setOf("admin-1", "admin-2")
            val duneNotif = notifications.first { it.targetAccountId == "admin-1" && it.title.contains("Dune") }
            duneNotif.kind shouldBe UserNotificationKind.MEDIA_REQUEST_FAILED
            duneNotif.severity shouldBe UserNotificationSeverity.WARNING
            duneNotif.title shouldBe "Request failed: Dune: Part Two (2024) · 4K"
            duneNotif.detail shouldBe "Requested by Unknown requester · Main Seerr · Indexer returned 500"
            duneNotif.actionHref shouldBe "/requests?request=${duneWebhook.requestId}"
            duneNotif.actionLabel shouldBe "Review"
            duneNotif.dedupeKey shouldBe "media-request-failed:${duneWebhook.requestId}"
            duneNotif.channels shouldBe NotificationChannel.IN_APP_AND_PUSH

            val brNotif = notifications.first { it.targetAccountId == "admin-1" && it.title.contains("Blade Runner") }
            brNotif.detail shouldBe "Requested by Unknown requester · Main Seerr"

            // 3. Re-sync unchanged failed state emits nothing
            notifications.clear()
            webhooks.clear()
            nowMs = 30_000L
            svc.syncAll().shouldBeRight()
            notifications shouldHaveSize 0
            webhooks.events shouldHaveSize 0

            // 4. Burst of 4 brand-new failed requests coalesces admin warning notification and skips MEDIA_REQUEST_RECEIVED spam
            for (i in 1..4) {
                items +=
                    canonicalReq(
                        externalId = "f-burst-$i",
                        status = CanonicalRequestStatus.FAILED,
                        title = "Failed Movie $i",
                        outcomeReason = "Disk full",
                        requestedAtMs = 40_000L + i,
                    )
            }
            nowMs = 45_000L
            svc.syncAll().shouldBeRight()
            webhooks.events.filterIsInstance<WebhookEvent.MediaRequestCreated>() shouldHaveSize 4
            webhooks.events.filterIsInstance<WebhookEvent.MediaRequestFailed>() shouldHaveSize 4
            notifications.none { it.kind == UserNotificationKind.MEDIA_REQUEST_RECEIVED } shouldBe true
            val burstAdmin1 = notifications.single { it.targetAccountId == "admin-1" }
            burstAdmin1.kind shouldBe UserNotificationKind.MEDIA_REQUEST_FAILED
            burstAdmin1.severity shouldBe UserNotificationSeverity.WARNING
            burstAdmin1.title shouldBe "4 media requests failed"
            burstAdmin1.detail shouldBe "Failed Movie 4, Failed Movie 3, Failed Movie 2 and 1 more"
            burstAdmin1.actionHref shouldBe "/requests"
            burstAdmin1.actionLabel shouldBe "Review"

            // 5. Retry -> QUEUED -> FAILED transitions notify again; throwing emitters never fail syncAll
            notifications.clear()
            webhooks.clear()
            items[3] = items[3].copy(status = CanonicalRequestStatus.QUEUED)
            nowMs = 50_000L
            svc.syncAll().shouldBeRight()
            notifications shouldHaveSize 0
            items[3] = items[3].copy(status = CanonicalRequestStatus.FAILED, outcomeReason = "Second failure")
            nowMs = 55_000L
            svc.syncAll().shouldBeRight()
            webhooks.events.filterIsInstance<WebhookEvent.MediaRequestFailed>() shouldHaveSize 1
            notifications.filter { it.kind == UserNotificationKind.MEDIA_REQUEST_FAILED } shouldHaveSize 2

            // Throwing emitters on failed/available transitions must never abort syncAll()
            val throwingSvc =
                MediaRequestSyncService(
                    sourceRegistry = FakeRequestSourceRegistry(providers = listOf(seerr)),
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    userNotificationEmitter = UserNotificationEmitter { error("sse down") },
                    webhookEmitter = WebhookEmitter { error("webhook down") },
                )
            items += canonicalReq("f-throw", status = CanonicalRequestStatus.FAILED, title = "Boom", requestedAtMs = 60_000L)
            throwingSvc.syncAll().shouldBeRight()
        }

        test("delivers available notifications strictly to requester active non-unclaimed account with per-viewer coalescing") {
            val (mediaGraph, _, _) = buildBaseMocks()
            val userRepo = mockk<UserRepository>()
            val accountRepo = mockk<AuthAccountRepository>()
            val users =
                listOf(
                    UserRecord("u-alice", "srv-silo", "ext-alice", "alice", displayName = "Alice", createdAtMs = 1L, updatedAtMs = 1L),
                    UserRecord("u-bob", "srv-silo", "ext-bob", "bob", displayName = "Bob", createdAtMs = 1L, updatedAtMs = 1L),
                    UserRecord("u-admin", "srv-silo", "ext-admin", "admin1", displayName = "Admin One", createdAtMs = 1L, updatedAtMs = 1L),
                    UserRecord("u-disabled", "srv-silo", "ext-dis", "dis", displayName = "Disabled", createdAtMs = 1L, updatedAtMs = 1L),
                    UserRecord("u-unclaimed", "srv-silo", "ext-unc", "unc", displayName = "Unclaimed", createdAtMs = 1L, updatedAtMs = 1L),
                )
            val accounts =
                notificationTestAccounts() +
                    listOf(
                        AuthAccountRecord(
                            id = "user-2",
                            username = "bob",
                            usernameNormalized = "bob",
                            passwordHash = "h",
                            role = "USER",
                            displayName = "Bob",
                            createdAtMs = 1L,
                            updatedAtMs = 1L,
                        ),
                        AuthAccountRecord(
                            id = "user-disabled",
                            username = "dis",
                            usernameNormalized = "dis",
                            passwordHash = "h",
                            role = "USER",
                            disabled = true,
                            createdAtMs = 1L,
                            updatedAtMs = 1L,
                        ),
                        AuthAccountRecord(
                            id = "user-unclaimed",
                            username = "unc",
                            usernameNormalized = "unc",
                            passwordHash = "h",
                            role = "USER",
                            authProvider = "UNCLAIMED",
                            createdAtMs = 1L,
                            updatedAtMs = 1L,
                        ),
                    )
            coEvery { userRepo.findAll() } returns users.right()
            coEvery { accountRepo.findAll() } returns accounts.right()
            coEvery { accountRepo.findAllMediaUserLinks() } returns
                mapOf(
                    "u-alice" to "user-1",
                    "u-bob" to "user-2",
                    "u-admin" to "admin-1",
                    "u-disabled" to "user-disabled",
                    "u-unclaimed" to "user-unclaimed",
                ).right()

            val repo = InMemoryMediaRequestRepository()
            val notifications = mutableListOf<UserNotification>()
            val webhooks = RecordingWebhookEmitter()
            val items =
                mutableListOf(
                    canonicalReq(
                        "a-alice",
                        status = CanonicalRequestStatus.APPROVED,
                        mediaStatus = CanonicalMediaAvailabilityStatus.PROCESSING,
                        title = "Arrival",
                        year = 2016,
                        requester = CanonicalActorRef(externalUserId = "ext-alice"),
                    ),
                    canonicalReq(
                        "a-admin-self",
                        status = CanonicalRequestStatus.APPROVED,
                        mediaStatus = CanonicalMediaAvailabilityStatus.PROCESSING,
                        title = "Admin Pick",
                        requester = CanonicalActorRef(externalUserId = "ext-admin"),
                    ),
                    canonicalReq(
                        "a-disabled",
                        status = CanonicalRequestStatus.APPROVED,
                        title = "Disabled User Movie",
                        requester = CanonicalActorRef(externalUserId = "ext-dis"),
                    ),
                    canonicalReq(
                        "a-unclaimed",
                        status = CanonicalRequestStatus.APPROVED,
                        title = "Unclaimed User Movie",
                        requester = CanonicalActorRef(externalUserId = "ext-unc"),
                    ),
                    canonicalReq(
                        "a-unlinked",
                        status = CanonicalRequestStatus.APPROVED,
                        title = "Unlinked Movie",
                        requester = CanonicalActorRef(displayName = "External Guest"),
                    ),
                    canonicalReq(
                        "a-declined-avail",
                        status = CanonicalRequestStatus.DECLINED,
                        mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                        title = "Declined But Available",
                        requester = CanonicalActorRef(externalUserId = "ext-alice"),
                    ),
                    canonicalReq(
                        "a-cancelled-avail",
                        status = CanonicalRequestStatus.CANCELLED,
                        mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                        title = "Cancelled But Available",
                        requester = CanonicalActorRef(externalUserId = "ext-alice"),
                    ),
                    canonicalReq(
                        "a-failed-avail",
                        status = CanonicalRequestStatus.FAILED,
                        mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                        title = "Failed But Available",
                        requester = CanonicalActorRef(externalUserId = "ext-alice"),
                    ),
                )
            val silo =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("silo", "srv-silo", "Home Silo", serverId = "srv-silo"),
                    pages = mapOf(null to CanonicalPage(items = items).right()),
                )
            var nowMs = 1_000L
            val svc =
                MediaRequestSyncService(
                    sourceRegistry = FakeRequestSourceRegistry(providers = listOf(silo)),
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    clock = { nowMs },
                    userNotificationEmitter = UserNotificationEmitter { notifications += it },
                    webhookEmitter = webhooks,
                )

            // 1. Baseline sync suppresses all notifications
            svc.syncAll().shouldBeRight()
            notifications shouldHaveSize 0
            webhooks.events shouldHaveSize 0

            // 2. Alice's becomes AVAILABLE via mediaStatus while APPROVED; admin's/disabled/unclaimed/unlinked become COMPLETED
            items[0] = items[0].copy(mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE)
            items[1] = items[1].copy(status = CanonicalRequestStatus.COMPLETED)
            items[2] = items[2].copy(status = CanonicalRequestStatus.COMPLETED)
            items[3] = items[3].copy(status = CanonicalRequestStatus.COMPLETED)
            items[4] = items[4].copy(status = CanonicalRequestStatus.COMPLETED)
            nowMs = 2_000L
            svc.syncAll().shouldBeRight()

            webhooks.events.filterIsInstance<WebhookEvent.MediaRequestAvailable>() shouldHaveSize 5
            // ONLY Alice and Admin One receive their own notifications — never admin-2, disabled, unclaimed, or bob
            notifications shouldHaveSize 2
            val aliceWebhook =
                webhooks.events
                    .filterIsInstance<WebhookEvent.MediaRequestAvailable>()
                    .single { it.externalRequestId == "a-alice" }
            val aliceNotif = notifications.single { it.targetAccountId == "user-1" }
            aliceNotif.kind shouldBe UserNotificationKind.MEDIA_REQUEST_AVAILABLE
            aliceNotif.severity shouldBe UserNotificationSeverity.SUCCESS
            aliceNotif.title shouldBe "Now available: Arrival (2016)"
            aliceNotif.detail shouldBe "Ready to watch · Home Silo"
            aliceNotif.actionHref shouldBe "/profile"
            aliceNotif.actionLabel shouldBe "View"
            aliceNotif.dedupeKey shouldBe "media-request-available:${aliceWebhook.requestId}"
            aliceNotif.channels shouldBe NotificationChannel.IN_APP_AND_PUSH

            val adminSelfNotif = notifications.single { it.targetAccountId == "admin-1" }
            adminSelfNotif.title shouldBe "Now available: Admin Pick"
            adminSelfNotif.actionHref shouldBe "/profile"

            // 3. Re-sync where Alice's request moves APPROVED -> COMPLETED while already AVAILABLE does NOT re-notify
            notifications.clear()
            webhooks.clear()
            items[0] = items[0].copy(status = CanonicalRequestStatus.COMPLETED, mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE)
            nowMs = 3_000L
            svc.syncAll().shouldBeRight()
            notifications shouldHaveSize 0
            webhooks.events shouldHaveSize 0

            // 4. Per-viewer burst coalescing (>3 for Alice; 2 for Bob) and brand-new available skips admin toast
            for (i in 1..4) {
                items +=
                    canonicalReq(
                        externalId = "a-alice-burst-$i",
                        status = CanonicalRequestStatus.COMPLETED,
                        mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                        title = "Alice Ready $i",
                        requester = CanonicalActorRef(externalUserId = "ext-alice"),
                        requestedAtMs = 4_000L + i,
                    )
            }
            for (i in 1..2) {
                items +=
                    canonicalReq(
                        externalId = "a-bob-single-$i",
                        status = CanonicalRequestStatus.COMPLETED,
                        mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                        title = "Bob Ready $i",
                        requester = CanonicalActorRef(externalUserId = "ext-bob"),
                        requestedAtMs = 4_010L + i,
                    )
            }
            nowMs = 5_000L
            svc.syncAll().shouldBeRight()

            webhooks.events.filterIsInstance<WebhookEvent.MediaRequestCreated>() shouldHaveSize 6
            webhooks.events.filterIsInstance<WebhookEvent.MediaRequestAvailable>() shouldHaveSize 6
            notifications.none { it.kind == UserNotificationKind.MEDIA_REQUEST_RECEIVED } shouldBe true
            notifications.none { it.targetAccountId == "admin-1" || it.targetAccountId == "admin-2" } shouldBe true

            val aliceBurst = notifications.single { it.targetAccountId == "user-1" }
            aliceBurst.title shouldBe "4 requested titles are ready to watch"
            aliceBurst.detail shouldBe "Alice Ready 4, Alice Ready 3, Alice Ready 2 and 1 more"
            aliceBurst.actionHref shouldBe "/profile"
            aliceBurst.actionLabel shouldBe "View"

            val bobNotifs = notifications.filter { it.targetAccountId == "user-2" }
            bobNotifs shouldHaveSize 2
            bobNotifs.all { it.actionHref == "/profile" } shouldBe true
        }

        test("handles mirror deduplication and baseline suppression for failed and available transitions") {
            val (mediaGraph, _, _) = buildBaseMocks()
            val userRepo = mockk<UserRepository>()
            val accountRepo = mockk<AuthAccountRepository>()
            val users =
                listOf(
                    UserRecord("u-alice", "srv-silo", "ext-alice", "alice", displayName = "Alice", createdAtMs = 1L, updatedAtMs = 1L),
                )
            coEvery { userRepo.findAll() } returns users.right()
            coEvery { accountRepo.findAll() } returns notificationTestAccounts().right()
            coEvery { accountRepo.findAllMediaUserLinks() } returns mapOf("u-alice" to "user-1").right()

            val repo = InMemoryMediaRequestRepository()
            val notifications = mutableListOf<UserNotification>()
            val webhooks = RecordingWebhookEmitter()
            val siloItems = mutableListOf<CanonicalMediaRequest>()
            val seerrItems = mutableListOf<CanonicalMediaRequest>()
            val silo =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("silo", "srv-silo", "Home Silo", serverId = "srv-silo"),
                    pages = mapOf(null to CanonicalPage(items = siloItems).right()),
                )
            val seerr =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("seerr", "int-seerr", "Main Seerr"),
                    pages = mapOf(null to CanonicalPage(items = seerrItems).right()),
                )
            var nowMs = 1_000L
            val svc =
                MediaRequestSyncService(
                    sourceRegistry = FakeRequestSourceRegistry(providers = listOf(silo, seerr)),
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    clock = { nowMs },
                    userNotificationEmitter = UserNotificationEmitter { notifications += it },
                    webhookEmitter = webhooks,
                )

            // 1. Baseline sync establishes initial watermark for both sources
            svc.syncAll().shouldBeRight()

            // 2. Staggered mirror: Seerr fails first, Silo mirrors it later already FAILED -> only ONE failure notification & webhook
            seerrItems +=
                canonicalReq(
                    "50",
                    status = CanonicalRequestStatus.FAILED,
                    title = "Mirrored Fail",
                    tmdbId = 500L,
                    outcomeReason = "Usenet 404",
                )
            nowMs = 2_000L
            svc.syncAll().shouldBeRight()
            webhooks.events.filterIsInstance<WebhookEvent.MediaRequestFailed>() shouldHaveSize 1
            notifications.filter { it.kind == UserNotificationKind.MEDIA_REQUEST_FAILED } shouldHaveSize 2

            siloItems +=
                canonicalReq(
                    "silo-50",
                    status = CanonicalRequestStatus.FAILED,
                    title = "Mirrored Fail",
                    tmdbId = 500L,
                    mirrorRefs = listOf(CanonicalMirrorRef("seerr", "50")),
                )
            nowMs = 3_000L
            svc.syncAll().shouldBeRight()
            webhooks.events.filterIsInstance<WebhookEvent.MediaRequestFailed>() shouldHaveSize 1
            notifications.filter { it.kind == UserNotificationKind.MEDIA_REQUEST_FAILED } shouldHaveSize 2

            // 3. Same-sync mirror transitioning to FAILED inherits outcomeReason from partner, and AVAILABLE inherits miruAccountId
            siloItems +=
                canonicalReq(
                    "silo-60",
                    status = CanonicalRequestStatus.APPROVED,
                    title = "Partner Reason",
                    tmdbId = 600L,
                    mirrorRefs = listOf(CanonicalMirrorRef("seerr", "60")),
                )
            seerrItems +=
                canonicalReq(
                    "60",
                    status = CanonicalRequestStatus.APPROVED,
                    title = "Partner Reason",
                    tmdbId = 600L,
                    outcomeReason = "From Seerr partner",
                )
            siloItems +=
                canonicalReq(
                    "silo-70",
                    status = CanonicalRequestStatus.APPROVED,
                    title = "Partner Account",
                    tmdbId = 700L,
                    mirrorRefs = listOf(CanonicalMirrorRef("seerr", "70")),
                )
            seerrItems +=
                canonicalReq(
                    "70",
                    status = CanonicalRequestStatus.APPROVED,
                    title = "Partner Account",
                    tmdbId = 700L,
                    requester = CanonicalActorRef(plexId = "ext-alice"),
                )
            nowMs = 4_000L
            svc.syncAll().shouldBeRight()
            notifications.clear()
            webhooks.clear()

            siloItems[1] = siloItems[1].copy(status = CanonicalRequestStatus.FAILED)
            siloItems[2] =
                siloItems[2].copy(
                    status = CanonicalRequestStatus.COMPLETED,
                    mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                )
            nowMs = 5_000L
            svc.syncAll().shouldBeRight()

            val partnerFailWebhook = webhooks.events.filterIsInstance<WebhookEvent.MediaRequestFailed>().single()
            partnerFailWebhook.outcomeReason shouldBe "From Seerr partner"
            notifications
                .first { it.kind == UserNotificationKind.MEDIA_REQUEST_FAILED && it.targetAccountId == "admin-1" }
                .detail shouldBe "Requested by Unknown requester · Home Silo · From Seerr partner"

            val alicePartnerAvail = notifications.single { it.kind == UserNotificationKind.MEDIA_REQUEST_AVAILABLE }
            alicePartnerAvail.targetAccountId shouldBe "user-1"
            alicePartnerAvail.title shouldBe "Now available: Partner Account"

            // 4. COUNTS_ONLY -> FULL transition suppresses failed/available notifications even for preexisting cached rows
            repo
                .upsertSourceStatus(
                    MediaRequestSourceStatusRecord(
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo",
                        serverId = "srv-silo",
                        requestsEnabled = true,
                        accessMode = CanonicalAccessMode.COUNTS_ONLY,
                        lastSyncedAtMs = 5_000L,
                    ),
                ).shouldBeRight()
            notifications.clear()
            webhooks.clear()
            siloItems += canonicalReq("silo-80", status = CanonicalRequestStatus.FAILED, title = "Counts Only Fail", tmdbId = 800L)
            siloItems +=
                canonicalReq(
                    "silo-90",
                    status = CanonicalRequestStatus.COMPLETED,
                    mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                    title = "Counts Only Avail",
                    tmdbId = 900L,
                    requester = CanonicalActorRef(externalUserId = "ext-alice"),
                )
            nowMs = 6_000L
            svc.syncAll().shouldBeRight()
            notifications shouldHaveSize 0
            webhooks.events shouldHaveSize 0
        }

        test("baseline partner sync suppresses failed and available notifications for non-baseline mirrored request") {
            val (mediaGraph, userRepo, accountRepo) = buildBaseMocks()
            coEvery { accountRepo.findAll() } returns listOf(notificationTestAccounts().first()).right()
            val repo = InMemoryMediaRequestRepository()
            val notifications = mutableListOf<UserNotification>()
            val webhooks = RecordingWebhookEmitter()
            val siloItems = mutableListOf<CanonicalMediaRequest>()
            val seerrItems = mutableListOf<CanonicalMediaRequest>()
            val silo =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("silo", "srv-silo", "Home Silo", serverId = "srv-silo"),
                    pages = mapOf(null to CanonicalPage(items = siloItems).right()),
                )
            val seerr =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("seerr", "int-seerr", "Main Seerr"),
                    pages = mapOf(null to CanonicalPage(items = seerrItems).right()),
                )
            val svcSiloOnly =
                MediaRequestSyncService(
                    sourceRegistry = FakeRequestSourceRegistry(providers = listOf(silo)),
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    userNotificationEmitter = UserNotificationEmitter { notifications += it },
                    webhookEmitter = webhooks,
                )
            svcSiloOnly.syncAll().shouldBeRight()
            siloItems +=
                canonicalReq(
                    "silo-base-1",
                    status = CanonicalRequestStatus.APPROVED,
                    title = "Mirrored Baseline",
                    tmdbId = 1234L,
                    mirrorRefs = listOf(CanonicalMirrorRef("seerr", "99")),
                )
            svcSiloOnly.syncAll().shouldBeRight()
            notifications.clear()
            webhooks.clear()

            // First time Seerr runs (baseline), mirroring silo-base-1 which becomes FAILED on the same run
            siloItems[0] = siloItems[0].copy(status = CanonicalRequestStatus.FAILED)
            seerrItems += canonicalReq("99", status = CanonicalRequestStatus.FAILED, title = "Mirrored Baseline", tmdbId = 1234L)
            val svcBoth =
                MediaRequestSyncService(
                    sourceRegistry = FakeRequestSourceRegistry(providers = listOf(silo, seerr)),
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    userNotificationEmitter = UserNotificationEmitter { notifications += it },
                    webhookEmitter = webhooks,
                )
            svcBoth.syncAll().shouldBeRight()
            notifications shouldHaveSize 0
            webhooks.events shouldHaveSize 0
        }

        test("detects partner-first transitions symmetrically, preserves paused primary displayName, and enforces terminal guards") {
            val (mediaGraph, _, _) = buildBaseMocks()
            val userRepo = mockk<UserRepository>()
            val accountRepo = mockk<AuthAccountRepository>()
            val users =
                listOf(
                    UserRecord("u-alice", "srv-silo", "ext-alice", "alice", displayName = "Alice", createdAtMs = 1L, updatedAtMs = 1L),
                )
            coEvery { userRepo.findAll() } returns users.right()
            coEvery { accountRepo.findAll() } returns notificationTestAccounts().right()
            coEvery { accountRepo.findAllMediaUserLinks() } returns mapOf("u-alice" to "user-1").right()

            val repo = InMemoryMediaRequestRepository()
            val notifications = mutableListOf<UserNotification>()
            val webhooks = RecordingWebhookEmitter()
            val siloItems = mutableListOf<CanonicalMediaRequest>()
            val seerrItems = mutableListOf<CanonicalMediaRequest>()
            val silo =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("silo", "srv-silo", "Living Room Silo", serverId = "srv-silo"),
                    pages = mapOf(null to CanonicalPage(items = siloItems).right()),
                )
            val seerr =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("seerr", "int-seerr", "Main Seerr"),
                    pages = mapOf(null to CanonicalPage(items = seerrItems).right()),
                )
            var nowMs = 1_000L
            val svc =
                MediaRequestSyncService(
                    sourceRegistry = FakeRequestSourceRegistry(providers = listOf(silo, seerr)),
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    clock = { nowMs },
                    userNotificationEmitter = UserNotificationEmitter { notifications += it },
                    webhookEmitter = webhooks,
                )

            // 1. Baseline empty sync + initial mirrored APPROVED/PENDING pairs
            svc.syncAll().shouldBeRight()
            siloItems +=
                listOf(
                    canonicalReq(
                        "silo-avail",
                        status = CanonicalRequestStatus.APPROVED,
                        mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                        title = "Partner First Avail",
                        tmdbId = 2001L,
                        mirrorRefs = listOf(CanonicalMirrorRef("seerr", "10")),
                        requester = CanonicalActorRef(externalUserId = "ext-alice"),
                    ),
                    canonicalReq(
                        "silo-fail",
                        status = CanonicalRequestStatus.APPROVED,
                        title = "Partner First Fail",
                        tmdbId = 2002L,
                        mirrorRefs = listOf(CanonicalMirrorRef("seerr", "20")),
                    ),
                    canonicalReq(
                        "silo-declined",
                        status = CanonicalRequestStatus.DECLINED,
                        mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                        title = "Primary Declined",
                        tmdbId = 2003L,
                        mirrorRefs = listOf(CanonicalMirrorRef("seerr", "30")),
                        requester = CanonicalActorRef(externalUserId = "ext-alice"),
                    ),
                    canonicalReq(
                        "silo-failed-term",
                        status = CanonicalRequestStatus.FAILED,
                        mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                        title = "Primary Failed",
                        tmdbId = 2004L,
                        mirrorRefs = listOf(CanonicalMirrorRef("seerr", "40")),
                        requester = CanonicalActorRef(externalUserId = "ext-alice"),
                    ),
                )
            seerrItems +=
                listOf(
                    canonicalReq(
                        "10",
                        status = CanonicalRequestStatus.APPROVED,
                        mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                        title = "Partner First Avail",
                        tmdbId = 2001L,
                        requester = CanonicalActorRef(plexId = "ext-alice"),
                    ),
                    canonicalReq(
                        "20",
                        status = CanonicalRequestStatus.APPROVED,
                        title = "Partner First Fail",
                        tmdbId = 2002L,
                    ),
                    canonicalReq(
                        "30",
                        status = CanonicalRequestStatus.APPROVED,
                        mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                        title = "Primary Declined",
                        tmdbId = 2003L,
                        requester = CanonicalActorRef(plexId = "ext-alice"),
                    ),
                    canonicalReq(
                        "40",
                        status = CanonicalRequestStatus.APPROVED,
                        mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                        title = "Primary Failed",
                        tmdbId = 2004L,
                        requester = CanonicalActorRef(plexId = "ext-alice"),
                    ),
                )
            nowMs = 2_000L
            svc.syncAll().shouldBeRight()
            notifications.clear()
            webhooks.clear()

            // 2. Both sources active: Seerr (partner) transitions avail, failed, and terminal-guarded pairs first
            seerrItems[0] =
                seerrItems[0].copy(
                    status = CanonicalRequestStatus.COMPLETED,
                    mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                )
            seerrItems[1] =
                seerrItems[1].copy(
                    status = CanonicalRequestStatus.FAILED,
                    outcomeReason = "Partner indexer 503",
                )
            seerrItems[2] = seerrItems[2].copy(mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE)
            seerrItems[3] = seerrItems[3].copy(mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE)
            nowMs = 3_000L
            svc.syncAll().shouldBeRight()

            val availWebhook = webhooks.events.filterIsInstance<WebhookEvent.MediaRequestAvailable>().single()
            availWebhook.requestStatus shouldBe CanonicalRequestStatus.COMPLETED.wireValue
            availWebhook.sourceDisplayName shouldBe "Living Room Silo"
            val aliceAvail = notifications.single { it.kind == UserNotificationKind.MEDIA_REQUEST_AVAILABLE }
            aliceAvail.targetAccountId shouldBe "user-1"
            aliceAvail.detail shouldBe "Ready to watch · Living Room Silo"
            aliceAvail.actionHref shouldBe "/profile"

            val failWebhook = webhooks.events.filterIsInstance<WebhookEvent.MediaRequestFailed>().single()
            failWebhook.requestStatus shouldBe CanonicalRequestStatus.FAILED.wireValue
            failWebhook.outcomeReason shouldBe "Partner indexer 503"
            failWebhook.sourceDisplayName shouldBe "Living Room Silo"
            val adminFail =
                notifications.first { it.kind == UserNotificationKind.MEDIA_REQUEST_FAILED && it.targetAccountId == "admin-1" }
            adminFail.detail shouldBe "Requested by Unknown requester · Living Room Silo · Partner indexer 503"

            // Terminal guards: primary DECLINED / FAILED suppress partner AVAILABLE notifications
            notifications.filter { it.kind == UserNotificationKind.MEDIA_REQUEST_AVAILABLE } shouldHaveSize 1
            notifications.filter { it.kind == UserNotificationKind.MEDIA_REQUEST_FAILED } shouldHaveSize 2

            // 3. Silo catches up to COMPLETED/AVAILABLE and FAILED -> zero duplicate emissions
            notifications.clear()
            webhooks.clear()
            siloItems[0] =
                siloItems[0].copy(
                    status = CanonicalRequestStatus.COMPLETED,
                    mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                )
            siloItems[1] = siloItems[1].copy(status = CanonicalRequestStatus.FAILED)
            nowMs = 4_000L
            svc.syncAll().shouldBeRight()
            notifications shouldHaveSize 0
            webhooks.events shouldHaveSize 0
        }

        test("requesterId filter resolves linked media users and triage rejects disallowed cancel states") {
            val repo = InMemoryMediaRequestRepository()
            var decisionCalls = 0
            val provider =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("seerr", "int-1", "Main Seerr"),
                    capabilities =
                        CanonicalRequestCapabilities(
                            supportedDecisions =
                                setOf(
                                    CanonicalRequestDecisionKind.APPROVE,
                                    CanonicalRequestDecisionKind.DECLINE,
                                    CanonicalRequestDecisionKind.CANCEL,
                                    CanonicalRequestDecisionKind.RETRY,
                                ),
                        ),
                    decisionHandler = {
                        decisionCalls += 1
                        MiruError.UpstreamUnavailable("seerr", "should not be called").left()
                    },
                )
            repo
                .upsertBatch(
                    listOf(
                        MediaRequestCacheRecord(
                            id = "req-completed",
                            sourceType = "seerr",
                            sourceInstanceId = "int-1",
                            externalRequestId = "101",
                            requestStatus = CanonicalRequestStatus.COMPLETED,
                            mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                            is4k = false,
                            mediaType = CanonicalRequestMediaType.MOVIE,
                            title = "Already Done",
                            miruUserId = "u-plex-alice",
                            miruAccountId = null,
                            requestedAtMs = 1_000L,
                            syncedAtMs = 2_000L,
                        ),
                        MediaRequestCacheRecord(
                            id = "req-approved-avail",
                            sourceType = "seerr",
                            sourceInstanceId = "int-1",
                            externalRequestId = "102",
                            requestStatus = CanonicalRequestStatus.APPROVED,
                            mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                            is4k = false,
                            mediaType = CanonicalRequestMediaType.MOVIE,
                            title = "Approved And Available",
                            miruUserId = "u-jf-alice",
                            miruAccountId = null,
                            requestedAtMs = 2_000L,
                            syncedAtMs = 2_000L,
                        ),
                    ),
                ).shouldBeRight()

            val (mediaGraph, userRepo, accountRepo) = buildBaseMocks()
            coEvery { accountRepo.findAllMediaUserLinks() } returns
                mapOf("u-plex-alice" to "acc-alice", "u-jf-alice" to "acc-alice").right()
            val serverRepo = mockk<MediaServerRepository>(relaxed = true)
            coEvery { serverRepo.findAll() } returns emptyList<MediaServerRecord>().right()
            val registry = FakeRequestSourceRegistry(listOf(provider))
            val queryService =
                MediaRequestQueryService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaServerRepository = serverRepo,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                )

            // Filtering by accountId finds both requests whose cached rows only have linked mediaUserIds
            val byAccount = queryService.listRequests(admin, viewRaw = "all", requesterId = "acc-alice").shouldBeRight()
            byAccount.items.map { it.id }.toSet() shouldBe setOf("req-completed", "req-approved-avail")

            // Filtering by one server's mediaUserId also finds sibling linked server requests
            val byMediaUser = queryService.listRequests(admin, viewRaw = "all", requesterId = "u-plex-alice").shouldBeRight()
            byMediaUser.items.map { it.id }.toSet() shouldBe setOf("req-completed", "req-approved-avail")

            // Triage service rejects CANCEL on COMPLETED and APPROVED+AVAILABLE requests before calling upstream
            val triageService =
                MediaRequestTriageService(
                    sourceRegistry = registry,
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    queryService = queryService,
                )
            triageService
                .applyDecision(admin, "req-completed", CanonicalRequestDecisionKind.CANCEL)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            triageService
                .applyDecision(admin, "req-approved-avail", CanonicalRequestDecisionKind.CANCEL)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            decisionCalls shouldBe 0
        }

        test("MediaRequestActorContext excludes noauth admin in LOCAL mode and DISABLED re-enable suppresses burst") {
            val noAuthAdmin =
                AuthAccountRecord(
                    id = "system-noauth-admin",
                    username = "__miru_noauth_admin__",
                    usernameNormalized = "__miru_noauth_admin__",
                    passwordHash = "",
                    role = "ADMIN",
                    authProvider = "NONE",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            val localCtx =
                MediaRequestActorContext.from(
                    emptyList(),
                    emptyMap(),
                    listOf(noAuthAdmin),
                    authMode = app.hononeko.miru.config.AuthMode.LOCAL,
                )
            localCtx.adminAccountIds shouldHaveSize 0
            val noneCtx =
                MediaRequestActorContext.from(
                    emptyList(),
                    emptyMap(),
                    listOf(noAuthAdmin),
                    authMode = app.hononeko.miru.config.AuthMode.NONE,
                )
            noneCtx.adminAccountIds shouldBe listOf("system-noauth-admin")

            // Upstream FULL -> DISABLED -> FULL runs a quiet baseline sync with zero notification flood
            val repo = InMemoryMediaRequestRepository()
            val notifications = mutableListOf<UserNotification>()
            val (mediaGraph, userRepo, accountRepo) = buildBaseMocks()
            coEvery { accountRepo.findAll() } returns notificationTestAccounts().right()
            val provider =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("silo", "srv-1", "Home Silo", serverId = "srv-1"),
                    statusResult = CanonicalRequestSourceStatus(enabled = true, accessMode = CanonicalAccessMode.FULL).right(),
                    pages = mapOf(null to CanonicalPage(emptyList<CanonicalMediaRequest>()).right()),
                )
            val svc =
                MediaRequestSyncService(
                    sourceRegistry = FakeRequestSourceRegistry(listOf(provider)),
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    userNotificationEmitter = UserNotificationEmitter { notifications += it },
                )
            svc.syncAll().shouldBeRight()
            provider.statusResult =
                CanonicalRequestSourceStatus(enabled = false, accessMode = CanonicalAccessMode.DISABLED).right()
            svc.syncAll().shouldBeRight()
            provider.statusResult =
                CanonicalRequestSourceStatus(enabled = true, accessMode = CanonicalAccessMode.FULL).right()
            provider.pages =
                mapOf(
                    null to
                        CanonicalPage(
                            listOf(
                                CanonicalMediaRequest(
                                    externalId = "req-during-outage",
                                    status = CanonicalRequestStatus.PENDING,
                                    mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                                    mediaType = CanonicalRequestMediaType.MOVIE,
                                    title = "Quiet After Reenable",
                                    requestedAtMs = 5_000L,
                                ),
                            ),
                        ).right(),
                )
            svc.syncAll().shouldBeRight()
            notifications shouldHaveSize 0
        }

        test("syncAllAfterActive waits for in-flight sync, fetches new requests, and honors cancellation") {
            val repo = InMemoryMediaRequestRepository()
            val (mediaGraph, userRepo, accountRepo) = buildBaseMocks()
            val firstSyncEntered = CompletableDeferred<Unit>()
            val releaseFirstSync = CompletableDeferred<Unit>()
            val listCallCount = AtomicInteger(0)
            val provider =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("seerr", "default", "Seerr"),
                    statusResult = CanonicalRequestSourceStatus(enabled = true, accessMode = CanonicalAccessMode.FULL).right(),
                    pages = mapOf(null to CanonicalPage(listOf(canonicalReq("req-1", title = "Initial"))).right()),
                )
            val gatedRegistry =
                object : CanonicalRequestSourceRegistry {
                    override suspend fun listSources(): Either<MiruError, List<CanonicalRequestProvider>> {
                        if (listCallCount.incrementAndGet() == 1) {
                            firstSyncEntered.complete(Unit)
                            releaseFirstSync.await()
                        }
                        return listOf(provider).right()
                    }

                    override suspend fun findSource(
                        providerType: String,
                        instanceId: String,
                    ) = provider.right()

                    override suspend fun availability() =
                        CanonicalSourceAvailability(1, 1, emptyList()).right()
                }
            val svc =
                MediaRequestSyncService(
                    sourceRegistry = gatedRegistry,
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                )

            coroutineScope {
                val activeSync = async { svc.syncAll() }
                firstSyncEntered.await()

                // While activeSync holds syncMutex, regular syncAll fails fast with Conflict
                svc.syncAll().shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()

                // New request arrives upstream after activeSync started; webhook calls syncAllAfterActive
                provider.pages =
                    mapOf(
                        null to
                            CanonicalPage(
                                listOf(
                                    canonicalReq("req-1", title = "Initial"),
                                    canonicalReq("req-2", title = "Webhook Arrived"),
                                ),
                            ).right(),
                    )
                val cancelledWaiter = launch { svc.syncAllAfterActive() }
                val webhookFollowUp = async { svc.syncAllAfterActive() }
                val stoppingWaiter = async { svc.syncAllAfterActive(shouldProceedAfterWait = { false }) }
                yield()

                // Cancelling one waiter unblocks cleanly without corrupting syncMutex
                cancelledWaiter.cancel()
                cancelledWaiter.join()

                releaseFirstSync.complete(Unit)
                activeSync.await().shouldBeRight()
                val followUpSummary = webhookFollowUp.await().shouldBeRight()
                followUpSummary.syncedCount shouldBe 2
                stoppingWaiter.await().shouldBeRight().skippedReason.shouldNotBeNull()
            }

            repo.records.values.map { it.externalRequestId } shouldContainExactlyInAnyOrder listOf("req-1", "req-2")
            listCallCount.get() shouldBe 2
        }

        test("syncAll skips pruning when pagination hits maxPages cap and avoids upserts or cache invalidation on 0-diff sync") {
            val repo = InMemoryMediaRequestRepository()
            val (mediaGraph, userRepo, accountRepo) = buildBaseMocks()
            val provider =
                FakeCanonicalRequestProvider(
                    source = CanonicalSourceRef("seerr", "default", "Seerr"),
                    statusResult = CanonicalRequestSourceStatus(enabled = true, accessMode = CanonicalAccessMode.FULL).right(),
                    pages =
                        mapOf(
                            null to CanonicalPage(listOf(canonicalReq("req-1", title = "Page One")), nextCursor = "p2").right(),
                            "p2" to CanonicalPage(listOf(canonicalReq("req-2", title = "Page Two")), nextCursor = null).right(),
                        ),
                )
            var nowMs = 10_000L
            var invalidations = 0
            val fullSync =
                MediaRequestSyncService(
                    sourceRegistry = FakeRequestSourceRegistry(listOf(provider)),
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    onSyncCompleted = { invalidations += 1 },
                    maxPages = 5,
                    clock = { nowMs },
                )

            // Initial sync inserts both rows and invalidates once
            fullSync.syncAll().shouldBeRight().syncedCount shouldBe 2
            repo.records.values.map { it.externalRequestId } shouldContainExactlyInAnyOrder listOf("req-1", "req-2")
            invalidations shouldBe 1

            // Identical second sync with advancing clock: 1 findAll, 0 upsertBatch, 0 cache invalidation
            repo.findAllCalls = 0
            repo.upsertBatchCalls = 0
            nowMs = 20_000L
            fullSync.syncAll().shouldBeRight().syncedCount shouldBe 2
            repo.findAllCalls shouldBe 1
            repo.upsertBatchCalls shouldBe 0
            invalidations shouldBe 1

            // Truncated sync (maxPages = 1 while page 1 still has nextCursor = "p2") must NOT prune req-2
            val cappedSync =
                MediaRequestSyncService(
                    sourceRegistry = FakeRequestSourceRegistry(listOf(provider)),
                    mediaRequestRepository = repo,
                    mediaGraphReadRepository = mediaGraph,
                    userRepository = userRepo,
                    authAccountRepository = accountRepo,
                    maxPages = 1,
                    clock = { 30_000L },
                )
            repo.pruneCalls = 0
            val cappedSummary = cappedSync.syncAll().shouldBeRight()
            cappedSummary.pagesFetched shouldBe 1
            cappedSummary.prunedCount shouldBe 0
            repo.pruneCalls shouldBe 0
            repo.records.values.map { it.externalRequestId } shouldContainExactlyInAnyOrder listOf("req-1", "req-2")
        }
    })

private fun notificationTestAccounts(): List<AuthAccountRecord> =
    listOf(
        AuthAccountRecord(
            id = "admin-1",
            username = "admin1",
            usernameNormalized = "admin1",
            passwordHash = "h",
            role = "ADMIN",
            displayName = "Admin One",
            createdAtMs = 1L,
            updatedAtMs = 1L,
        ),
        AuthAccountRecord(
            id = "admin-2",
            username = "admin2",
            usernameNormalized = "admin2",
            passwordHash = "h",
            role = "ADMIN",
            authProvider = "OIDC",
            createdAtMs = 1L,
            updatedAtMs = 1L,
        ),
        AuthAccountRecord(
            id = "admin-disabled",
            username = "oldadmin",
            usernameNormalized = "oldadmin",
            passwordHash = "h",
            role = "ADMIN",
            disabled = true,
            createdAtMs = 1L,
            updatedAtMs = 1L,
        ),
        AuthAccountRecord(
            id = "admin-unclaimed",
            username = "unclaimed-admin",
            usernameNormalized = "unclaimed-admin",
            passwordHash = "h",
            role = "ADMIN",
            authProvider = "UNCLAIMED",
            createdAtMs = 1L,
            updatedAtMs = 1L,
        ),
        AuthAccountRecord(
            id = "user-1",
            username = "alice",
            usernameNormalized = "alice",
            passwordHash = "h",
            role = "USER",
            displayName = "Alice Miru",
            createdAtMs = 1L,
            updatedAtMs = 1L,
        ),
    )

@Suppress("LongParameterList")
private fun canonicalReq(
    externalId: String,
    status: CanonicalRequestStatus = CanonicalRequestStatus.PENDING,
    mediaStatus: CanonicalMediaAvailabilityStatus = CanonicalMediaAvailabilityStatus.PENDING,
    mediaType: CanonicalRequestMediaType = CanonicalRequestMediaType.MOVIE,
    title: String? = "Untitled",
    year: Int? = null,
    is4k: Boolean = false,
    seasons: List<Int> = emptyList(),
    tmdbId: Long? = null,
    mirrorRefs: List<CanonicalMirrorRef> = emptyList(),
    requester: CanonicalActorRef? = null,
    outcomeReason: String? = null,
    requestedAtMs: Long = 1_000L,
): CanonicalMediaRequest =
    CanonicalMediaRequest(
        externalId = externalId,
        status = status,
        mediaStatus = mediaStatus,
        is4k = is4k,
        mediaType = mediaType,
        title = title,
        year = year,
        seasons = seasons,
        externalIds = CanonicalExternalIds(tmdbId = tmdbId),
        mirrorRefs = mirrorRefs,
        requester = requester,
        outcomeReason = outcomeReason,
        requestedAtMs = requestedAtMs,
    )
