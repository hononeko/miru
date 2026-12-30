package app.hononeko.miru.adapter

import app.hononeko.miru.domain.error.MiruError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.funSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpStatusCode

/**
 * Shared Kotest contract suite run against every [MediaServerAdapter] implementation
 * (mirroring `RepositoryContractSpec` for SQLite/PostgreSQL parity).
 */
object MediaServerAdapterContractSpec {
    interface Harness {
        val expectedServerType: String
        val secretToken: String
        val moviesSectionKey: String
        val showsSectionKey: String
        val movieRatingKey: String
        val episodeRatingKey: String
        val seasonRatingKey: String
        val showRatingKey: String
        val terminateSessionId: String
        val musicSectionKey: String get() = moviesSectionKey
        val artistRatingKey: String get() = showRatingKey
        val albumRatingKey: String get() = seasonRatingKey
        val trackRatingKey: String get() = movieRatingKey
        val expectedCapabilities: MediaServerCapabilities get() = MediaServerCapabilities.FULL
        val supportsPlatformIdentity: Boolean get() = true
        val supportsSingleRequestHealthCheck: Boolean get() = true
        val supportsVodTranscodeTelemetry: Boolean get() = true
        val supportsMusicHierarchy: Boolean get() = true
        val supportsExactTotalCount: Boolean get() = true
        val supportsStandaloneSeasons: Boolean get() = true
        val supportsShowCounts: Boolean get() = true
        val mapsHttp403ToForbidden: Boolean get() = false

        fun assertAuthHeader(request: HttpRequestData)

        fun assertRecentItemsQueryParams(request: HttpRequestData)

        fun createHealthyAdapter(): Pair<MediaServerAdapter, () -> List<HttpRequestData>>

        fun createEmptySessionsAdapter(): MediaServerAdapter

        fun createMissingParentDetailsAdapter(): MediaServerAdapter

        fun createStatusErrorAdapter(status: HttpStatusCode): MediaServerAdapter

        fun createMalformedJsonAdapter(): MediaServerAdapter

        fun createIoErrorAdapter(messageWithSecret: String): MediaServerAdapter
    }

    fun tests(
        label: String,
        harness: Harness,
    ) = funSpec {
        include(healthAndSessionsContract(label, harness))
        include(usersAndLibrariesContract(label, harness))
        include(cursorPaginationContract(label, harness))
        include(detailsArtworkAndTerminationContract(label, harness))
        include(historyExportContract(label, harness))
        include(errorMappingContract(label, harness))
    }

