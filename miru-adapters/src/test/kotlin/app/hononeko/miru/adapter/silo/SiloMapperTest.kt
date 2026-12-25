package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

class SiloMapperTest :
    FunSpec({
        context("mapServerIdentity") {
            test("maps non-blank fields and falls back cleanly for blank identity, version, and branding") {
                val full =
                    SiloMapper.mapServerIdentity(
                        identity = SiloServerIdentityDto(serverId = " srv-123 "),
                        info = SiloSystemInfoDto(serverVersion = " 2.4.0 "),
                        branding = SiloBrandingDto(serverName = " Home Silo "),
                    )
                full.machineIdentifier shouldBe "srv-123"
                full.friendlyName shouldBe "Home Silo"
                full.version shouldBe "2.4.0"

                val fallback =
                    SiloMapper.mapServerIdentity(
                        identity = SiloServerIdentityDto(serverId = "   "),
                        info = SiloSystemInfoDto(serverVersion = ""),
                        branding = SiloBrandingDto(serverName = "  "),
                    )
                fallback.machineIdentifier shouldBe "unknown"
                fallback.friendlyName shouldBe "Silo"
                fallback.version shouldBe "unknown"

                SiloMapper
                    .mapServerIdentity(SiloServerIdentityDto("id"), SiloSystemInfoDto("1.0"), branding = null)
                    .friendlyName shouldBe "Silo"
            }
        }

        context("mapSession and technical/media/player/user mapping") {
            test("skips sessions with blank sessionId or missing mediaItemId and mediaFileId") {
                SiloMapper.mapSession(SiloAdminSessionDto(sessionId = " ", mediaItemId = "m1")).shouldBeNull()
                SiloMapper.mapSession(SiloAdminSessionDto(sessionId = "s1", mediaItemId = " ", mediaFileId = " ")).shouldBeNull()
            }

            test("maps full transcoding episode session with subtitle burn-in, HW accel, tone mapping, and adaptation reasons") {
                val snap =
                    SiloMapper
                        .mapSession(
                            SiloAdminSessionDto(
                                sessionId = "sess-1",
                                userId = "u-1",
                                username = "alice",
                                profileId = "prof-1",
                                profileName = "Alice Kids",
                                mediaFileId = "file-1",
                                mediaItemId = "ep-1",
                                mediaTitle = "Pilot",
                                mediaType = "episode",
                                seriesTitle = "The Show",
                                seasonNumber = 1,
                                episodeNumber = 2,
                                posterUrl = "/api/v2/posters/ep-1",
                                playMethod = "direct",
                                effectivePlayMethod = "transcode",
                                videoDecision = "remux",
                                audioDecision = "transcode",
                                transcodeAudio = true,
                                transcodeHwAccel = "vaapi",
                                toneMapMode = "bt2390",
                                adaptationReasons = listOf("video_codec_unsupported", "subtitle_burn_in", "custom_reason", "  "),
                                sourceVideoCodec = "HEVC",
                                targetVideoCodec = "H264",
                                sourceAudioCodec = "EAC3",
                                targetAudioCodec = "AAC",
                                sourceAudioChannels = 6,
                                targetAudioChannels = 2,
                                sourceContainer = "MKV",
                                outputContainer = "MP4",
                                sourceVideoResolution = "2160p",
                                targetResolution = "1080i",
                                streamBitrateKbps = 8_000,
                                subtitle = SiloSessionSubtitleDto(delivery = "burn_in", codec = "pgssub"),
                                fileDuration = 3600.0,
                                positionSeconds = 120.5,
                                isPaused = true,
                                streamLocation = "local",
                                clientName = "SiloWeb",
                                clientLabel = "Chrome",
                                clientLabelFull = "Chrome on Linux",
                                clientIp = "192.168.1.5",
                                deviceId = "dev-9",
                                devicePlatform = "Linux",
                            ),
                        ).shouldNotBeNull()

                snap.state shouldBe PlaybackState.PAUSED
                snap.viewOffsetMs shouldBe 120_500L
                snap.media.parentTitle shouldBe "Season 1"
                snap.media.grandparentTitle shouldBe "The Show"
                snap.media.durationMs shouldBe 3_600_000L
                snap.media.thumbPath shouldBe "/api/v2/posters/ep-1"
                snap.user.externalId shouldBe "prof-1"
                snap.user.username shouldBe "Alice Kids"
                snap.player.location shouldBe StreamLocation.LAN
                snap.player.isLocal shouldBe true
                snap.player.machineIdentifier shouldBe "dev-9"
                snap.technical.decision shouldBe StreamDecision.TRANSCODE
                snap.technical.videoDecision shouldBe StreamDecision.DIRECT_STREAM
                snap.technical.audioDecision shouldBe StreamDecision.TRANSCODE
                snap.technical.isHwTranscode shouldBe true
                snap.technical.hdrToneMapped shouldBe true
                snap.technical.subtitleDecision shouldBe "burn"
                snap.technical.videoResolution shouldBe "4k"
                snap.technical.transcodeVideoResolution shouldBe "1080"
                snap.technical.bitrateKbps shouldBe 8_000
                snap.technical.serverTranscodeReasons shouldContainExactly
                    listOf("VideoCodecNotSupported", "SubtitleCodecNotSupported", "custom_reason")
            }

            test("handles software transcode, NaN/negative position, mediaFileId fallback, subtitle deliveries, and bitrate fallbacks") {
                val minimal =
                    SiloMapper
                        .mapSession(
                            SiloAdminSessionDto(
                                sessionId = "sess-2",
                                userId = "u-2",
                                username = " ",
                                profileId = " ",
                                profileName = " ",
                                mediaFileId = "file-only",
                                mediaItemId = null,
                                mediaTitle = " ",
                                mediaType = "movie",
                                posterUrl = "//evil.host/x",
                                playMethod = "direct_play",
                                audioDecision = null,
                                transcodeAudio = true,
                                transcodeHwAccel = "software",
                                toneMapMode = "disabled",
                                sourceVideoResolution = null,
                                sourceVideoHeight = 720,
                                sourceAudioChannels = 0,
                                targetAudioChannels = -1,
                                streamBitrateKbps = 0,
                                targetBitrateKbps = 4_500,
                                subtitle = SiloSessionSubtitleDto(delivery = "embedded", codec = "srt"),
                                fileDuration = Double.NaN,
                                positionSeconds = Double.NaN,
                                isPaused = false,
                                streamLocation = "wan",
                                clientName = null,
                                clientLabel = null,
                                deviceId = null,
                                devicePlatform = "CustomOS",
                            ),
                        ).shouldNotBeNull()

                minimal.state shouldBe PlaybackState.PLAYING
                minimal.viewOffsetMs shouldBe 0L
                minimal.media.ratingKey shouldBe "file-only"
                minimal.media.title shouldBe "file-only"
                minimal.media.thumbPath.shouldBeNull()
                minimal.media.durationMs.shouldBeNull()
                minimal.user.externalId shouldBe "u-2"
                minimal.user.username shouldBe "u-2"
                minimal.player.product shouldBe "Silo"
                minimal.player.location shouldBe StreamLocation.WAN
                minimal.player.isLocal shouldBe false
                minimal.technical.decision shouldBe StreamDecision.DIRECT_PLAY
                minimal.technical.audioDecision shouldBe StreamDecision.TRANSCODE
                minimal.technical.isHwTranscode shouldBe false
                minimal.technical.hdrToneMapped shouldBe false
                minimal.technical.subtitleDecision shouldBe "copy"
                minimal.technical.videoResolution shouldBe "720"
                minimal.technical.audioChannels.shouldBeNull()
                minimal.technical.transcodeAudioChannels.shouldBeNull()
                minimal.technical.bitrateKbps shouldBe 4_500

                // HLS rendition subtitle + sourceBitrate fallback + unknown user/decision fallbacks
                val third =
                    SiloMapper
                        .mapSession(
                            SiloAdminSessionDto(
                                sessionId = "sess-3",
                                mediaFileId = "f3",
                                playMethod = "unknown",
                                sourceBitrateKbps = 12_000,
                                subtitle = SiloSessionSubtitleDto(delivery = "hls_rendition", codec = "vtt"),
                                clientName = "SiloTV",
                            ),
                        ).shouldNotBeNull()
                third.user.externalId shouldBe "unknown"
                third.technical.subtitleDecision shouldBe "transcode"
                third.technical.bitrateKbps shouldBe 12_000
                third.player.product shouldBe "SiloTV"
            }
        }

        context("users, profiles, and library access") {
            test("maps single-profile, multi-profile, profileless, disabled, and skipped accounts") {
                val users =
                    listOf(
                        SiloAdminUserDto(id = "disabled-u", username = "off", enabled = false),
                        SiloAdminUserDto(id = "  ", username = "blank", enabled = true),
                        SiloAdminUserDto(id = "skipped-u", username = "skip", enabled = true),
                        SiloAdminUserDto(id = "no-prof", username = "", email = "np@example.com", role = "admin", libraryIds = null),
                        SiloAdminUserDto(
                            id = "multi",
                            username = "family",
                            email = "fam@example.com",
                            role = "admin",
                            libraryIds = listOf("lib-1", " "),
                        ),
                        SiloAdminUserDto(
                            id = "viewer",
                            username = "bob",
                            role = "user",
                            libraryIds = listOf("lib-1", "lib-2"),
                        ),
                    )
                val profiles =
                    mapOf(
                        "multi" to
                            listOf(
                                SiloAccountProfileDto(id = " ", name = "Ignored"),
                                SiloAccountProfileDto(id = "p-main", name = "Dad", isPrimary = true, avatarUrl = "/avatars/dad.png"),
                                SiloAccountProfileDto(id = "p-kid", name = "Kid", isPrimary = false, avatarUrl = "http://evil/x.png"),
                            ),
                        "viewer" to
                            listOf(
                                SiloAccountProfileDto(id = "p-bob", name = "", isPrimary = false),
                            ),
                    )

                val mappedUsers = SiloMapper.mapUsersAndProfiles(users, profiles, skippedAccountIds = setOf("skipped-u"))
                mappedUsers.map { it.externalId } shouldContainExactly listOf("no-prof", "p-main", "p-kid", "p-bob")

                mappedUsers[0].username shouldBe "no-prof"
                mappedUsers[0].isAdmin shouldBe true
                mappedUsers[1].username shouldBe "family"
                mappedUsers[1].email shouldBe "fam@example.com"
                mappedUsers[1].thumbUrl shouldBe "/avatars/dad.png"
                mappedUsers[1].isAdmin shouldBe true
                mappedUsers[2].username shouldBe "family:Kid"
                mappedUsers[2].email.shouldBeNull()
                mappedUsers[2].thumbUrl.shouldBeNull()
                mappedUsers[2].isAdmin shouldBe false
                mappedUsers[3].username shouldBe "bob"
                mappedUsers[3].displayName shouldBe "bob"

                val access = SiloMapper.mapUserLibraryAccess(users, profiles, skippedAccountIds = setOf("skipped-u"))
                access.map { it.externalUserId } shouldContainExactly listOf("no-prof", "p-main", "p-kid", "p-bob")
                access[0].allLibraries shouldBe true
                access[1].allLibraries shouldBe true
                access[3].allLibraries shouldBe false
                access[3].sectionKeys shouldBe setOf("lib-1", "lib-2")
            }

            test("prefers effectivePolicy library_ids when present and falls back to library_ids when absent") {
                val users =
                    listOf(
                        SiloAdminUserDto(
                            id = "inherited",
                            username = "inherited",
                            role = "user",
                            libraryIds = null,
                            effectivePolicy = SiloEffectivePolicyDto(libraryIds = listOf("lib-1")),
                        ),
                        SiloAdminUserDto(
                            id = "all-from-policy",
                            username = "all-from-policy",
                            role = "user",
                            libraryIds = listOf("lib-stale"),
                            effectivePolicy = SiloEffectivePolicyDto(libraryIds = null),
                        ),
                    )
                val access = SiloMapper.mapUserLibraryAccess(users, emptyMap())
                access[0].allLibraries shouldBe false
                access[0].sectionKeys shouldBe setOf("lib-1")
                access[1].allLibraries shouldBe true
                access[1].sectionKeys shouldBe emptySet()
            }
        }

        context("libraries, catalog items, details, types, and resolution normalization") {
            test("maps library sections and infers section types from names and item types") {
                val sections =
                    SiloMapper.mapLibrarySections(
                        listOf(
                            SiloLibraryDto(id = "off", name = "Off", type = "movies", enabled = false),
                            SiloLibraryDto(id = " ", name = "Blank", type = "movies", enabled = true),
                            SiloLibraryDto(id = "l1", name = "", type = "movies"),
                            SiloLibraryDto(id = "l2", name = "TV", type = "series"),
                            SiloLibraryDto(id = "l3", name = "Music", type = "audiobooks"),
                            SiloLibraryDto(id = "l4", name = "Pics", type = "photos"),
                            SiloLibraryDto(id = "l5", name = "Misc", type = "other"),
                        ),
                    )
                sections.map { it.sectionKey to it.type } shouldContainExactly
                    listOf(
                        "l1" to LibrarySectionType.MOVIE,
                        "l2" to LibrarySectionType.SHOW,
                        "l3" to LibrarySectionType.ARTIST,
                        "l4" to LibrarySectionType.PHOTO,
                        "l5" to LibrarySectionType.OTHER,
                    )
                sections[0].title shouldBe "l1"

                val fromInsights =
                    SiloMapper.mapLibrarySectionsFromInsights(
                        SiloLibraryInsightsDto(
                            libraries =
                                listOf(
                                    SiloLibraryCoverageDto(libraryId = " ", name = "Skip", titles = 5),
                                    SiloLibraryCoverageDto(libraryId = "i1", name = "4K Films", titles = 10),
                                    SiloLibraryCoverageDto(libraryId = "i2", name = "Anime", titles = 20),
                                    SiloLibraryCoverageDto(libraryId = "i3", name = "Podcasts", titles = 3),
                                    SiloLibraryCoverageDto(libraryId = "i4", name = "Family Photos", titles = -1),
                                    SiloLibraryCoverageDto(libraryId = "i5", name = "", titles = 2),
                                ),
                        ),
                    )
                fromInsights.map { it.type } shouldContainExactly
                    listOf(
                        LibrarySectionType.MOVIE,
                        LibrarySectionType.SHOW,
                        LibrarySectionType.ARTIST,
                        LibrarySectionType.PHOTO,
                        LibrarySectionType.OTHER,
                    )
                fromInsights[3].count shouldBe 0
                fromInsights[4].title shouldBe "i5"

                SiloMapper.inferSectionTypeFromItemType("movie") shouldBe LibrarySectionType.MOVIE
                SiloMapper.inferSectionTypeFromItemType("episode") shouldBe LibrarySectionType.SHOW
                SiloMapper.inferSectionTypeFromItemType("track") shouldBe LibrarySectionType.ARTIST
                SiloMapper.inferSectionTypeFromItemType("clip") shouldBe LibrarySectionType.OTHER

                SiloMapper.mapMediaType("season") shouldBe MediaType.SEASON
                SiloMapper.mapMediaType("show") shouldBe MediaType.SHOW
                SiloMapper.mapMediaType("artist") shouldBe MediaType.ARTIST
                SiloMapper.mapMediaType("album") shouldBe MediaType.ALBUM
                SiloMapper.mapMediaType("podcast") shouldBe MediaType.TRACK
                SiloMapper.mapMediaType("trailer") shouldBe MediaType.CLIP
                SiloMapper.mapMediaType("live_tv") shouldBe MediaType.LIVE_TV
                SiloMapper.mapMediaType("unknown") shouldBe MediaType.UNKNOWN
            }

            test("maps library items and media item details for shows, episodes (with/without parent), and movies") {
                SiloMapper.mapLibraryItem("lib-1", SiloAdminCatalogItemDto(contentId = " ")).shouldBeNull()

                val showDto =
                    SiloAdminCatalogItemDto(
                        contentId = "show-1",
                        type = "series",
                        title = "Great Show",
                        firstAirDate = "2021-05-10",
                        contentRating = "TV-MA",
                        genres = listOf("Drama", " ", "Drama"),
                        networks = listOf("HBO"),
                        crew = listOf(SiloCatalogCrewCreditDto("Jane Dir", "Director"), SiloCatalogCrewCreditDto("Bob", "Writer")),
                        cast = listOf(SiloCatalogCastCreditDto("Actor B", order = 2), SiloCatalogCastCreditDto("Actor A", order = 1)),
                        libraryIds = listOf("lib-tv"),
                        posterUrl = "/posters/show-1.jpg",
                        tmdbId = "12345",
                        tvdbId = "67890",
                        imdbId = "tt1234567",
                        addedAt = "2026-01-01T00:00:00Z",
                    )
                val showDetails = SiloMapper.mapMediaItemDetails(showDto, librarySectionTitle = "TV Shows")
                showDetails.series.shouldNotBeNull().ratingKey shouldBe "show-1"
                showDetails.season.shouldBeNull()
                showDetails.studio shouldBe "HBO"
                showDetails.year shouldBe 2021
                showDetails.externalGuids.size shouldBe 3

                val epDto =
                    SiloAdminCatalogItemDto(
                        contentId = "ep-1",
                        type = "episode",
                        title = "Episode One",
                        airDate = "2021-05-10",
                        seriesId = "show-1",
                        seriesTitle = "Great Show",
                        seasonNumber = 1,
                        episodeNumber = 1,
                        versions =
                            listOf(
                                SiloCatalogVersionDto(
                                    fileId = "f1",
                                    libraryId = "lib-other",
                                    resolution = "uhd",
                                    codecVideo = "HEVC",
                                    dynamicRange = "HDR10",
                                    codecAudio = "EAC3",
                                    audioChannels = 6,
                                    container = "MKV",
                                    bitrateKbps = 15_000,
                                    fileSize = 5_000_000_000L,
                                ),
                            ),
                    )
                val epItem = SiloMapper.mapLibraryItem("lib-tv", epDto).shouldNotBeNull()
                epItem.parentTitle shouldBe "Season 1"
                epItem.fileSizeBytes shouldBe 5_000_000_000L
                epItem.videoResolution shouldBe "4k"

                val epDetailsWithParent = SiloMapper.mapMediaItemDetails(epDto, parentSeries = showDto)
                epDetailsWithParent.series.shouldNotBeNull().title shouldBe "Great Show"
                epDetailsWithParent.season.shouldNotBeNull().title shouldBe "Season 1"
                epDetailsWithParent.studio shouldBe "HBO"
                epDetailsWithParent.genres shouldContainExactly listOf("Drama")
                epDetailsWithParent.directors shouldContainExactly listOf("Jane Dir")
                epDetailsWithParent.thumbPath shouldBe "/posters/show-1.jpg"
                epDetailsWithParent.technical.shouldNotBeNull().isHdr shouldBe true

                // Episode without series info produces null series overview; SDR dynamic range -> isHdr=false
                val orphanEp =
                    SiloMapper.mapMediaItemDetails(
                        SiloAdminCatalogItemDto(
                            contentId = "ep-orphan",
                            type = "episode",
                            title = "",
                            addedAt = "not-a-date",
                            versions = listOf(SiloCatalogVersionDto(dynamicRange = "sdr", fileSize = 0L)),
                        ),
                    )
                orphanEp.title shouldBe "ep-orphan"
                orphanEp.series.shouldBeNull()
                orphanEp.season.shouldBeNull()
                orphanEp.addedAtEpochSeconds.shouldBeNull()
                orphanEp.technical.shouldNotBeNull().isHdr shouldBe false
                orphanEp.externalGuids.shouldBeEmpty()
            }

            test("normalizes resolution strings and pixel height thresholds") {
                SiloMapper.normalizeResolution("8k", null) shouldBe "8k"
                SiloMapper.normalizeResolution("4320p", null) shouldBe "8k"
                SiloMapper.normalizeResolution("4k", null) shouldBe "4k"
                SiloMapper.normalizeResolution("1080p", null) shouldBe "1080"
                SiloMapper.normalizeResolution("576i", null) shouldBe "576"
                SiloMapper.normalizeResolution("sd", null) shouldBe "sd"
                SiloMapper.normalizeResolution(null, 4320) shouldBe "8k"
                SiloMapper.normalizeResolution(null, 2160) shouldBe "4k"
                SiloMapper.normalizeResolution(null, 1080) shouldBe "1080"
                SiloMapper.normalizeResolution(null, 720) shouldBe "720"
                SiloMapper.normalizeResolution(null, 480) shouldBe "480"
                SiloMapper.normalizeResolution("  ", 0).shouldBeNull()
            }
        }
    })
