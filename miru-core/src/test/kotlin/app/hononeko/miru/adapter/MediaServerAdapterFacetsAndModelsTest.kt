package app.hononeko.miru.adapter

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.toList

private class MinimalCoreOnlyAdapter(
    override val serverType: String = "minimal",
) : MediaServerAdapter {
    override val capabilities: MediaServerCapabilities =
        MediaServerCapabilities(
            supportsLibraries = false,
            supportsLibraryAccess = false,
            supportsUserRoster = false,
            supportsTermination = false,
            supportsRealtime = false,
            supportsDeepLinks = false,
            supportsMediaChildren = false,
            supportsMediaDetails = false,
            supportsPlaybackProgress = false,
            supportsUserIdentity = false,
            serverSideImageScaling = false,
            historyExportMode = HistoryExportMode.NONE,
            supportedMediaTypes = MediaServerCapabilities.LIVE_TV_MEDIA_TYPES,
        )

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        ServerIdentity("min-1", "Minimal", "1.0").right()

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
        emptyList<ActiveStreamSnapshot>().right()

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = ArtworkData(byteArrayOf(1, 2), "image/png").right()

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = null
}

private class FullFacetStubAdapter(
    override val scaleMode: ImageScaleMode = ImageScaleMode.NATIVE_DIMENSIONS,
) : FullMediaServerAdapter {
    override val serverType: String = "full"
    override val capabilities: MediaServerCapabilities =
        MediaServerCapabilities.FULL.copy(historyExportMode = HistoryExportMode.PER_PLAY_LOG)

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        ServerIdentity("full-1", "Full", "2.0").right()

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
        emptyList<ActiveStreamSnapshot>().right()

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = ArtworkData(byteArrayOf(3, 4), "image/jpeg").right()

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String = "/img/$ratingKey"

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> =
        listOf(LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE)).right()

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> = 5.right()

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> = LibraryItemsPage(0, start, emptyList()).right()

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> =
        listOf(MediaUser("u1", "alice", "Alice")).right()

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> = Unit.right()

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
        MediaItemDetails(ratingKey, MediaType.MOVIE, "Dune", librarySectionId = "1").right()

    override suspend fun fetchPlaybackHistory(
        cursor: String?,
        pageSize: Int,
        sinceMs: Long?,
        excludedSectionKeys: Set<String>,
        allowedExternalUserIds: Set<String>?,
    ): Either<MiruError, MediaServerHistoryPage> = MediaServerHistoryPage(emptyList()).right()

    override fun events(): Flow<MediaServerEvent> = emptyFlow()
}