    private fun healthAndSessionsContract(
        label: String,
        harness: Harness,
    ) = funSpec {
        test("[$label] reports serverType, capabilities, checkHealth identity, auth header, and never leaks secret in URLs") {
            val (adapter, recorded) = harness.createHealthyAdapter()
            adapter.serverType shouldBe harness.expectedServerType
            adapter.capabilities shouldBe harness.expectedCapabilities

            val identity = adapter.checkHealth().shouldBeRight()
            identity.machineIdentifier.isNotBlank() shouldBe true
            identity.friendlyName.isNotBlank() shouldBe true
            identity.version.isNotBlank() shouldBe true
            if (harness.supportsPlatformIdentity) {
                identity.platform shouldBe "Linux"
            }

            val requests = recorded()
            if (harness.supportsSingleRequestHealthCheck) {
                requests shouldHaveSize 1
            } else {
                (requests.isNotEmpty()) shouldBe true
            }
            requests.forEach { req ->
                harness.assertAuthHeader(req)
                req.url.toString() shouldNotContain harness.secretToken
            }
        }

        test("[$label] fetchActiveSessions maps supported media types and playback technical metadata") {
            val (adapter, recorded) = harness.createHealthyAdapter()
            val sessions = adapter.fetchActiveSessions().shouldBeRight()
            val supportedTypes = harness.expectedCapabilities.supportedMediaTypes
            val expectedCount =
                listOf(
                    MediaType.MOVIE,
                    MediaType.EPISODE,
                    MediaType.CLIP,
                    MediaType.TRACK,
                    MediaType.LIVE_TV,
                ).count { it in supportedTypes }
            sessions shouldHaveSize expectedCount

            if (MediaType.MOVIE in supportedTypes) {
                val directPlay = sessions.first { it.media.mediaType == MediaType.MOVIE }
                directPlay.state shouldBe PlaybackState.PLAYING
                directPlay.viewOffsetMs shouldBe 120_000L
                directPlay.media.title shouldBe "Dune"
                directPlay.media.durationMs shouldBe 9_300_000L
                directPlay.player.location shouldBe StreamLocation.LAN
                directPlay.player.isLocal shouldBe true
                if (harness.supportsVodTranscodeTelemetry) {
                    directPlay.technical.decision shouldBe StreamDecision.DIRECT_PLAY
                    directPlay.technical.videoResolution shouldBe "4k"
                    directPlay.technical.isHwTranscode shouldBe false
                }
            }

            if (MediaType.EPISODE in supportedTypes) {
                val transcode = sessions.first { it.media.mediaType == MediaType.EPISODE }
                transcode.media.grandparentTitle shouldBe "Severance"
                transcode.media.parentIndex shouldBe 1
                transcode.media.index shouldBe 1
                transcode.player.location shouldBe StreamLocation.WAN
                transcode.player.isLocal shouldBe false
                if (harness.supportsVodTranscodeTelemetry) {
                    transcode.state shouldBe PlaybackState.PAUSED
                    transcode.media.parentTitle shouldBe "Season 1"
                    transcode.technical.decision shouldBe StreamDecision.TRANSCODE
                    transcode.technical.videoDecision shouldBe StreamDecision.TRANSCODE
                    transcode.technical.audioDecision shouldBe StreamDecision.TRANSCODE
                    transcode.technical.isHwTranscode shouldBe true
                    transcode.technical.transcodeVideoCodec shouldBe "h264"
                    transcode.technical.transcodeAudioCodec shouldBe "aac"
                    transcode.technical.subtitleDecision shouldBe "burn"
                }
            }

            if (MediaType.CLIP in supportedTypes) {
                val directStream = sessions.first { it.technical.decision == StreamDecision.DIRECT_STREAM }
                directStream.media.title shouldBe "Remux Clip"
            }

            if (MediaType.TRACK in supportedTypes) {
                val track = sessions.first { it.media.mediaType == MediaType.TRACK }
                track.media.title shouldBe "Time"
                if (harness.supportsMusicHierarchy) {
                    track.media.parentTitle shouldBe "Inception OST"
                    track.media.grandparentTitle shouldBe "Hans Zimmer"
                }
            }

            if (MediaType.LIVE_TV in supportedTypes) {
                val liveTv = sessions.first { it.media.mediaType == MediaType.LIVE_TV }
                liveTv.media.title shouldBe "Evening News"
            }

            recorded().forEach { req ->
                harness.assertAuthHeader(req)
                req.url.toString() shouldNotContain harness.secretToken
            }
        }

        test("[$label] fetchActiveSessions returns empty list when no active playback exists") {
            val adapter = harness.createEmptySessionsAdapter()
            adapter.fetchActiveSessions().shouldBeRight().shouldBeEmpty()
        }

        test("[$label] typed capability facets match declared MediaServerCapabilities") {
            val (adapter, _) = harness.createHealthyAdapter()
            val caps = adapter.capabilities
            caps shouldBe harness.expectedCapabilities

            (adapter.libraryCatalog != null) shouldBe caps.supportsLibraries
            (adapter.userRoster != null) shouldBe caps.supportsUserRoster
            (adapter.sessionControl != null) shouldBe caps.supportsTermination
            (adapter.mediaDetails != null) shouldBe caps.supportsMediaDetails
            (adapter.historyExport != null) shouldBe (caps.historyExportMode != HistoryExportMode.NONE)
            (adapter.imageScaling != null) shouldBe caps.serverSideImageScaling
            (adapter.realtimeEvents != null) shouldBe caps.supportsRealtime
            (adapter.mediaRequests != null) shouldBe caps.supportsMediaRequests
            (adapter.mediaIssues != null) shouldBe caps.supportsReportedIssues
        }
    }

