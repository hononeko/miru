package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.SeriesOverviewInfo
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalMediaAvailabilityStatus
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.ExternalRequestStatus
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.persistence.model.AuthAccountProfileRecord
import app.hononeko.miru.persistence.model.ExternalIntegrationRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaSeerrContextRecord
import app.hononeko.miru.persistence.model.MediaSeerrLookupInput
import app.hononeko.miru.persistence.model.MediaSeerrRequestRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.RequestFunnelFilter
import app.hononeko.miru.persistence.model.RequestFunnelReportRecord
import app.hononeko.miru.persistence.model.SeerrRequestCacheRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.ZombieRequestFilter
import app.hononeko.miru.persistence.model.ZombieRequestReportRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository
import app.hononeko.miru.persistence.repository.SeerrRequestRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import arrow.core.right
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.lang.reflect.Proxy

private val RESOLVER_ADMIN =
    MiruPrincipal(
        accountId = "acc-admin",
        username = "admin",
        displayName = "Admin One",
        role = MiruRole.ADMIN,
        linkedMediaUserIds = setOf("u-admin"),
        authSource = AuthSource.SESSION_COOKIE,
    )

private val RESOLVER_VIEWER_ALICE =
    MiruPrincipal(
        accountId = "acc-alice",
        username = "alice",
        displayName = "Alice Viewer",
        role = MiruRole.USER,
        linkedMediaUserIds = setOf("u-alice-plex", "u-alice-jf"),
        authSource = AuthSource.SESSION_COOKIE,
    )

private val RESOLVER_VIEWER_BOB =
    MiruPrincipal(
        accountId = "acc-bob",
        username = "bob",
        role = MiruRole.USER,
        linkedMediaUserIds = setOf("u-bob"),
        authSource = AuthSource.SESSION_COOKIE,
    )

private class TrackingExternalIntegrationRepo(
    var record: ExternalIntegrationRecord? = null,
) : ExternalIntegrationRepository {
    var findByTypeCalls: Int = 0

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<ExternalIntegrationRecord>> =
        listOfNotNull(record).right()

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, ExternalIntegrationRecord?> =
        record?.takeIf { it.id == id }.right()

    override suspend fun findByType(type: IntegrationType): Either<MiruError.PersistenceError, ExternalIntegrationRecord?> {
        findByTypeCalls += 1
        return record?.takeIf { it.integrationType == type }.right()
    }

    override suspend fun upsert(record: ExternalIntegrationRecord): Either<MiruError.PersistenceError, ExternalIntegrationRecord> =
        record.right()

    override suspend fun deleteByType(type: IntegrationType): Either<MiruError.PersistenceError, Boolean> = false.right()
}

private class TrackingSeerrRequestRepo(
    var context: MediaSeerrContextRecord = MediaSeerrContextRecord.EMPTY,
) : SeerrRequestRepository {
    var lookupCalls: Int = 0
    var lastInput: MediaSeerrLookupInput? = null

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<SeerrRequestCacheRecord>> =
        emptyList<SeerrRequestCacheRecord>().right()

    override suspend fun findByRequestId(requestId: Long): Either<MiruError.PersistenceError, SeerrRequestCacheRecord?> = null.right()

    override suspend fun upsertBatch(records: Collection<SeerrRequestCacheRecord>): Either<MiruError.PersistenceError, Int> = 0.right()

    override suspend fun pruneNotIn(activeRequestIds: Set<Long>): Either<MiruError.PersistenceError, Int> = 0.right()

    override suspend fun deleteAll(): Either<MiruError.PersistenceError, Int> = 0.right()

    override suspend fun count(): Either<MiruError.PersistenceError, Long> = 0L.right()

    override suspend fun findZombieRequests(filter: ZombieRequestFilter): Either<MiruError.PersistenceError, ZombieRequestReportRecord> =
        ZombieRequestReportRecord.EMPTY.right()

    override suspend fun analyzeRequestFunnel(filter: RequestFunnelFilter): Either<MiruError.PersistenceError, RequestFunnelReportRecord> =
        RequestFunnelReportRecord.EMPTY.right()

    override suspend fun findMediaSeerrContext(input: MediaSeerrLookupInput): Either<MiruError.PersistenceError, MediaSeerrContextRecord> {
        lookupCalls += 1
        lastInput = input
        return context.right()
    }
}