class MediaServerAdapterFacetsAndModelsTest :
    FunSpec({
        test("core-only MediaServerAdapter exposes null optional facets and compatibility bridge returns typed fallbacks") {
            val adapter: MediaServerAdapter = MinimalCoreOnlyAdapter()

            adapter.libraryCatalog.shouldBeNull()
            adapter.userRoster.shouldBeNull()
            adapter.sessionControl.shouldBeNull()
            adapter.mediaDetails.shouldBeNull()
            adapter.historyExport.shouldBeNull()
            adapter.imageScaling.shouldBeNull()
            adapter.realtimeEvents.shouldBeNull()

            adapter
                .fetchUsers()
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .reason shouldBe UpstreamFailureReason.UNSUPPORTED_CAPABILITY
            adapter
                .fetchUserRoster()
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .reason shouldBe UpstreamFailureReason.UNSUPPORTED_CAPABILITY
            adapter.fetchUserLibraryAccess().shouldBeRight().shouldBeEmpty()
            adapter
                .fetchLibrarySections()
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .reason shouldBe UpstreamFailureReason.UNSUPPORTED_CAPABILITY
            adapter
                .fetchLibraryCount("1")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .reason shouldBe UpstreamFailureReason.UNSUPPORTED_CAPABILITY
            adapter
                .fetchLibraryItems("1")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .reason shouldBe UpstreamFailureReason.UNSUPPORTED_CAPABILITY
            adapter
                .fetchRecentLibraryItems("1")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .reason shouldBe UpstreamFailureReason.UNSUPPORTED_CAPABILITY
            adapter.fetchMediaDetails("rk-1").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            adapter
                .fetchMediaChildren("rk-1", allLeaves = false)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .reason shouldBe UpstreamFailureReason.UNSUPPORTED_CAPABILITY
            adapter.fetchMediaSectionKey("rk-1").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            adapter
                .fetchScaledImage("/img/1", 256)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .reason shouldBe UpstreamFailureReason.UNSUPPORTED_CAPABILITY
            adapter.terminateSession("s-1", "reason").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
            adapter
                .probePlaybackHistoryAvailability()
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .reason shouldBe UpstreamFailureReason.UNSUPPORTED_CAPABILITY
            adapter
                .fetchPlaybackHistory()
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .reason shouldBe UpstreamFailureReason.UNSUPPORTED_CAPABILITY
            adapter.events().toList().shouldBeEmpty()
        }

        test("DelegatingMediaServerAdapter exposes NOT_CONFIGURED when unconfigured and dynamically switches facets on reload") {
            val restrictedDefaults = MinimalCoreOnlyAdapter().capabilities
            val restrictedUnconfigured =
                DelegatingMediaServerAdapter(serverType = "dispatcharr", defaultCapabilities = restrictedDefaults)
            restrictedUnconfigured.isConfigured().shouldBeFalse()
            restrictedUnconfigured.libraryCatalog.shouldBeNull()
            restrictedUnconfigured.userRoster.shouldBeNull()
            restrictedUnconfigured.sessionControl.shouldBeNull()
            restrictedUnconfigured.mediaDetails.shouldBeNull()
            restrictedUnconfigured.historyExport.shouldBeNull()
            restrictedUnconfigured.imageScaling.shouldBeNull()
            restrictedUnconfigured.realtimeEvents.shouldBeNull()

            val fullUnconfigured =
                DelegatingMediaServerAdapter(
                    serverType = "plex",
                    defaultCapabilities = MediaServerCapabilities.FULL.copy(historyExportMode = HistoryExportMode.PER_PLAY_LOG),
                )
            fullUnconfigured.isConfigured().shouldBeFalse()
            fullUnconfigured
                .checkHealth()
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .isNotConfigured
                .shouldBeTrue()
            fullUnconfigured.libraryCatalog.shouldNotBeNull().fetchLibrarySections()
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .isNotConfigured
                .shouldBeTrue()
            fullUnconfigured.userRoster.shouldNotBeNull().fetchUsers()
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .isNotConfigured
                .shouldBeTrue()
            fullUnconfigured.sessionControl.shouldNotBeNull().terminateSession("s", "r")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .isNotConfigured
                .shouldBeTrue()
            fullUnconfigured.mediaDetails.shouldNotBeNull().fetchMediaDetails("1")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .isNotConfigured
                .shouldBeTrue()
            fullUnconfigured.historyExport.shouldNotBeNull().fetchPlaybackHistory()
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .isNotConfigured
                .shouldBeTrue()
            fullUnconfigured.realtimeEvents.shouldNotBeNull()

            // Attach full delegate -> all 7 facets active
            val fullDelegate = FullFacetStubAdapter(scaleMode = ImageScaleMode.NATIVE_DIMENSIONS)
            fullUnconfigured.setDelegate(fullDelegate)
            fullUnconfigured.isConfigured().shouldBeTrue()
            fullUnconfigured.libraryCatalog.shouldNotBeNull()
            fullUnconfigured.userRoster.shouldNotBeNull()
            fullUnconfigured.sessionControl.shouldNotBeNull()
            fullUnconfigured.mediaDetails.shouldNotBeNull()
            fullUnconfigured.historyExport.shouldNotBeNull()
            val scaling = fullUnconfigured.imageScaling.shouldNotBeNull()
            scaling.scaleMode shouldBe ImageScaleMode.NATIVE_DIMENSIONS
            scaling.supportsArbitrarySourceScaling.shouldBeFalse()
            scaling
                .fetchScaledImage("/x", 256)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .reason shouldBe UpstreamFailureReason.UNSUPPORTED_CAPABILITY
            fullUnconfigured.realtimeEvents.shouldNotBeNull()

            // Hot-swap delegate to minimal core-only adapter -> all 7 facets flip to null
            fullUnconfigured.setDelegate(MinimalCoreOnlyAdapter())
            fullUnconfigured.libraryCatalog.shouldBeNull()
            fullUnconfigured.userRoster.shouldBeNull()
            fullUnconfigured.sessionControl.shouldBeNull()
            fullUnconfigured.mediaDetails.shouldBeNull()
            fullUnconfigured.historyExport.shouldBeNull()
            fullUnconfigured.imageScaling.shouldBeNull()
            fullUnconfigured.realtimeEvents.shouldBeNull()
        }

        test("sealed ViewerIdentity distinguishes Authenticated users from AnonymousClient Live TV streams") {
            val auth = ViewerIdentity.Authenticated(externalUserId = "u-42", username = "alice", thumbUrl = "/u/42")
            auth.storageExternalId shouldBe "u-42"
            auth.displayName shouldBe "alice"
            val authUser = StreamUser.fromIdentity(auth)
            authUser.isAnonymous.shouldBeFalse()
            authUser.identity shouldBe auth

            val anon = ViewerIdentity.fromClientProduct("TiviMate 4.7 (Android TV)")
            anon.clientKey shouldBe "tivimate_4_7_android_tv"
            anon.storageExternalId shouldBe "client:tivimate_4_7_android_tv"
            anon.displayLabel shouldBe "TiviMate 4.7 (Android TV)"
            ViewerIdentity.isAnonymousStorageId(anon.storageExternalId).shouldBeTrue()
            ViewerIdentity.isAnonymousStorageId("u-42").shouldBeFalse()

            val anonUser = StreamUser.fromIdentity(anon)
            anonUser.isAnonymous.shouldBeTrue()
            anonUser.identity shouldBe anon

            val blankAnon = ViewerIdentity.fromClientProduct("   ")
            blankAnon.clientKey shouldBe "iptv_client"
            blankAnon.storageExternalId shouldBe "client:iptv_client"

            val legacyConstructedAnon = StreamUser(externalId = "client:vlc", username = "VLC")
            legacyConstructedAnon.isAnonymous.shouldBeTrue()
            legacyConstructedAnon.identity.shouldBeInstanceOf<ViewerIdentity.AnonymousClient>().clientKey shouldBe "vlc"

            val snapshot =
                ActiveStreamSnapshot(
                    sessionId = "s-1",
                    sessionKey = "s-1",
                    state = PlaybackState.PLAYING,
                    viewOffsetMs = 0L,
                    media = StreamMedia(ratingKey = "ch-1", mediaType = MediaType.LIVE_TV, title = "News"),
                    user = anonUser,
                    player =
                        StreamPlayer(
                            machineIdentifier = "p-1",
                            product = "TiviMate",
                            location = StreamLocation.LAN,
                            isLocal = true,
                        ),
                    technical = StreamTechnicalInfo(decision = StreamDecision.DIRECT_PLAY),
                )
            snapshot.viewer shouldBe anon
        }

        test("MiruError.UpstreamUnavailable typed failure flags avoid prose string matching") {
            MiruError
                .UpstreamUnavailable("plex", "custom prose", reason = UpstreamFailureReason.NOT_CONFIGURED)
                .isNotConfigured
                .shouldBeTrue()
            MiruError
                .UpstreamUnavailable("plex", "Plex server is not configured", reason = UpstreamFailureReason.UNSPECIFIED)
                .isNotConfigured
                .shouldBeFalse()

            val retryable = setOf(UpstreamFailureReason.PAYLOAD_TOO_LARGE, UpstreamFailureReason.CLIENT_ERROR)
            UpstreamFailureReason.entries.forEach { reason ->
                val error = MiruError.UpstreamUnavailable("plex", "msg", reason = reason)
                error.isResizableFallbackCandidate shouldBe (reason in retryable)
            }
        }
    })