    private fun usersAndLibrariesContract(
        label: String,
        harness: Harness,
    ) = funSpec {
        val caps = harness.expectedCapabilities
        if (caps.supportsUserRoster) {
            test("[$label] fetchUsers and optional fetchUserLibraryAccess return admin and scoped non-admin users") {
                val (adapter, _) = harness.createHealthyAdapter()

                val users = adapter.userRoster.shouldNotBeNull().fetchUsers().shouldBeRight()
                users shouldHaveSize 2
                val admin = users.first { it.isAdmin }
                val viewer = users.first { !it.isAdmin }
                admin.username shouldBe "alice"
                viewer.username shouldBe "bob"

                if (caps.supportsLibraryAccess) {
                    val access = adapter.libraryCatalog.shouldNotBeNull().fetchUserLibraryAccess().shouldBeRight()
                    val adminAccess = access.first { it.externalUserId == admin.externalId }
                    val viewerAccess = access.first { it.externalUserId == viewer.externalId }
                    adminAccess.allLibraries shouldBe true
                    viewerAccess.allLibraries shouldBe false
                    viewerAccess.sectionKeys shouldBe setOf(harness.moviesSectionKey)
                }
            }
        }

        if (caps.supportsLibraries) {
            val isMusicOnly = MediaType.MOVIE !in caps.supportedMediaTypes && MediaType.ARTIST in caps.supportedMediaTypes
            test("[$label] fetchLibrarySections, fetchLibraryCount, and fetchLibraryItems validate inputs and paginate") {
                val (adapter, recorded) = harness.createHealthyAdapter()
                val catalog = adapter.libraryCatalog.shouldNotBeNull()

                val sections = catalog.fetchLibrarySections().shouldBeRight()
                if (isMusicOnly) {
                    sections.map { it.type } shouldContain LibrarySectionType.ARTIST
                    catalog.fetchLibraryCount(harness.musicSectionKey, itemType = LibraryItemType.ALBUM).shouldBeRight() shouldBe 2
                    val page =
                        catalog
                            .fetchLibraryItems(harness.musicSectionKey, start = 0, size = 2, itemType = LibraryItemType.ALBUM)
                            .shouldBeRight()
                    page.offset shouldBe 0
                    page.items shouldHaveSize 2
                    page.items.first().mediaType shouldBe MediaType.ALBUM
                    page.items.first().grandparentTitle shouldBe "Hans Zimmer"
                } else {
                    sections.map { it.type } shouldContainAll
                        listOf(LibrarySectionType.MOVIE, LibrarySectionType.SHOW, LibrarySectionType.ARTIST, LibrarySectionType.PHOTO)

                    catalog.fetchLibraryCount(harness.showsSectionKey, itemType = LibraryItemType.EPISODE).shouldBeRight() shouldBe 25
                    val page =
                        catalog
                            .fetchLibraryItems(harness.showsSectionKey, start = 5, size = 2, itemType = LibraryItemType.EPISODE)
                            .shouldBeRight()
                    if (harness.supportsExactTotalCount) {
                        page.totalSize shouldBe 25
                        page.items shouldHaveSize 1
                    } else {
                        (page.totalSize >= 6) shouldBe true
                        page.items shouldHaveSize 2
                    }
                    page.offset shouldBe 5
                    val firstItem = page.items.first()
                    firstItem.mediaType shouldBe MediaType.EPISODE
                    firstItem.grandparentTitle shouldBe "Severance"
                    firstItem.fileSizeBytes shouldBe 500_000_000L
                }

                val targetSection = if (isMusicOnly) harness.musicSectionKey else harness.showsSectionKey
                val callsBeforeValidation = recorded().size
                catalog.fetchLibraryCount("", itemType = null).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                catalog.fetchLibraryCount("../bad", itemType = null).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                catalog.fetchLibraryItems(targetSection, start = -1, size = 10)
                    .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                catalog.fetchLibraryItems(targetSection, start = 0, size = 0)
                    .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                recorded().size shouldBe callsBeforeValidation
            }

            test("[$label] fetchRecentLibraryItems sends newest-first sort query parameters and validates pagination inputs") {
                val (adapter, recorded) = harness.createHealthyAdapter()
                val catalog = adapter.libraryCatalog.shouldNotBeNull()
                val targetSection = if (isMusicOnly) harness.musicSectionKey else harness.showsSectionKey

                if (isMusicOnly) {
                    val recentPage =
                        catalog
                            .fetchRecentLibraryItems(targetSection, start = 0, size = 2, itemType = LibraryItemType.ALBUM)
                            .shouldBeRight()
                    recentPage.offset shouldBe 0
                    recentPage.items.first().mediaType shouldBe MediaType.ALBUM
                } else {
                    val recentPage =
                        catalog
                            .fetchRecentLibraryItems(targetSection, start = 5, size = 2, itemType = LibraryItemType.EPISODE)
                            .shouldBeRight()
                    if (harness.supportsExactTotalCount) {
                        recentPage.totalSize shouldBe 25
                        recentPage.items shouldHaveSize 1
                    } else {
                        (recentPage.totalSize >= 6) shouldBe true
                        recentPage.items shouldHaveSize 2
                    }
                    recentPage.offset shouldBe 5
                    recentPage.items.first().mediaType shouldBe MediaType.EPISODE
                }

                val request = recorded().last()
                harness.assertAuthHeader(request)
                harness.assertRecentItemsQueryParams(request)

                val callsBeforeBad = recorded().size
                catalog.fetchRecentLibraryItems("", start = 0, size = 10)
                    .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                catalog.fetchRecentLibraryItems(targetSection, start = -1, size = 10)
                    .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                catalog.fetchRecentLibraryItems(targetSection, start = 0, size = 0)
                    .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                recorded().size shouldBe callsBeforeBad
            }
        }
    }