@Suppress("UNCHECKED_CAST")
private fun resolverUserRepo(users: List<UserRecord>): UserRepository =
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
private fun resolverAuthAccountRepo(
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
            "findLinkedMediaUserIds" -> emptySet<String>().right()
            else -> error("Unexpected AuthAccountRepository method: ${method.name}")
        }
    } as AuthAccountRepository

private fun sampleArchivedPlay(
    mediaType: String,
    ratingKey: String,
    title: String,
    parentTitle: String? = null,
    grandparentTitle: String? = null,
): PlaybackHistoryRecord =
    PlaybackHistoryRecord(
        id = "hist-1",
        serverId = "srv-plex",
        userId = "u-alice-plex",
        media =
            MediaMetadataRecord(
                ratingKey = ratingKey,
                mediaType = mediaType,
                title = title,
                parentTitle = parentTitle,
                grandparentTitle = grandparentTitle,
                durationMs = 3_600_000L,
            ),
        streamTech = StreamTechRecord(streamDecision = "direct_play"),
        player = PlayerRecord(playerName = "Apple TV", location = "lan"),
        startedAtMs = 10_000L,
        stoppedAtMs = 20_000L,
        watchedDurationSec = 10,
        pausedDurationSec = 0,
        viewOffsetMs = 10_000L,
        completionPercent = 100.0,
        isWatched = true,
    )

