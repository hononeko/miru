package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.SeriesOverviewInfo
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.canonical.CanonicalSourceAvailability
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalMediaAvailabilityStatus
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.ExternalRequestStatus
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.persistence.model.AuthAccountProfileRecord
import app.hononeko.miru.persistence.model.ExternalIntegrationRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaRequestContextRecord
import app.hononeko.miru.persistence.model.MediaRequestProvenanceRecord
import app.hononeko.miru.persistence.model.MediaRequestSourceSettingsRecord
import app.hononeko.miru.persistence.model.MediaSeerrLookupInput
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import app.hononeko.miru.requests.CanonicalRequestStatus
import arrow.core.Either
import arrow.core.right
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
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

private fun defaultSeerrProvider(): CanonicalRequestProvider =
    mockk {
        every { isEnabled } returns true
        every { source } returns CanonicalSourceRef("seerr", "int-seerr", "Seerr")
        every { buildDeepLinkUrl(any(), any(), any(), any()) } returns null
    }

private fun activeSourceRegistry(
    providers: List<CanonicalRequestProvider> = listOf(defaultSeerrProvider()),
): CanonicalRequestSourceRegistry =
    mockk {
        coEvery { availability() } returns
            CanonicalSourceAvailability(
                configuredSourceCount = providers.size.coerceAtLeast(1),
                enabledSourceCount = providers.size.coerceAtLeast(1),
            ).right()
        coEvery { listSources() } returns providers.right()
    }