    private fun cursorPaginationContract(
        label: String,
        harness: Harness,
    ) = funSpec {
        val caps = harness.expectedCapabilities
        if (caps.supportsLibraries) {
            val isMusicOnly = MediaType.MOVIE !in caps.supportedMediaTypes && MediaType.ARTIST in caps.supportedMediaTypes
            test("[$label] fetchLibraryItemsPage and fetchRecentLibraryItemsPage validate opaque cursors and match totalSize contract") {
                val (adapter, recorded) = harness.createHealthyAdapter()
                val catalog = adapter.libraryCatalog.shouldNotBeNull()
                val targetSection = if (isMusicOnly) harness.musicSectionKey else harness.showsSectionKey
                val itemType = if (isMusicOnly) LibraryItemType.ALBUM else LibraryItemType.EPISODE

                val page = catalog.fetchLibraryItemsPage(targetSection, cursor = null, size = 2, itemType = itemType).shouldBeRight()
                page.items.isNotEmpty() shouldBe true
                when {
                    !harness.supportsExactTotalCount -> page.totalSize.shouldBeNull()
                    isMusicOnly -> (page.totalSize.shouldNotBeNull() >= page.items.size) shouldBe true
                    else -> page.totalSize shouldBe 25
                }

                val recentPage =
                    catalog.fetchRecentLibraryItemsPage(targetSection, cursor = null, size = 2, itemType = itemType).shouldBeRight()
                recentPage.items.isNotEmpty() shouldBe true
                if (!harness.supportsExactTotalCount) {
                    recentPage.totalSize.shouldBeNull()
                }

                val callsBeforeBad = recorded().size
                catalog.fetchLibraryItemsPage("", cursor = null, size = 10)
                    .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                catalog.fetchLibraryItemsPage(targetSection, cursor = "not-a-valid-cursor", size = 10)
                    .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                catalog.fetchLibraryItemsPage(targetSection, cursor = null, size = 0)
                    .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                catalog.fetchRecentLibraryItemsPage(targetSection, cursor = "not-a-valid-cursor", size = 10)
                    .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                recorded().size shouldBe callsBeforeBad
            }
        }
    }