class MediaSeerrContextResolverTest :
    FunSpec({
        test("skips all database reads when feature is disabled, integration unconfigured, or media type unsupported") {
            val intRepo =
                TrackingExternalIntegrationRepo(
                    ExternalIntegrationRecord(
                        id = "int-seerr",
                        integrationType = IntegrationType.SEERR,
                        baseUrl = "http://seerr:5055",
                        configJson = """{"externalUrl":"https://requests.example.com","showExternalUrlToViewers":true}""",
                        enabled = true,
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                )
            val seerrRepo =
                TrackingSeerrRequestRepo(
                    MediaSeerrContextRecord(mediaEntityId = 1L, tmdbId = 550L, requests = emptyList()),
                )

            // Feature flag disabled -> zero DB reads
            val disabledResolver =
                MediaSeerrContextResolver(
                    externalIntegrationRepository = intRepo,
                    seerrRequestRepository = seerrRepo,
                    seerrIntegrationEnabled = false,
                )
            val movie =
                MediaItemDetails(
                    ratingKey = "100",
                    mediaType = MediaType.MOVIE,
                    title = "Fight Club",
                    externalGuids = listOf("tmdb://550"),
                )
            disabledResolver.resolveForLive(RESOLVER_ADMIN, "srv-1", movie, "100").shouldBeNull()
            disabledResolver.resolveForArchived(RESOLVER_ADMIN, sampleArchivedPlay("movie", "100", "Fight Club"), "100").shouldBeNull()
            intRepo.findByTypeCalls shouldBe 0
            seerrRepo.lookupCalls shouldBe 0

            // Unsupported media types (music / live_tv / clip) -> zero DB reads
            val enabledResolver =
                MediaSeerrContextResolver(
                    externalIntegrationRepository = intRepo,
                    seerrRequestRepository = seerrRepo,
                    seerrIntegrationEnabled = true,
                )
            val unsupportedTypes =
                listOf(
                    MediaType.TRACK,
                    MediaType.ALBUM,
                    MediaType.ARTIST,
                    MediaType.CLIP,
                    MediaType.LIVE_TV,
                    MediaType.UNKNOWN,
                )
            for (unsupportedType in unsupportedTypes) {
                val item = MediaItemDetails(ratingKey = "m1", mediaType = unsupportedType, title = "Audio")
                enabledResolver.resolveForLive(RESOLVER_ADMIN, "srv-1", item, "m1").shouldBeNull()
            }
            enabledResolver.resolveForArchived(RESOLVER_ADMIN, sampleArchivedPlay("track", "t1", "Song"), "t1").shouldBeNull()
            intRepo.findByTypeCalls shouldBe 0
            seerrRepo.lookupCalls shouldBe 0

            // Unconfigured Seerr -> queries external_integrations once, skips seerr_requests_cache
            intRepo.record = null
            enabledResolver.resolveForLive(RESOLVER_ADMIN, "srv-1", movie, "100").shouldBeNull()
            intRepo.findByTypeCalls shouldBe 1
            seerrRepo.lookupCalls shouldBe 0
        }

        test("resolves episodes and seasons via parent show TMDB GUID instead of episode GUID") {
            val intRepo =
                TrackingExternalIntegrationRepo(
                    ExternalIntegrationRecord(
                        id = "int-seerr",
                        integrationType = IntegrationType.SEERR,
                        baseUrl = "http://seerr-internal:5055",
                        configJson = """{"externalUrl":"https://requests.example.com/","showExternalUrlToViewers":false}""",
                        enabled = true,
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                )
            val seerrRepo =
                TrackingSeerrRequestRepo(
                    MediaSeerrContextRecord(mediaEntityId = 42L, tmdbId = 1396L, requests = emptyList()),
                )
            val resolver =
                MediaSeerrContextResolver(
                    externalIntegrationRepository = intRepo,
                    seerrRequestRepository = seerrRepo,
                )

            val episode =
                MediaItemDetails(
                    ratingKey = "ep-514",
                    mediaType = MediaType.EPISODE,
                    title = "Ozymandias",
                    grandparentRatingKey = "show-bb",
                    grandparentTitle = "Breaking Bad",
                    externalGuids = listOf("tmdb://999999"), // episode TMDB ID must NOT be used!
                    series =
                        SeriesOverviewInfo(
                            ratingKey = "show-bb",
                            title = "Breaking Bad",
                            externalGuids = listOf("tmdb://1396"),
                        ),
                )
            val epResult = resolver.resolveForLive(RESOLVER_ADMIN, "srv-plex", episode, "ep-514").shouldNotBeNull()
            seerrRepo.lastInput shouldBe
                MediaSeerrLookupInput(
                    mediaType = ExternalMediaType.TV,
                    serverId = "srv-plex",
                    rootRatingKey = "show-bb",
                    itemRatingKey = "ep-514",
                    liveTmdbId = 1396L,
                    showTitleFallback = "Breaking Bad",
                )
            epResult.seerrUrl shouldBe "https://requests.example.com/tv/1396"
            epResult.tmdbId shouldBe 1396L
            epResult.requests.shouldBeEmpty()

            val season =
                MediaItemDetails(
                    ratingKey = "season-5",
                    mediaType = MediaType.SEASON,
                    title = "Season 5",
                    parentRatingKey = "show-bb",
                    parentTitle = "Breaking Bad",
                    externalGuids = listOf("tmdb://888888"), // season GUID must NOT be used!
                    series =
                        SeriesOverviewInfo(
                            ratingKey = "show-bb",
                            title = "Breaking Bad",
                            externalGuids = listOf("tmdb://1396"),
                        ),
                )
            val seasonResult = resolver.resolveForLive(RESOLVER_ADMIN, "srv-plex", season, "season-5").shouldNotBeNull()
            seerrRepo.lastInput?.rootRatingKey shouldBe "show-bb"
            seerrRepo.lastInput?.liveTmdbId shouldBe 1396L
            seasonResult.seerrUrl shouldBe "https://requests.example.com/tv/1396"
        }

        test("enforces RBAC for requester provenance and showExternalUrlToViewers toggle") {
            val intRepo =
                TrackingExternalIntegrationRepo(
                    ExternalIntegrationRecord(
                        id = "int-seerr",
                        integrationType = IntegrationType.SEERR,
                        baseUrl = "http://seerr-internal:5055",
                        configJson = """{"externalUrl":"https://requests.example.com","showExternalUrlToViewers":false}""",
                        enabled = true,
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                )
            val seerrRepo =
                TrackingSeerrRequestRepo(
                    MediaSeerrContextRecord(
                        mediaEntityId = 7L,
                        tmdbId = 693134L,
                        requests =
                            listOf(
                                MediaSeerrRequestRecord(
                                    requestId = 202L,
                                    requestStatus = ExternalRequestStatus.COMPLETED,
                                    mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                                    is4k = true,
                                    tmdbId = 693134L,
                                    requesterDisplayName = "Seerr Alice",
                                    miruUserId = "u-alice-plex",
                                    miruAccountId = "acc-alice",
                                    requestedAtMs = 20_000L,
                                    availableAtMs = 25_000L,
                                ),
                                MediaSeerrRequestRecord(
                                    requestId = 201L,
                                    requestStatus = ExternalRequestStatus.APPROVED,
                                    mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                                    is4k = false,
                                    tmdbId = 693134L,
                                    requesterDisplayName = "Guest User",
                                    miruUserId = null,
                                    miruAccountId = null,
                                    requestedAtMs = 10_000L,
                                ),
                            ),
                    ),
                )
            val resolver =
                MediaSeerrContextResolver(
                    externalIntegrationRepository = intRepo,
                    seerrRequestRepository = seerrRepo,
                    userRepository =
                        resolverUserRepo(
                            listOf(
                                UserRecord(
                                    id = "u-alice-plex",
                                    serverId = "srv-plex",
                                    externalUserId = "plex-alice",
                                    username = "alice_plex",
                                    displayName = "Alice Plex",
                                    createdAtMs = 1_000L,
                                    updatedAtMs = 1_000L,
                                ),
                            ),
                        ),
                    authAccountRepository =
                        resolverAuthAccountRepo(
                            profiles =
                                mapOf(
                                    "acc-alice" to
                                        AuthAccountProfileRecord(
                                            id = "acc-alice",
                                            username = "alice",
                                            displayName = "Alice Unified",
                                        ),
                                ),
                            mediaUserToAccount = mapOf("u-alice-plex" to "acc-alice"),
                        ),
                )
            val movie = MediaItemDetails(ratingKey = "rk-dune", mediaType = MediaType.MOVIE, title = "Dune: Part Two")

            // ADMIN sees all requests with resolved identities + seerrUrl
            val adminRes = resolver.resolveForLive(RESOLVER_ADMIN, "srv-plex", movie, "rk-dune").shouldNotBeNull()
            adminRes.seerrUrl shouldBe "https://requests.example.com/movie/693134"
            adminRes.requests.shouldHaveSize(2)
            adminRes.requests[0].requesterDisplayName shouldBe "Alice Unified"
            adminRes.requests[0].miruAccountId shouldBe "acc-alice"
            adminRes.requests[0].requesterMatched shouldBe true
            adminRes.requests[0].is4k shouldBe true
            adminRes.requests[1].requesterDisplayName shouldBe "Guest User"
            adminRes.requests[1].requesterMatched shouldBe false

            // USER Alice (with showExternalUrlToViewers=false): sees ONLY own request, NO seerrUrl, NO admin IDs
            val aliceHiddenUrl = resolver.resolveForLive(RESOLVER_VIEWER_ALICE, "srv-plex", movie, "rk-dune").shouldNotBeNull()
            aliceHiddenUrl.seerrUrl.shouldBeNull()
            aliceHiddenUrl.requests.shouldHaveSize(1)
            aliceHiddenUrl.requests[0].requestId shouldBe 202L
            aliceHiddenUrl.requests[0].requestedByViewer shouldBe true
            aliceHiddenUrl.requests[0].miruAccountId.shouldBeNull()
            aliceHiddenUrl.requests[0].miruUserId.shouldBeNull()

            // USER Bob (did NOT request, showExternalUrlToViewers=false): returns null completely (zero leakage!)
            resolver.resolveForLive(RESOLVER_VIEWER_BOB, "srv-plex", movie, "rk-dune").shouldBeNull()

            // Enable showExternalUrlToViewers=true: both Alice and Bob receive seerrUrl, Bob still sees 0 requests
            intRepo.record =
                intRepo.record!!.copy(
                    configJson = """{"externalUrl":"https://requests.example.com","showExternalUrlToViewers":true}""",
                )
            val aliceShownUrl = resolver.resolveForLive(RESOLVER_VIEWER_ALICE, "srv-plex", movie, "rk-dune").shouldNotBeNull()
            aliceShownUrl.seerrUrl shouldBe "https://requests.example.com/movie/693134"
            aliceShownUrl.requests.shouldHaveSize(1)

            val bobShownUrl = resolver.resolveForLive(RESOLVER_VIEWER_BOB, "srv-plex", movie, "rk-dune").shouldNotBeNull()
            bobShownUrl.seerrUrl shouldBe "https://requests.example.com/movie/693134"
            bobShownUrl.requests.shouldBeEmpty()

            // Blank externalUrl: never falls back to baseUrl even for ADMIN, while provenance stays intact
            intRepo.record = intRepo.record!!.copy(configJson = "{}")
            val adminNoExtUrl = resolver.resolveForLive(RESOLVER_ADMIN, "srv-plex", movie, "rk-dune").shouldNotBeNull()
            adminNoExtUrl.seerrUrl.shouldBeNull()
            adminNoExtUrl.requests.shouldHaveSize(2)
        }

        test("resolves archived movie, show, season, and episode lookup inputs") {
            val intRepo =
                TrackingExternalIntegrationRepo(
                    ExternalIntegrationRecord(
                        id = "int-seerr",
                        integrationType = IntegrationType.SEERR,
                        baseUrl = "http://seerr-internal:5055",
                        configJson = """{"externalUrl":"https://requests.example.com","showExternalUrlToViewers":false}""",
                        enabled = true,
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                )
            val seerrRepo =
                TrackingSeerrRequestRepo(
                    MediaSeerrContextRecord(mediaEntityId = 11L, tmdbId = 1396L, requests = emptyList()),
                )
            val resolver = MediaSeerrContextResolver(intRepo, seerrRepo)

            val archivedEp = sampleArchivedPlay("episode", "ep-1", "Pilot", "Season 1", "Breaking Bad")
            val res = resolver.resolveForArchived(RESOLVER_ADMIN, archivedEp, "ep-1").shouldNotBeNull()
            seerrRepo.lastInput shouldBe
                MediaSeerrLookupInput(
                    mediaType = ExternalMediaType.TV,
                    serverId = "srv-plex",
                    rootRatingKey = null,
                    itemRatingKey = "ep-1",
                    showTitleFallback = "Breaking Bad",
                )
            res.seerrUrl shouldBe "https://requests.example.com/tv/1396"

            resolver.resolveForArchived(RESOLVER_ADMIN, sampleArchivedPlay("movie", "", "Dune"), "fb-mov").shouldNotBeNull()
            seerrRepo.lastInput?.mediaType shouldBe ExternalMediaType.MOVIE
            seerrRepo.lastInput?.rootRatingKey shouldBe "fb-mov"

            resolver.resolveForArchived(RESOLVER_ADMIN, sampleArchivedPlay("show", "sh-1", "Lost"), "sh-1").shouldNotBeNull()
            seerrRepo.lastInput?.showTitleFallback shouldBe "Lost"

            resolver
                .resolveForArchived(
                    RESOLVER_ADMIN,
                    sampleArchivedPlay("season", "sea-1", "Season 1", parentTitle = "Lost", grandparentTitle = null),
                    "sea-1",
                ).shouldNotBeNull()
            seerrRepo.lastInput?.showTitleFallback shouldBe "Lost"

            // Live SHOW, SEASON, EPISODE fallbacks when series is null or blank
            val liveShow =
                MediaItemDetails(
                    ratingKey = "",
                    mediaType = MediaType.SHOW,
                    title = "Severance",
                    externalGuids = emptyList(),
                    series = SeriesOverviewInfo(ratingKey = "sh-2", title = " ", externalGuids = listOf("tmdb://95396")),
                )
            resolver.resolveForLive(RESOLVER_ADMIN, "srv-plex", liveShow, "fb-show").shouldNotBeNull()
            seerrRepo.lastInput?.liveTmdbId shouldBe 95396L
            seerrRepo.lastInput?.showTitleFallback shouldBe "Severance"

            val liveSeasonNoSeries =
                MediaItemDetails(
                    ratingKey = "sea-2",
                    mediaType = MediaType.SEASON,
                    title = "Season 2",
                    parentRatingKey = "sh-2",
                    parentTitle = "Severance",
                    series = null,
                )
            resolver.resolveForLive(RESOLVER_ADMIN, "srv-plex", liveSeasonNoSeries, "sea-2").shouldNotBeNull()
            seerrRepo.lastInput?.rootRatingKey shouldBe "sh-2"
            seerrRepo.lastInput?.showTitleFallback shouldBe "Severance"

            val liveEpNoSeries =
                MediaItemDetails(
                    ratingKey = "ep-2",
                    mediaType = MediaType.EPISODE,
                    title = "Hello",
                    grandparentRatingKey = "sh-2",
                    grandparentTitle = "Severance",
                    series = null,
                )
            resolver.resolveForLive(RESOLVER_ADMIN, "srv-plex", liveEpNoSeries, "ep-2").shouldNotBeNull()
            seerrRepo.lastInput?.rootRatingKey shouldBe "sh-2"
            seerrRepo.lastInput?.showTitleFallback shouldBe "Severance"
        }
    })