class MediaSeerrContextResolverTest :
    FunSpec({
        test("skips all database reads for unsupported media types and when no sources are configured") {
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
            var lookupCalls = 0
            val requestRepo =
                mockk<MediaRequestRepository> {
                    coEvery { findAllSourceSettings() } returns emptyList<MediaRequestSourceSettingsRecord>().right()
                    coEvery { findMediaRequestContext(any()) } answers {
                        lookupCalls += 1
                        MediaRequestContextRecord(mediaEntityId = 1L, tmdbId = 550L, requests = emptyList()).right()
                    }
                }

            val resolver =
                MediaSeerrContextResolver(
                    externalIntegrationRepository = intRepo,
                    mediaRequestRepository = requestRepo,
                    canonicalRequestSourceRegistry = activeSourceRegistry(),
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
                resolver.resolveForLive(RESOLVER_ADMIN, "srv-1", item, "m1").shouldBeNull()
            }
            resolver.resolveForArchived(RESOLVER_ADMIN, sampleArchivedPlay("track", "t1", "Song"), "t1").shouldBeNull()
            intRepo.findByTypeCalls shouldBe 0
            lookupCalls shouldBe 0

            val emptyRegistry =
                mockk<CanonicalRequestSourceRegistry> {
                    coEvery { availability() } returns
                        CanonicalSourceAvailability(configuredSourceCount = 0, enabledSourceCount = 0).right()
                    coEvery { listSources() } returns emptyList<CanonicalRequestProvider>().right()
                }
            val emptyResolver =
                MediaSeerrContextResolver(
                    externalIntegrationRepository = intRepo,
                    mediaRequestRepository = requestRepo,
                    canonicalRequestSourceRegistry = emptyRegistry,
                    seerrIntegrationEnabled = false,
                )
            val movie =
                MediaItemDetails(
                    ratingKey = "100",
                    mediaType = MediaType.MOVIE,
                    title = "Fight Club",
                    externalGuids = listOf("tmdb://550"),
                )
            emptyResolver.resolveForLive(RESOLVER_ADMIN, "srv-1", movie, "100").shouldBeNull()
            emptyResolver.resolveForArchived(RESOLVER_ADMIN, sampleArchivedPlay("movie", "100", "Fight Club"), "100").shouldBeNull()
            intRepo.findByTypeCalls shouldBe 0
            lookupCalls shouldBe 0
        }

        test("resolves episodes, seasons, and archived items via parent show TMDB GUID instead of leaf GUID") {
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
            var lastInput: MediaSeerrLookupInput? = null
            val requestRepo =
                mockk<MediaRequestRepository> {
                    coEvery { findAllSourceSettings() } returns emptyList<MediaRequestSourceSettingsRecord>().right()
                    coEvery { findMediaRequestContext(any()) } answers {
                        lastInput = firstArg()
                        MediaRequestContextRecord(mediaEntityId = 42L, tmdbId = 1396L, requests = emptyList()).right()
                    }
                }
            val resolver =
                MediaSeerrContextResolver(
                    externalIntegrationRepository = intRepo,
                    mediaRequestRepository = requestRepo,
                    canonicalRequestSourceRegistry = activeSourceRegistry(),
                )

            val episode =
                MediaItemDetails(
                    ratingKey = "ep-514",
                    mediaType = MediaType.EPISODE,
                    title = "Ozymandias",
                    grandparentRatingKey = "show-bb",
                    grandparentTitle = "Breaking Bad",
                    externalGuids = listOf("tmdb://999999"),
                    series =
                        SeriesOverviewInfo(
                            ratingKey = "show-bb",
                            title = "Breaking Bad",
                            externalGuids = listOf("tmdb://1396"),
                        ),
                )
            val epResult = resolver.resolveForLive(RESOLVER_ADMIN, "srv-plex", episode, "ep-514").shouldNotBeNull()
            lastInput shouldBe
                MediaSeerrLookupInput(
                    mediaType = ExternalMediaType.TV,
                    serverId = "srv-plex",
                    rootRatingKey = "show-bb",
                    itemRatingKey = "ep-514",
                    liveTmdbId = 1396L,
                    showTitleFallback = "Breaking Bad",
                    activeSources = setOf("seerr" to "int-seerr"),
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
                    externalGuids = listOf("tmdb://888888"),
                    series =
                        SeriesOverviewInfo(
                            ratingKey = "show-bb",
                            title = "Breaking Bad",
                            externalGuids = listOf("tmdb://1396"),
                        ),
                )
            val seasonResult = resolver.resolveForLive(RESOLVER_ADMIN, "srv-plex", season, "season-5").shouldNotBeNull()
            lastInput?.rootRatingKey shouldBe "show-bb"
            lastInput?.liveTmdbId shouldBe 1396L
            seasonResult.seerrUrl shouldBe "https://requests.example.com/tv/1396"

            val archivedEp = sampleArchivedPlay("episode", "ep-1", "Pilot", "Season 1", "Breaking Bad")
            resolver.resolveForArchived(RESOLVER_ADMIN, archivedEp, "ep-1").shouldNotBeNull()
            lastInput shouldBe
                MediaSeerrLookupInput(
                    mediaType = ExternalMediaType.TV,
                    serverId = "srv-plex",
                    rootRatingKey = null,
                    itemRatingKey = "ep-1",
                    showTitleFallback = "Breaking Bad",
                    activeSources = setOf("seerr" to "int-seerr"),
                )

            resolver.resolveForArchived(RESOLVER_ADMIN, sampleArchivedPlay("movie", "", "Dune"), "fb-mov").shouldNotBeNull()
            lastInput?.mediaType shouldBe ExternalMediaType.MOVIE
            lastInput?.rootRatingKey shouldBe "fb-mov"

            resolver.resolveForArchived(RESOLVER_ADMIN, sampleArchivedPlay("show", "sh-1", "Lost"), "sh-1").shouldNotBeNull()
            lastInput?.showTitleFallback shouldBe "Lost"

            resolver
                .resolveForArchived(
                    RESOLVER_ADMIN,
                    sampleArchivedPlay("season", "sea-1", "Season 1", parentTitle = "Lost", grandparentTitle = null),
                    "sea-1",
                ).shouldNotBeNull()
            lastInput?.showTitleFallback shouldBe "Lost"

            val liveShow =
                MediaItemDetails(
                    ratingKey = "",
                    mediaType = MediaType.SHOW,
                    title = "Severance",
                    series = SeriesOverviewInfo(ratingKey = "sh-2", title = " ", externalGuids = listOf("tmdb://95396")),
                )
            resolver.resolveForLive(RESOLVER_ADMIN, "srv-plex", liveShow, "fb-show").shouldNotBeNull()
            lastInput?.liveTmdbId shouldBe 95396L
            lastInput?.showTitleFallback shouldBe "Severance"

            val liveSeasonNoSeries =
                MediaItemDetails(
                    ratingKey = "sea-2",
                    mediaType = MediaType.SEASON,
                    title = "Season 2",
                    parentRatingKey = "sh-2",
                    parentTitle = "Severance",
                )
            resolver.resolveForLive(RESOLVER_ADMIN, "srv-plex", liveSeasonNoSeries, "sea-2").shouldNotBeNull()
            lastInput?.rootRatingKey shouldBe "sh-2"
            lastInput?.showTitleFallback shouldBe "Severance"

            val liveEpNoSeries =
                MediaItemDetails(
                    ratingKey = "ep-2",
                    mediaType = MediaType.EPISODE,
                    title = "Hello",
                    grandparentRatingKey = "sh-2",
                    grandparentTitle = "Severance",
                )
            resolver.resolveForLive(RESOLVER_ADMIN, "srv-plex", liveEpNoSeries, "ep-2").shouldNotBeNull()
            lastInput?.rootRatingKey shouldBe "sh-2"
            lastInput?.showTitleFallback shouldBe "Severance"
        }

        test("unified pipeline resolves Silo and Seerr provenance, status mappings, and viewer RBAC") {
            val siloProvider =
                mockk<CanonicalRequestProvider> {
                    every { isEnabled } returns true
                    every { source } returns
                        CanonicalSourceRef(
                            providerType = "silo",
                            instanceId = "srv-silo",
                            displayName = "Home Silo",
                            serverId = "srv-silo",
                            externalBaseUrl = "https://silo.example.com",
                        )
                    every { buildDeepLinkUrl("uuid-1", CanonicalRequestMediaType.MOVIE, 693134L, true) } returns
                        "https://silo.example.com/requests/uuid-1"
                    every { buildDeepLinkUrl("uuid-1", CanonicalRequestMediaType.MOVIE, 693134L, false) } returns
                        "https://silo.example.com/requests/uuid-1"
                    every { buildDeepLinkUrl("uuid-2", CanonicalRequestMediaType.MOVIE, 693134L, any()) } returns
                        "https://silo.example.com/requests/uuid-2"
                }
            val seerrProvider =
                mockk<CanonicalRequestProvider> {
                    every { isEnabled } returns true
                    every { source } returns
                        CanonicalSourceRef(
                            providerType = "seerr",
                            instanceId = "int-seerr",
                            displayName = "Seerr",
                            externalBaseUrl = "https://seerr.example.com",
                        )
                    every { buildDeepLinkUrl("55", CanonicalRequestMediaType.MOVIE, 693134L, any()) } returns
                        "https://seerr.example.com/movie/693134"
                }

            val unifiedRepo =
                mockk<MediaRequestRepository> {
                    coEvery { findAllSourceSettings() } returns emptyList<MediaRequestSourceSettingsRecord>().right()
                    coEvery { findMediaRequestContext(any()) } returns
                        MediaRequestContextRecord(
                            tmdbId = 693134L,
                            requests =
                                listOf(
                                    MediaRequestProvenanceRecord(
                                        id = "silo-srv-silo-uuid-1",
                                        sourceType = "silo",
                                        sourceInstanceId = "srv-silo",
                                        externalRequestId = "uuid-1",
                                        legacyRequestId = 1001L,
                                        requestStatus = CanonicalRequestStatus.APPROVED,
                                        mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                                        is4k = true,
                                        tmdbId = 693134L,
                                        requesterDisplayName = "Alice Raw",
                                        miruUserId = "u-alice-plex",
                                        miruAccountId = "acc-alice",
                                        requestedAtMs = 10_000L,
                                        availableAtMs = 20_000L,
                                    ),
                                    MediaRequestProvenanceRecord(
                                        id = "seerr-int-seerr-55",
                                        sourceType = "seerr",
                                        sourceInstanceId = "int-seerr",
                                        externalRequestId = "55",
                                        legacyRequestId = 55L,
                                        requestStatus = CanonicalRequestStatus.PENDING,
                                        mediaStatus = CanonicalMediaAvailabilityStatus.PROCESSING,
                                        is4k = false,
                                        tmdbId = 693134L,
                                        requesterDisplayName = "Bob Raw",
                                        miruUserId = "u-bob",
                                        miruAccountId = "acc-bob",
                                        requestedAtMs = 15_000L,
                                    ),
                                    MediaRequestProvenanceRecord(
                                        id = "silo-srv-silo-uuid-2",
                                        sourceType = "silo",
                                        sourceInstanceId = "srv-silo",
                                        externalRequestId = "uuid-2",
                                        legacyRequestId = 1002L,
                                        requestStatus = CanonicalRequestStatus.DECLINED,
                                        mediaStatus = CanonicalMediaAvailabilityStatus.DELETED,
                                        is4k = false,
                                        tmdbId = 693134L,
                                        requesterDisplayName = "Carol",
                                        miruUserId = null,
                                        miruAccountId = null,
                                        requestedAtMs = 12_000L,
                                    ),
                                ),
                        ).right()
                }
            val integrationRepo =
                TrackingExternalIntegrationRepo(
                    ExternalIntegrationRecord(
                        id = "int-seerr",
                        integrationType = IntegrationType.SEERR,
                        baseUrl = "http://seerr.local",
                        configJson = """{"externalUrl":"https://seerr.example.com","showExternalUrlToViewers":false}""",
                        enabled = true,
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                )
            val resolver =
                MediaSeerrContextResolver(
                    externalIntegrationRepository = integrationRepo,
                    mediaRequestRepository = unifiedRepo,
                    canonicalRequestSourceRegistry = activeSourceRegistry(listOf(siloProvider, seerrProvider)),
                    userRepository = resolverUserRepo(emptyList()),
                    authAccountRepository =
                        resolverAuthAccountRepo(
                            profiles = mapOf("acc-alice" to AuthAccountProfileRecord("acc-alice", "alice", "Alice Prime")),
                        ),
                    seerrIntegrationEnabled = true,
                )

            val movie =
                MediaItemDetails(
                    ratingKey = "m-1",
                    mediaType = MediaType.MOVIE,
                    title = "Dune: Part Two",
                    externalGuids = listOf("tmdb://693134"),
                )

            // Admin sees all 3 requests with provider names and deep links
            val adminCtx = resolver.resolveForLive(RESOLVER_ADMIN, "srv-plex", movie, "m-1").shouldNotBeNull()
            adminCtx.seerrUrl shouldBe "https://seerr.example.com/movie/693134"
            adminCtx.requests shouldHaveSize 3
            adminCtx.requests[0].sourceDisplayName shouldBe "Home Silo"
            adminCtx.requests[0].externalUrl shouldBe "https://silo.example.com/requests/uuid-1"
            adminCtx.requests[0].requesterDisplayName shouldBe "Alice Prime"
            adminCtx.requests[0].requestStatus shouldBe ExternalRequestStatus.APPROVED
            adminCtx.requests[1].requestStatus shouldBe ExternalRequestStatus.PENDING
            adminCtx.requests[2].requestStatus shouldBe ExternalRequestStatus.DECLINED
            adminCtx.requests[2].mediaStatus shouldBe ExternalMediaAvailabilityStatus.DELETED

            // Alice (USER) sees only her own Silo request (no external URLs when viewer toggles are off)
            val aliceCtx = resolver.resolveForLive(RESOLVER_VIEWER_ALICE, "srv-plex", movie, "m-1").shouldNotBeNull()
            aliceCtx.seerrUrl.shouldBeNull()
            aliceCtx.requests shouldHaveSize 1
            aliceCtx.requests[0].id shouldBe "silo-srv-silo-uuid-1"
            aliceCtx.requests[0].externalUrl.shouldBeNull()
            aliceCtx.requests[0].miruAccountId.shouldBeNull()
            aliceCtx.requests[0].requestedByViewer shouldBe true

            // Bob (USER) sees his Seerr request without deep link when showExternalUrlToViewers=false
            val bobHidden = resolver.resolveForLive(RESOLVER_VIEWER_BOB, "srv-plex", movie, "m-1").shouldNotBeNull()
            bobHidden.seerrUrl.shouldBeNull()
            bobHidden.requests.single().externalUrl.shouldBeNull()

            // Enable viewer URL toggles for both Silo and Seerr
            integrationRepo.record =
                integrationRepo.record!!.copy(
                    configJson = """{"externalUrl":"https://seerr.example.com","showExternalUrlToViewers":true}""",
                )
            coEvery { unifiedRepo.findAllSourceSettings() } returns
                listOf(
                    MediaRequestSourceSettingsRecord(
                        sourceType = "silo",
                        sourceInstanceId = "srv-silo",
                        serverId = "srv-silo",
                        syncEnabled = true,
                        allowTriage = true,
                        showExternalUrlToViewers = true,
                        updatedAtMs = 2_000L,
                    ),
                ).right()

            val aliceWithLink = resolver.resolveForLive(RESOLVER_VIEWER_ALICE, "srv-plex", movie, "m-1").shouldNotBeNull()
            aliceWithLink.seerrUrl shouldBe "https://seerr.example.com/movie/693134"
            aliceWithLink.requests.single().externalUrl shouldBe "https://silo.example.com/requests/uuid-1"

            val bobCtx = resolver.resolveForLive(RESOLVER_VIEWER_BOB, "srv-plex", movie, "m-1").shouldNotBeNull()
            bobCtx.requests shouldHaveSize 1
            bobCtx.requests[0].externalUrl shouldBe "https://seerr.example.com/movie/693134"

            // Blank Seerr externalUrl never falls back to internal baseUrl even for ADMIN
            integrationRepo.record = integrationRepo.record!!.copy(configJson = "{}")
            val adminNoExtUrl = resolver.resolveForLive(RESOLVER_ADMIN, "srv-plex", movie, "m-1").shouldNotBeNull()
            adminNoExtUrl.seerrUrl.shouldBeNull()
            adminNoExtUrl.requests shouldHaveSize 3
        }
    })