    private fun detailsArtworkAndTerminationContract(
        label: String,
        harness: Harness,
    ) = funSpec {
        val caps = harness.expectedCapabilities
        if (caps.supportsLibraries) {
            val isMusicOnly = MediaType.MOVIE !in caps.supportedMediaTypes && MediaType.ARTIST in caps.supportedMediaTypes
            test("[$label] fetchMediaDetails and fetchMediaSectionKey resolve supported item types and reject bad keys") {
                val (adapter, _) = harness.createHealthyAdapter()
                val details = adapter.mediaDetails.shouldNotBeNull()

                if (isMusicOnly) {
                    val artist = details.fetchMediaDetails(harness.artistRatingKey).shouldBeRight()
                    artist.mediaType shouldBe MediaType.ARTIST
                    artist.title shouldBe "Hans Zimmer"

                    val album = details.fetchMediaDetails(harness.albumRatingKey).shouldBeRight()
                    album.mediaType shouldBe MediaType.ALBUM
                    album.title shouldBe "Inception OST"
                    album.genres shouldContain "Soundtrack"

                    val track = details.fetchMediaDetails(harness.trackRatingKey).shouldBeRight()
                    track.mediaType shouldBe MediaType.TRACK
                    track.title shouldBe "Time"
                    track.technical.shouldNotBeNull().audioCodec shouldBe "flac"

                    details.fetchMediaSectionKey(harness.trackRatingKey).shouldBeRight() shouldBe harness.musicSectionKey
                } else {
                    val movie = details.fetchMediaDetails(harness.movieRatingKey).shouldBeRight()
                    movie.mediaType shouldBe MediaType.MOVIE
                    movie.title shouldBe "Dune"
                    movie.librarySectionId shouldBe harness.moviesSectionKey
                    movie.genres shouldContain "Sci-Fi"
                    movie.directors shouldContain "Denis Villeneuve"
                    movie.technical.shouldNotBeNull().videoCodec shouldBe "hevc"

                    val episode = details.fetchMediaDetails(harness.episodeRatingKey).shouldBeRight()
                    episode.mediaType shouldBe MediaType.EPISODE
                    episode.librarySectionId shouldBe harness.showsSectionKey
                    episode.series.shouldNotBeNull().title shouldBe "Severance"
                    val episodeSeason = episode.season.shouldNotBeNull()
                    episodeSeason.seasonIndex shouldBe 1
                    episodeSeason.currentEpisodeIndex shouldBe 1

                    if (harness.supportsStandaloneSeasons) {
                        val season = details.fetchMediaDetails(harness.seasonRatingKey).shouldBeRight()
                        season.mediaType shouldBe MediaType.SEASON
                        season.series.shouldNotBeNull().title shouldBe "Severance"
                        season.season.shouldNotBeNull().currentEpisodeIndex.shouldBeNull()
                    }

                    val show = details.fetchMediaDetails(harness.showRatingKey).shouldBeRight()
                    show.mediaType shouldBe MediaType.SHOW
                    val showSeries = show.series.shouldNotBeNull()
                    if (harness.supportsShowCounts) {
                        showSeries.seasonCount shouldBe 2
                        show.viewedLeafCount shouldBe 15
                    }

                    details.fetchMediaSectionKey(harness.episodeRatingKey).shouldBeRight() shouldBe harness.showsSectionKey

                    val fallbackAdapter = harness.createMissingParentDetailsAdapter()
                    val degraded =
                        fallbackAdapter.mediaDetails
                            .shouldNotBeNull()
                            .fetchMediaDetails(harness.episodeRatingKey)
                            .shouldBeRight()
                    degraded.mediaType shouldBe MediaType.EPISODE
                    degraded.series.shouldNotBeNull().title shouldBe "Severance"
                    degraded.season.shouldNotBeNull().title shouldBe "Season 1"
                }

                details.fetchMediaDetails("../escape").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                details.fetchMediaSectionKey("bad/key").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            }

            test("[$label] mediaArtworkPath and fetchArtwork enforce SSRF/traversal validation and return image bytes") {
                val (adapter, recorded) = harness.createHealthyAdapter()
                val artworkTargetKey = if (isMusicOnly) harness.trackRatingKey else harness.movieRatingKey

                val thumbPath = adapter.mediaArtworkPath(artworkTargetKey, isBackdrop = false).shouldNotBeNull()
                val artPath = adapter.mediaArtworkPath(artworkTargetKey, isBackdrop = true).shouldNotBeNull()
                thumbPath.startsWith("/") shouldBe true
                artPath.startsWith("/") shouldBe true
                (thumbPath != artPath) shouldBe true

                val artwork = adapter.fetchArtwork(thumbPath, width = 320, height = 480).shouldBeRight()
                artwork.bytes shouldBe byteArrayOf(1, 2, 3, 4)
                artwork.contentType shouldBe "image/png"

                val callsBeforeBad = recorded().size
                listOf(
                    "",
                    "   ",
                    "http://evil.example/img.png",
                    "//evil.example/img.png",
                    "/Items/../etc/passwd",
                    "/Items/%2e%2e/secret",
                    "/Items\\evil",
                    "/Items/a\nb",
                ).forEach { badPath ->
                    adapter.fetchArtwork(badPath).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                }
                adapter.fetchArtwork(thumbPath, width = 0).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                adapter.fetchArtwork(thumbPath, height = -10).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                recorded().size shouldBe callsBeforeBad
            }
        }

        if (caps.supportsTermination) {
            test("[$label] terminateSession trims valid parameters and rejects invalid sessionId or reason without HTTP calls") {
                val (adapter, recorded) = harness.createHealthyAdapter()
                val control = adapter.sessionControl.shouldNotBeNull()

                val callsBeforeBad = recorded().size
                control.terminateSession("   ", "Maintenance").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                control.terminateSession("x".repeat(257), "Maintenance").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                control.terminateSession("bad\nid", "Maintenance").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                control.terminateSession(harness.terminateSessionId, "bad\rreason")
                    .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                control.terminateSession(harness.terminateSessionId, "r".repeat(501))
                    .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                recorded().size shouldBe callsBeforeBad

                control.terminateSession(" ${harness.terminateSessionId} ", "  Stopping stream  ").shouldBeRight()
                (recorded().size > callsBeforeBad) shouldBe true
            }
        } else {
            test("[$label] sessionControl facet is null when supportsTermination is false") {
                val (adapter, _) = harness.createHealthyAdapter()
                adapter.sessionControl.shouldBeNull()
            }
        }
    }

    private fun historyExportContract(
        label: String,
        harness: Harness,
    ) = funSpec {
        val mode = harness.expectedCapabilities.historyExportMode
        if (mode != HistoryExportMode.NONE) {
            test("[$label] fetchPlaybackHistory validates cursor/pageSize and returns normalized history entries") {
                val (adapter, recorded) = harness.createHealthyAdapter()
                val historyExport = adapter.historyExport.shouldNotBeNull()

                val callsBeforeBad = recorded().size
                historyExport.fetchPlaybackHistory(pageSize = 0).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                historyExport.fetchPlaybackHistory(cursor = "not-a-valid-cursor")
                    .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                recorded().size shouldBe callsBeforeBad

                val page = historyExport.fetchPlaybackHistory(cursor = null, pageSize = 50).shouldBeRight()
                page.items.isNotEmpty() shouldBe true
                val first = page.items.first()
                first.userExternalId.isNotBlank() shouldBe true
                first.media.ratingKey.isNotBlank() shouldBe true
                first.media.title.isNotBlank() shouldBe true
                (first.media.mediaType in setOf(MediaType.MOVIE, MediaType.EPISODE, MediaType.TRACK)) shouldBe true

                recorded().forEach { req ->
                    harness.assertAuthHeader(req)
                    req.url.toString() shouldNotContain harness.secretToken
                }
            }
        } else {
            test("[$label] historyExport facet is null when historyExportMode is NONE") {
                val (adapter, _) = harness.createHealthyAdapter()
                adapter.historyExport.shouldBeNull()
            }
        }
    }

    private fun errorMappingContract(
        label: String,
        harness: Harness,
    ) = funSpec {
        val caps = harness.expectedCapabilities
        test("[$label] maps 401/403 to UpstreamAuthError, 404 to NotFound, 5xx/malformed/IOException to UpstreamUnavailable") {
            val unauthorized = harness.createStatusErrorAdapter(HttpStatusCode.Unauthorized)
            val err401 = unauthorized.checkHealth().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            err401.provider shouldBe harness.expectedServerType

            val forbidden = harness.createStatusErrorAdapter(HttpStatusCode.Forbidden)
            if (harness.mapsHttp403ToForbidden) {
                forbidden.fetchActiveSessions().shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            } else {
                val err403 = forbidden.fetchActiveSessions().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                err403.provider shouldBe harness.expectedServerType
            }

            if (caps.supportsLibraries) {
                val notFoundKey =
                    if (MediaType.MOVIE !in caps.supportedMediaTypes && MediaType.ARTIST in caps.supportedMediaTypes) {
                        harness.trackRatingKey
                    } else {
                        harness.movieRatingKey
                    }
                val notFound = harness.createStatusErrorAdapter(HttpStatusCode.NotFound)
                notFound.mediaDetails.shouldNotBeNull().fetchMediaDetails(notFoundKey).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.NotFound>()
            }

            val serverError = harness.createStatusErrorAdapter(HttpStatusCode.ServiceUnavailable)
            val err503 =
                if (caps.supportsLibraries) {
                    serverError.libraryCatalog.shouldNotBeNull().fetchLibrarySections()
                } else {
                    serverError.fetchActiveSessions()
                }.shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            err503.provider shouldBe harness.expectedServerType

            val malformed = harness.createMalformedJsonAdapter()
            val malformedErr =
                if (caps.supportsUserRoster) {
                    malformed.userRoster.shouldNotBeNull().fetchUsers()
                } else {
                    malformed.fetchActiveSessions()
                }.shouldBeLeft()
            malformedErr.shouldBeInstanceOf<MiruError.UpstreamUnavailable>()

            val ioError = harness.createIoErrorAdapter("Upstream connection failed token=${harness.secretToken}")
            val errIo = ioError.checkHealth().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            errIo.provider shouldBe harness.expectedServerType
            errIo.message shouldNotContain harness.secretToken
        }
    }
}
