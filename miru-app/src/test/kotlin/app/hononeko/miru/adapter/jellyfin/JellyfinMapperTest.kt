package app.hononeko.miru.adapter.jellyfin

import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContainAnyOf
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

class JellyfinMapperTest :
    FunSpec({
        test("mapServerIdentity handles complete, partial, and blank payloads") {
            val full =
                JellyfinMapper.mapServerIdentity(
                    JellyfinSystemInfoDto(
                        id = "  jf-id-1  ",
                        serverName = " Studio JF ",
                        version = " 10.10.3 ",
                        operatingSystem = " Linux ",
                    ),
                )
            full.machineIdentifier shouldBe "jf-id-1"
            full.friendlyName shouldBe "Studio JF"
            full.version shouldBe "10.10.3"
            full.platform shouldBe "Linux"

            val fallbackToId =
                JellyfinMapper.mapServerIdentity(JellyfinSystemInfoDto(id = "jf-id-2", serverName = "   ", version = null))
            fallbackToId.machineIdentifier shouldBe "jf-id-2"
            fallbackToId.friendlyName shouldBe "jf-id-2"
            fallbackToId.version shouldBe "unknown"
            fallbackToId.platform.shouldBeNull()

            val allBlank = JellyfinMapper.mapServerIdentity(JellyfinSystemInfoDto(id = " ", serverName = "", operatingSystem = " "))
            allBlank.machineIdentifier shouldBe "unknown"
            allBlank.friendlyName shouldBe "Jellyfin Media Server"
            allBlank.version shouldBe "unknown"
            allBlank.platform.shouldBeNull()
        }

        test("mapUsers and mapUserLibraryAccess skip blank IDs and respect admin, all-folders, and null policies") {
            val dtos =
                listOf(
                    JellyfinUserDto(id = "  ", name = "Ignored"),
                    JellyfinUserDto(id = "u-1", name = "   ", policy = null),
                    JellyfinUserDto(
                        id = "u-2",
                        name = "Admin",
                        primaryImageTag = "img-tag",
                        policy = JellyfinUserPolicyDto(isAdministrator = true, enableAllFolders = false, enabledFolders = listOf("f1")),
                    ),
                    JellyfinUserDto(
                        id = "u-3",
                        name = "AllFolders",
                        policy = JellyfinUserPolicyDto(isAdministrator = false, enableAllFolders = true, enabledFolders = listOf("f1")),
                    ),
                    JellyfinUserDto(
                        id = "u-4",
                        name = "Scoped",
                        policy =
                            JellyfinUserPolicyDto(
                                isAdministrator = false,
                                enableAllFolders = false,
                                enabledFolders = listOf(" lib-1 ", "", "lib-2", "lib-1"),
                            ),
                    ),
                )

            val users = JellyfinMapper.mapUsers(dtos)
            users shouldHaveSize 4
            users[0].externalId shouldBe "u-1"
            users[0].username shouldBe "u-1"
            users[0].isAdmin shouldBe false
            users[0].thumbUrl.shouldBeNull()
            users[1].isAdmin shouldBe true
            users[1].thumbUrl shouldBe "/Users/u-2/Images/Primary"

            val access = JellyfinMapper.mapUserLibraryAccess(dtos)
            access shouldHaveSize 4
            access[0].allLibraries shouldBe false
            access[0].sectionKeys.shouldBeEmpty()
            access[1].allLibraries shouldBe true
            access[1].sectionKeys.shouldBeEmpty()
            access[2].allLibraries shouldBe true
            access[2].sectionKeys.shouldBeEmpty()
            access[3].allLibraries shouldBe false
            access[3].sectionKeys shouldBe setOf("lib-1", "lib-2")
        }

        test("mapUsers skips Jellyfin users with Policy.IsDisabled = true") {
            val users =
                JellyfinMapper.mapUsers(
                    listOf(
                        JellyfinUserDto(id = "u-active", name = "Active", policy = JellyfinUserPolicyDto(isDisabled = false)),
                        JellyfinUserDto(id = "u-disabled", name = "Disabled", policy = JellyfinUserPolicyDto(isDisabled = true)),
                        JellyfinUserDto(id = "u-default", name = "Default"),
                    ),
                )
            users.map { it.externalId } shouldContainExactly listOf("u-active", "u-default")
        }

        test("mapLibrarySections skips blank ItemId, defaults title, and maps every collection type") {
            val sections =
                JellyfinMapper.mapLibrarySections(
                    listOf(
                        JellyfinVirtualFolderDto(itemId = "  ", name = "Skip"),
                        JellyfinVirtualFolderDto(itemId = "s1", name = "   ", collectionType = "movies"),
                        JellyfinVirtualFolderDto(itemId = "s2", name = "Shows", collectionType = "TVSHOWS"),
                        JellyfinVirtualFolderDto(itemId = "s3", name = "Audio", collectionType = "music"),
                        JellyfinVirtualFolderDto(itemId = "s4", name = "Pics", collectionType = "photos"),
                        JellyfinVirtualFolderDto(itemId = "s5", name = "Home", collectionType = "homevideos"),
                        JellyfinVirtualFolderDto(itemId = "s6", name = "Books", collectionType = "books"),
                        JellyfinVirtualFolderDto(itemId = "s7", name = "Misc", collectionType = null),
                    ),
                )

            sections shouldHaveSize 7
            sections[0].title shouldBe "Library s1"
            sections.map { it.type } shouldContainExactly
                listOf(
                    LibrarySectionType.MOVIE,
                    LibrarySectionType.SHOW,
                    LibrarySectionType.ARTIST,
                    LibrarySectionType.PHOTO,
                    LibrarySectionType.PHOTO,
                    LibrarySectionType.OTHER,
                    LibrarySectionType.OTHER,
                )
        }

        test("tells mixed libraries apart and lists the title item types of each collection type") {
            listOf(null, "", "  ", "mixed", "MIXED").forEach { JellyfinMapper.isMixedCollection(it) shouldBe true }
            listOf("movies", "tvshows", "boxsets").forEach { JellyfinMapper.isMixedCollection(it) shouldBe false }

            JellyfinMapper.titleItemTypes("movies") shouldBe "Movie"
            JellyfinMapper.titleItemTypes("TVSHOWS") shouldBe "Series"
            JellyfinMapper.titleItemTypes("music") shouldBe "MusicAlbum"
            JellyfinMapper.titleItemTypes("musicvideos") shouldBe "MusicVideo"
            JellyfinMapper.titleItemTypes("homevideos") shouldBe "Video,Photo"
            JellyfinMapper.titleItemTypes("photos") shouldBe "Video,Photo"
            JellyfinMapper.titleItemTypes("boxsets") shouldBe "BoxSet"
            JellyfinMapper.titleItemTypes("books") shouldBe "Book,AudioBook"
            JellyfinMapper.titleItemTypes("folders") shouldBe JellyfinMapper.GENERIC_TITLE_ITEM_TYPES
            JellyfinMapper.titleItemTypes(null) shouldBe JellyfinMapper.GENERIC_TITLE_ITEM_TYPES
            // Never folders, seasons, episodes or box sets outside a collections library
            JellyfinMapper.GENERIC_TITLE_ITEM_TYPES.split(',') shouldNotContainAnyOf listOf("Folder", "Season", "Episode", "BoxSet")
        }

        test("mapMediaType classifies all Jellyfin item types and Live TV channel fallbacks") {
            JellyfinMapper.mapMediaType(JellyfinBaseItemDto(type = "Movie")) shouldBe MediaType.MOVIE
            JellyfinMapper.mapMediaType(JellyfinBaseItemDto(type = "Episode")) shouldBe MediaType.EPISODE
            JellyfinMapper.mapMediaType(JellyfinBaseItemDto(type = "Season")) shouldBe MediaType.SEASON
            JellyfinMapper.mapMediaType(JellyfinBaseItemDto(type = "Series")) shouldBe MediaType.SHOW
            JellyfinMapper.mapMediaType(JellyfinBaseItemDto(type = "Audio")) shouldBe MediaType.TRACK
            JellyfinMapper.mapMediaType(JellyfinBaseItemDto(type = "Video")) shouldBe MediaType.CLIP
            JellyfinMapper.mapMediaType(JellyfinBaseItemDto(type = "MusicVideo")) shouldBe MediaType.CLIP
            JellyfinMapper.mapMediaType(JellyfinBaseItemDto(type = "Trailer")) shouldBe MediaType.CLIP
            JellyfinMapper.mapMediaType(JellyfinBaseItemDto(type = "TvChannel")) shouldBe MediaType.LIVE_TV
            JellyfinMapper.mapMediaType(JellyfinBaseItemDto(type = "LiveTvChannel")) shouldBe MediaType.LIVE_TV
            JellyfinMapper.mapMediaType(JellyfinBaseItemDto(type = "Program")) shouldBe MediaType.LIVE_TV
            JellyfinMapper.mapMediaType(JellyfinBaseItemDto(type = "Custom", channelName = "BBC One")) shouldBe MediaType.LIVE_TV
            JellyfinMapper.mapMediaType(JellyfinBaseItemDto(type = null, channelNumber = "101")) shouldBe MediaType.LIVE_TV
            JellyfinMapper.mapMediaType(JellyfinBaseItemDto(type = "BoxSet")) shouldBe MediaType.UNKNOWN
        }

        test("mapSession captures subtitleCodec, transcodeVideoResolution, audioChannels, hdrToneMapped, and serverTranscodeReasons") {
            val session =
                JellyfinSessionDto(
                    id = "jf-sess-hdr",
                    userId = "u-1",
                    userName = "alice",
                    client = "Jellyfin Web",
                    deviceName = "Chrome",
                    deviceId = "dev-1",
                    remoteEndPoint = "192.168.1.50",
                    playState =
                        JellyfinPlayStateDto(
                            positionTicks = 600_000_000L,
                            isPaused = false,
                            playMethod = "Transcode",
                            mediaSourceId = "src-1",
                            audioStreamIndex = 1,
                            subtitleStreamIndex = 2,
                        ),
                    transcodingInfo =
                        JellyfinTranscodingInfoDto(
                            videoCodec = "h264",
                            audioCodec = "aac",
                            container = "ts",
                            isVideoDirect = false,
                            isAudioDirect = false,
                            width = 1920,
                            height = 1080,
                            audioChannels = 2,
                            hardwareAccelerationType = "vaapi",
                            transcodeReasons = listOf("SubtitleCodecNotSupported", "VideoRangeTypeNotSupported"),
                        ),
                    nowPlayingItem =
                        JellyfinBaseItemDto(
                            id = "item-hdr",
                            name = "Blade Runner 2049",
                            type = "Movie",
                            mediaSources =
                                listOf(
                                    JellyfinMediaSourceDto(
                                        id = "src-1",
                                        container = "mkv",
                                        mediaStreams =
                                            listOf(
                                                JellyfinMediaStreamDto(
                                                    type = "Video",
                                                    codec = "hevc",
                                                    width = 3840,
                                                    height = 2160,
                                                    videoRange = "HDR",
                                                    videoRangeType = "HDR10",
                                                    index = 0,
                                                ),
                                                JellyfinMediaStreamDto(
                                                    type = "Audio",
                                                    codec = "truehd",
                                                    channels = 8,
                                                    index = 1,
                                                ),
                                                JellyfinMediaStreamDto(
                                                    type = "Subtitle",
                                                    codec = "pgssub",
                                                    index = 2,
                                                ),
                                            ),
                                    ),
                                ),
                        ),
                )

            val mapped = JellyfinMapper.mapSessions(listOf(session)).single()
            mapped.technical.subtitleDecision shouldBe "burn"
            mapped.technical.subtitleCodec shouldBe "pgs"
            mapped.technical.videoResolution shouldBe "4k"
            mapped.technical.transcodeVideoResolution shouldBe "1080p"
            mapped.technical.audioChannels shouldBe 8
            mapped.technical.transcodeAudioChannels shouldBe 2
            mapped.technical.hdrToneMapped shouldBe true
            mapped.technical.serverTranscodeReasons shouldContainExactly
                listOf("SubtitleCodecNotSupported", "VideoRangeTypeNotSupported")
        }

        test("mapSession covers decision inference, partial transcodes, hwAccel none, subtitles, and stream fallbacks") {
            // 1. Unknown playMethod with transcodingInfo having direct video + transcoded audio -> TRANSCODE, hwAccel="none" -> false
            val partialTranscodeItem =
                JellyfinBaseItemDto(
                    id = "item-1",
                    name = "Concert",
                    type = "Movie",
                    mediaSources =
                        listOf(
                            JellyfinMediaSourceDto(
                                id = "ms-a",
                                container = "mkv",
                                bitrate = 12_000_000,
                                runTimeTicks = 36_000_000_000L,
                                mediaStreams =
                                    listOf(
                                        JellyfinMediaStreamDto(type = "Video", index = 0, codec = "h264", width = 1920, height = 1080),
                                        JellyfinMediaStreamDto(type = "Audio", index = 1, codec = "dts", isDefault = true),
                                        JellyfinMediaStreamDto(type = "Audio", index = 2, codec = "ac3"),
                                    ),
                            ),
                            JellyfinMediaSourceDto(
                                id = "ms-b",
                                container = "mp4",
                                bitrate = 5_000_000,
                                mediaStreams =
                                    listOf(
                                        JellyfinMediaStreamDto(type = "Video", index = 0, codec = "hevc", width = 640, height = 480),
                                        JellyfinMediaStreamDto(type = "Audio", index = 5, codec = "aac"),
                                    ),
                            ),
                        ),
                )
            val partialSession =
                JellyfinMapper.mapSession(
                    session =
                        JellyfinSessionDto(
                            id = "s-partial",
                            userId = "  ",
                            userName = "",
                            deviceId = "",
                            client = "",
                            deviceName = "",
                            remoteEndPoint = "203.0.113.10",
                            playState =
                                JellyfinPlayStateDto(
                                    playMethod = null,
                                    mediaSourceId = "ms-b",
                                    audioStreamIndex = 5,
                                    subtitleStreamIndex = 3,
                                    positionTicks = -50L,
                                ),
                            transcodingInfo =
                                JellyfinTranscodingInfoDto(
                                    isVideoDirect = true,
                                    isAudioDirect = false,
                                    videoCodec = "hevc",
                                    audioCodec = "opus",
                                    container = "ts",
                                    hardwareAccelerationType = "none",
                                    transcodeReasons = listOf("AudioCodecNotSupported"),
                                    bitrate = 0,
                                ),
                        ),
                    item = partialTranscodeItem,
                )
            partialSession.state shouldBe PlaybackState.PLAYING
            partialSession.viewOffsetMs shouldBe 0L
            partialSession.user.externalId shouldBe "unknown"
            partialSession.user.username shouldBe "Unknown"
            partialSession.player.machineIdentifier shouldBe "s-partial"
            partialSession.player.product shouldBe "Unknown"
            partialSession.player.location shouldBe StreamLocation.WAN
            partialSession.technical.decision shouldBe StreamDecision.TRANSCODE
            partialSession.technical.videoDecision shouldBe StreamDecision.DIRECT_STREAM
            partialSession.technical.audioDecision shouldBe StreamDecision.TRANSCODE
            partialSession.technical.isHwTranscode shouldBe false

            // Audio-only transcode must never be marked HW transcode even if Jellyfin echoes a server HW accel type
            val audioOnlyWithHwType =
                JellyfinMapper.mapSession(
                    session =
                        JellyfinSessionDto(
                            id = "s-audio-hw",
                            playState = JellyfinPlayStateDto(playMethod = "Transcode", mediaSourceId = "ms-b"),
                            transcodingInfo =
                                JellyfinTranscodingInfoDto(
                                    isVideoDirect = true,
                                    isAudioDirect = false,
                                    videoCodec = "hevc",
                                    audioCodec = "aac",
                                    container = "ts",
                                    hardwareAccelerationType = "vaapi",
                                ),
                        ),
                    item = partialTranscodeItem,
                )
            audioOnlyWithHwType.technical.videoDecision shouldBe StreamDecision.DIRECT_STREAM
            audioOnlyWithHwType.technical.audioDecision shouldBe StreamDecision.TRANSCODE
            audioOnlyWithHwType.technical.isHwTranscode shouldBe false
            partialSession.technical.transcodeVideoCodec.shouldBeNull()
            partialSession.technical.transcodeAudioCodec shouldBe "opus"
            partialSession.technical.transcodeContainer shouldBe "ts"
            partialSession.technical.subtitleDecision shouldBe "copy"
            partialSession.technical.videoResolution shouldBe "480p"
            partialSession.technical.bitrateKbps.shouldBeNull()

            // 2. DirectStream with transcodingInfo having both direct video & audio, plus subtitle copy without transcoding
            val remuxSession =
                JellyfinMapper.mapSession(
                    session =
                        JellyfinSessionDto(
                            id = "s-remux",
                            playState = JellyfinPlayStateDto(playMethod = "unknown", subtitleStreamIndex = -1),
                            transcodingInfo =
                                JellyfinTranscodingInfoDto(
                                    isVideoDirect = true,
                                    isAudioDirect = true,
                                    container = "hls",
                                ),
                        ),
                    item =
                        JellyfinBaseItemDto(
                            id = "m-remux",
                            name = "Remux",
                            type = "Movie",
                            mediaStreams =
                                listOf(
                                    JellyfinMediaStreamDto(type = "Video", codec = "h264", width = 1280, height = 720, bitRate = 4_500_000),
                                    JellyfinMediaStreamDto(type = "Audio", codec = "aac"),
                                ),
                        ),
                )
            remuxSession.technical.decision shouldBe StreamDecision.DIRECT_STREAM
            remuxSession.technical.videoDecision shouldBe StreamDecision.DIRECT_STREAM
            remuxSession.technical.audioDecision shouldBe StreamDecision.DIRECT_STREAM
            remuxSession.technical.subtitleDecision.shouldBeNull()
            remuxSession.technical.bitrateKbps shouldBe 4_500

            // 3. DirectPlay with no video/audio streams + subtitle index >= 0 + Live TV channel title fallback
            val liveSession =
                JellyfinMapper.mapSession(
                    session =
                        JellyfinSessionDto(
                            id = null,
                            playState = JellyfinPlayStateDto(playMethod = null, subtitleStreamIndex = 0),
                        ),
                    item = JellyfinBaseItemDto(id = "tv-1", name = "   ", type = "TvChannel", channelName = "News 24"),
                )
            liveSession.sessionId.shouldBeNull()
            liveSession.media.title shouldBe "News 24"
            liveSession.media.grandparentTitle shouldBe "News 24"
            liveSession.technical.decision shouldBe StreamDecision.DIRECT_PLAY
            liveSession.technical.videoDecision.shouldBeNull()
            liveSession.technical.audioDecision.shouldBeNull()
            liveSession.technical.subtitleDecision shouldBe "copy"
        }

        test("mapSession enriches Jellyfin Live TV TvChannel with CurrentProgram EPG window and channel image fallback") {
            val nowMs = java.time.Instant.parse("2026-06-01T20:15:00Z").toEpochMilli()
            val mapped =
                JellyfinMapper.mapSession(
                    session =
                        JellyfinSessionDto(
                            id = "jf-live-1",
                            userId = "u-1",
                            userName = "alice",
                            deviceId = "dev-1",
                            client = "Jellyfin Web",
                            playState = JellyfinPlayStateDto(playMethod = "DirectStream", positionTicks = 0L),
                        ),
                    item =
                        JellyfinBaseItemDto(
                            id = "chan-espn",
                            name = "ESPN HD",
                            type = "TvChannel",
                            channelId = "chan-espn",
                            channelName = "ESPN HD",
                            channelNumber = "206",
                            channelPrimaryImageTag = "ch-tag-9",
                            currentProgram =
                                JellyfinCurrentProgramDto(
                                    id = "prog-100",
                                    name = "SportsCenter",
                                    episodeTitle = "NBA Finals Preview",
                                    startDate = "2026-06-01T20:00:00Z",
                                    endDate = "2026-06-01T21:00:00Z",
                                ),
                        ),
                    nowMs = nowMs,
                )

            mapped.media.mediaType shouldBe MediaType.LIVE_TV
            mapped.media.grandparentTitle shouldBe "ESPN HD"
            mapped.media.title shouldBe "SportsCenter"
            mapped.media.parentTitle shouldBe "NBA Finals Preview"
            mapped.media.durationMs shouldBe 3_600_000L
            mapped.viewOffsetMs shouldBe 900_000L
            mapped.media.thumbPath shouldBe "/Items/chan-espn/Images/Primary?tag=ch-tag-9"
        }

        test("mapMediaItemDetails handles fallbacks for episode, season, show, movie, track, and technical specs") {
            // Episode with NO parentSeason and NO grandparentSeries exercises fallbackSeriesOverview & fallbackSeasonDetails
            val episodeFallback =
                JellyfinMapper.mapMediaItemDetails(
                    item =
                        JellyfinBaseItemDto(
                            id = "ep-9",
                            name = "   ",
                            type = "Episode",
                            seriesId = "sr-9",
                            seriesName = "Dark",
                            seriesPrimaryImageTag = "sp-tag",
                            seasonId = "sn-9",
                            parentIndexNumber = 2,
                            indexNumber = 4,
                            premiereDate = "2019-06-21T00:00:00Z",
                            dateCreated = "not-an-iso-date",
                            officialRating = "TV-MA",
                            overview = "Time loops",
                            genres = listOf("Sci-Fi", " Sci-Fi ", ""),
                            studios = listOf(JellyfinNameIdPairDto(name = " "), JellyfinNameIdPairDto(name = "Netflix")),
                            people =
                                listOf(
                                    JellyfinPersonDto(name = "Baran bo Odar", type = "Director"),
                                    JellyfinPersonDto(name = "Baran bo Odar", type = "director"),
                                    JellyfinPersonDto(name = "Actor", type = "Actor"),
                                ),
                        ),
                )
            episodeFallback.title shouldBe "Unknown"
            episodeFallback.year shouldBe 2019
            episodeFallback.originallyAvailableAt shouldBe "2019-06-21"
            episodeFallback.addedAtEpochSeconds.shouldBeNull()
            episodeFallback.studio shouldBe "Netflix"
            episodeFallback.genres shouldContainExactly listOf("Sci-Fi")
            episodeFallback.directors shouldContainExactly listOf("Baran bo Odar")
            episodeFallback.thumbPath shouldBe "/Items/sr-9/Images/Primary?tag=sp-tag"
            episodeFallback.artPath shouldBe "/Items/sr-9/Images/Backdrop"
            episodeFallback.technical.shouldBeNull()
            episodeFallback.series.shouldNotBeNull().apply {
                ratingKey shouldBe "sr-9"
                title shouldBe "Dark"
                hasThumb shouldBe true
            }
            episodeFallback.season.shouldNotBeNull().apply {
                ratingKey shouldBe "sn-9"
                title shouldBe "Season 2"
                seasonIndex shouldBe 2
                currentEpisodeIndex shouldBe 4
                hasThumb shouldBe false
            }

            // Season with missing name & missing grandparentSeries + subtitle displayTitle fallback
            val seasonDetails =
                JellyfinMapper.mapMediaItemDetails(
                    item =
                        JellyfinBaseItemDto(
                            id = "sn-10",
                            name = "",
                            type = "Season",
                            parentId = "sr-10",
                            seriesName = "Andor",
                            childCount = 12,
                            mediaStreams =
                                listOf(
                                    JellyfinMediaStreamDto(type = "Subtitle", language = "  ", displayTitle = "English SDH"),
                                    JellyfinMediaStreamDto(type = "Subtitle", language = "fre", displayTitle = "French"),
                                    JellyfinMediaStreamDto(type = "Subtitle", language = "fre", displayTitle = "French"),
                                ),
                        ),
                )
            seasonDetails.parentTitle shouldBe "Andor"
            seasonDetails.season.shouldNotBeNull().apply {
                title shouldBe "Season"
                episodeCount shouldBe 12
                currentEpisodeIndex.shouldBeNull()
            }
            seasonDetails.series.shouldNotBeNull().ratingKey shouldBe "sr-10"
            seasonDetails.technical.shouldNotBeNull().subtitleLanguages shouldContainExactly listOf("English SDH", "fre")

            // Series with unplayed > recursive clamps viewedLeafCount to 0
            val clampedShow =
                JellyfinMapper.mapMediaItemDetails(
                    item =
                        JellyfinBaseItemDto(
                            id = "sr-clamp",
                            name = "Clamp Show",
                            type = "Series",
                            recursiveItemCount = 5,
                            userData = JellyfinUserItemDataDto(unplayedItemCount = 9),
                        ),
                )
            clampedShow.viewedLeafCount shouldBe 0

            // Track falls back to artists.firstOrNull for grandparentTitle without substituting albumId as artist key
            val trackItem =
                JellyfinMapper.mapLibraryItem(
                    sectionKey = "lib-music",
                    item =
                        JellyfinBaseItemDto(
                            id = "trk-fb",
                            name = "Solo",
                            type = "Audio",
                            artists = listOf("Solo Artist"),
                            album = "Single",
                            albumId = "alb-fb",
                        ),
                )
            trackItem.grandparentTitle shouldBe "Solo Artist"
            trackItem.grandparentRatingKey shouldBe null
            trackItem.parentTitle shouldBe "Single"
        }

        test("isLocalEndpoint validates IPv4 RFC1918/CGNAT, IPv6 loopback/ULA/link-local, mapped IPv4, and public IPs") {
            val localEndpoints =
                listOf(
                    "localhost",
                    "LOCALHOST",
                    "127.0.0.1",
                    "127.0.0.1:8096",
                    "10.0.0.1",
                    "172.16.0.1",
                    "172.31.255.254",
                    "192.168.0.50:12345",
                    "100.64.0.1",
                    "100.127.255.254",
                    "169.254.1.10",
                    "::1",
                    "[::1]:8096",
                    "fc00::1",
                    "fd12:3456::1",
                    "[fd00::1]:8096",
                    "fe80::1%eth0",
                    "::ffff:10.0.0.5",
                    "::ffff:192.168.1.99",
                    "[::ffff:172.20.0.1]:443",
                )
            localEndpoints.forEach { endpoint ->
                JellyfinMapper.isLocalEndpoint(endpoint) shouldBe true
            }

            val remoteEndpoints =
                listOf(
                    null,
                    "",
                    "   ",
                    "8.8.8.8",
                    "1.1.1.1:443",
                    "172.15.255.255",
                    "172.32.0.1",
                    "100.63.255.255",
                    "100.128.0.1",
                    "203.0.113.42",
                    "2001:db8::1",
                    "[2606:4700:4700::1111]:443",
                    "::ffff:8.8.8.8",
                    "not-an-ip.example.com",
                )
            remoteEndpoints.forEach { endpoint ->
                JellyfinMapper.isLocalEndpoint(endpoint) shouldBe false
            }
        }

        test("mapLibraryItemsPage falls back to items.size and requestedStart when server omits counts") {
            val page =
                JellyfinMapper.mapLibraryItemsPage(
                    sectionKey = "lib-1",
                    requestedStart = 20,
                    response =
                        JellyfinItemsQueryResponse(
                            items = listOf(JellyfinBaseItemDto(id = "m1", name = "Film", type = "Movie")),
                            totalRecordCount = null,
                            startIndex = null,
                        ),
                )
            page.totalSize shouldBe 1
            page.offset shouldBe 20
            page.items shouldHaveSize 1
        }

        test("mapSession resolves OS platform from Jellyfin client and deviceName with safe client fallback") {
            val item = JellyfinBaseItemDto(id = "m1", name = "Dune", type = "Movie")
            fun mappedPlatform(
                client: String?,
                deviceName: String?,
            ): String? =
                JellyfinMapper
                    .mapSession(
                        session = JellyfinSessionDto(id = "s-1", client = client, deviceName = deviceName),
                        item = item,
                    ).player
                    .platform

            mappedPlatform(client = "Plezy", deviceName = "Living Room Apple TV") shouldBe "tvOS"
            mappedPlatform(client = "Plezy", deviceName = "MacBook Pro") shouldBe "macOS"
            mappedPlatform(client = "Jellyfin Web", deviceName = "Chrome") shouldBe "Chrome"
            mappedPlatform(client = "Jellyfin Web", deviceName = "Living Room") shouldBe "Web"
            mappedPlatform(client = "Jellyfin Android TV", deviceName = "SHIELD") shouldBe "Android TV"
            mappedPlatform(client = "Findroid", deviceName = "SHIELD Android TV") shouldBe "Android TV"
            mappedPlatform(client = "Findroid", deviceName = "Pixel 9") shouldBe "Android"
            mappedPlatform(client = "Swiftfin", deviceName = "Living Room Apple TV") shouldBe "tvOS"
            mappedPlatform(client = "Swiftfin", deviceName = "Bedroom iPad") shouldBe "iOS"
            mappedPlatform(client = "Infuse", deviceName = "Living Room") shouldBe "Infuse"
            mappedPlatform(client = "   ", deviceName = "   ").shouldBeNull()
        }

        test("mapLibraryItem parses genres, directors, top-10 actors, and studio from Jellyfin item") {
            val people =
                buildList {
                    add(JellyfinPersonDto(name = "Denis Villeneuve", type = "Director"))
                    add(JellyfinPersonDto(name = "Denis Villeneuve", type = "director"))
                    add(JellyfinPersonDto(name = "Hans Zimmer", type = "Composer"))
                    (1..12).forEach { idx ->
                        add(JellyfinPersonDto(name = "Actor $idx", type = "Actor"))
                    }
                    add(JellyfinPersonDto(name = "Actor 1", type = "Actor"))
                    add(JellyfinPersonDto(name = "   ", type = "Actor"))
                }
            val item =
                JellyfinMapper.mapLibraryItem(
                    sectionKey = "lib-movies",
                    item =
                        JellyfinBaseItemDto(
                            id = "jf-555",
                            name = "Dune",
                            type = "Movie",
                            productionYear = 2021,
                            genres = listOf("Sci-Fi", " Sci-Fi ", "Drama", ""),
                            studios = listOf(JellyfinNameIdPairDto(name = "  "), JellyfinNameIdPairDto(name = "Legendary Pictures")),
                            people = people,
                        ),
                )
            item.genres shouldContainExactly listOf("Sci-Fi", "Drama")
            item.directors shouldContainExactly listOf("Denis Villeneuve")
            item.cast shouldContainExactly (1..10).map { "Actor $it" }
            item.studio shouldBe "Legendary Pictures"
        }

        test("maps MusicArtist, MusicAlbum, and live Audio track grandparentThumbPath and audio bitrate fallback") {
            val artist = JellyfinBaseItemDto(id = "art-1", name = "Nujabes", type = "MusicArtist")
            val album =
                JellyfinBaseItemDto(
                    id = "alb-1",
                    name = "Modal Soul",
                    type = "MusicAlbum",
                    albumArtist = "Nujabes",
                    albumArtists = listOf(JellyfinNameIdPairDto(id = "art-1", name = "Nujabes")),
                )
            val track =
                JellyfinBaseItemDto(
                    id = "trk-1",
                    name = "Feather",
                    type = "Audio",
                    albumArtist = "Nujabes",
                    albumArtists = listOf(JellyfinNameIdPairDto(id = "art-1", name = "Nujabes")),
                    album = "Modal Soul",
                    albumId = "alb-1",
                    albumPrimaryImageTag = "alb-tag",
                    mediaSources =
                        listOf(
                            JellyfinMediaSourceDto(
                                id = "ms-1",
                                container = "flac",
                                bitrate = null,
                                mediaStreams =
                                    listOf(
                                        JellyfinMediaStreamDto(type = "Audio", index = 0, codec = "flac", channels = 2, bitRate = 960_000),
                                    ),
                            ),
                        ),
                )

            JellyfinMapper.mapMediaType(artist) shouldBe MediaType.ARTIST
            JellyfinMapper.mapMediaType(album) shouldBe MediaType.ALBUM
            val albumDetails = JellyfinMapper.mapMediaItemDetails(album)
            albumDetails.mediaType shouldBe MediaType.ALBUM
            albumDetails.parentTitle shouldBe "Nujabes"
            albumDetails.grandparentTitle shouldBe null

            val trackDetails = JellyfinMapper.mapMediaItemDetails(track)
            trackDetails.technical?.bitrateKbps shouldBe 960

            val liveSession =
                JellyfinMapper.mapSession(
                    session = JellyfinSessionDto(id = "s-trk", playState = JellyfinPlayStateDto(playMethod = "DirectPlay")),
                    item = track,
                )
            liveSession.media.mediaType shouldBe MediaType.TRACK
            liveSession.media.grandparentThumbPath shouldBe "/Items/art-1/Images/Primary"
            liveSession.technical.bitrateKbps shouldBe 960
        }

        test("mapSession preserves IPv6 RemoteEndPoint addresses and classifies LAN vs WAN") {
            val movie = JellyfinBaseItemDto(id = "mov-v6", name = "Arrival", type = "Movie")
            val fullWanIpv6 = "2001:0db8:85a3:0000:0000:8a2e:0370:7334"
            val ulaLanIpv6 = "fd12:3456:789a::1"
            val linkLocalIpv6 = "fe80::1ff:fe23:4567:890a%eth0"

            val wanMapped =
                JellyfinMapper.mapSession(
                    session =
                        JellyfinSessionDto(
                            id = "s-wan-v6",
                            remoteEndPoint = " $fullWanIpv6 ",
                            playState = JellyfinPlayStateDto(playMethod = "DirectPlay"),
                        ),
                    item = movie,
                )
            wanMapped.player.address shouldBe fullWanIpv6
            wanMapped.player.location shouldBe StreamLocation.WAN
            wanMapped.player.isLocal shouldBe false

            val ulaMapped =
                JellyfinMapper.mapSession(
                    session =
                        JellyfinSessionDto(
                            id = "s-ula-v6",
                            remoteEndPoint = ulaLanIpv6,
                            playState = JellyfinPlayStateDto(playMethod = "DirectPlay"),
                        ),
                    item = movie,
                )
            ulaMapped.player.address shouldBe ulaLanIpv6
            ulaMapped.player.location shouldBe StreamLocation.LAN
            ulaMapped.player.isLocal shouldBe true

            val linkLocalMapped =
                JellyfinMapper.mapSession(
                    session =
                        JellyfinSessionDto(
                            id = "s-ll-v6",
                            remoteEndPoint = linkLocalIpv6,
                            playState = JellyfinPlayStateDto(playMethod = "DirectPlay"),
                        ),
                    item = movie,
                )
            linkLocalMapped.player.address shouldBe linkLocalIpv6
            linkLocalMapped.player.location shouldBe StreamLocation.LAN
            linkLocalMapped.player.isLocal shouldBe true

            // 192.168.x.x LAN and 172.16.x.x vs 172.32.x.x WAN
            val lan192 =
                JellyfinMapper.mapSession(
                    session = JellyfinSessionDto(id = "s-192", remoteEndPoint = "192.168.10.20"),
                    item = movie,
                )
            lan192.player.location shouldBe StreamLocation.LAN
            lan192.player.isLocal shouldBe true

            val wan192 =
                JellyfinMapper.mapSession(
                    session = JellyfinSessionDto(id = "s-192-wan", remoteEndPoint = "192.169.10.20"),
                    item = movie,
                )
            wan192.player.location shouldBe StreamLocation.WAN
        }

        test("handles sparse/blank server identity, users, libraries, music/album/season fallbacks, and fallback series/season details") {
            val sparseId =
                JellyfinMapper.mapServerIdentity(
                    JellyfinSystemInfoDto(id = " ", serverName = " ", version = "", operatingSystem = " "),
                )
            sparseId.machineIdentifier shouldBe "unknown"
            sparseId.friendlyName shouldBe "Jellyfin Media Server"
            sparseId.version shouldBe "unknown"
            sparseId.platform.shouldBeNull()

            // Blank IDs skipped; blank name falls back to id
            val users = JellyfinMapper.mapUsers(listOf(JellyfinUserDto(id = " "), JellyfinUserDto(id = "u1", name = " ")))
            users.single().externalId shouldBe "u1"
            users.single().username shouldBe "u1"

            val access = JellyfinMapper.mapUserLibraryAccess(listOf(JellyfinUserDto(id = " "), JellyfinUserDto(id = "u2")))
            access.single().externalUserId shouldBe "u2"

            val libs =
                JellyfinMapper.mapLibrarySections(
                    listOf(
                        JellyfinVirtualFolderDto(itemId = " ", name = "Skip"),
                        JellyfinVirtualFolderDto(itemId = "sec-9", name = " ", collectionType = "unknown_type"),
                    ),
                )
            libs.single().title shouldBe "Library sec-9"

            // Album + Track artist fallbacks (blank albumArtist -> artists list & artistItems)
            val albumItem =
                JellyfinBaseItemDto(
                    id = "alb-1",
                    name = " ",
                    type = "MusicAlbum",
                    albumArtist = " ",
                    artists = listOf("  Fallback Artist  "),
                    artistItems =
                        listOf(
                            JellyfinNameIdPairDto(id = " ", name = "skip"),
                            JellyfinNameIdPairDto(id = "art-99", name = "Fallback Artist"),
                        ),
                    mediaStreams = listOf(JellyfinMediaStreamDto(type = "Audio", codec = " ")),
                )
            val mappedAlbum = JellyfinMapper.mapLibraryItem("sec-music", albumItem)
            mappedAlbum.title shouldBe "Unknown"
            mappedAlbum.parentTitle shouldBe "Fallback Artist"
            mappedAlbum.grandparentRatingKey shouldBe "art-99"

            val albumDetails = JellyfinMapper.mapMediaItemDetails(albumItem, librarySectionId = " ", librarySectionTitle = " ")
            albumDetails.parentTitle shouldBe "Fallback Artist"
            albumDetails.grandparentRatingKey shouldBe "art-99"
            albumDetails.librarySectionId.shouldBeNull()
            albumDetails.librarySectionTitle.shouldBeNull()

            val trackFallback =
                JellyfinBaseItemDto(
                    id = "trk-fb",
                    name = "Song",
                    type = "Audio",
                    album = " ",
                    albumArtist = " ",
                    artists = listOf("Solo Artist"),
                    albumArtists = listOf(JellyfinNameIdPairDto(id = " ", name = "")),
                    artistItems = listOf(JellyfinNameIdPairDto(id = "art-solo", name = "Solo Artist")),
                    parentId = "alb-p",
                    premiereDate = "short",
                    officialRating = " ",
                    overview = " ",
                )
            val mappedTrack = JellyfinMapper.mapLibraryItem("sec-music", trackFallback)
            mappedTrack.grandparentTitle shouldBe "Solo Artist"
            mappedTrack.grandparentRatingKey shouldBe "art-solo"

            val trackDetails = JellyfinMapper.mapMediaItemDetails(trackFallback)
            trackDetails.grandparentTitle shouldBe "Solo Artist"
            trackDetails.parentRatingKey shouldBe "alb-p"
            trackDetails.originallyAvailableAt.shouldBeNull()
            trackDetails.contentRating.shouldBeNull()
            trackDetails.summary.shouldBeNull()

            // Season & Episode fallback seriesOverview / seasonDetails when parent objects are null
            val seasonDto =
                JellyfinBaseItemDto(
                    id = "sea-fb",
                    name = " ",
                    type = "Season",
                    indexNumber = 3,
                    seriesId = " ",
                    parentId = "show-p",
                    seriesName = "Fallback Show",
                    premiereDate = "2022-01-01T00:00:00Z",
                )
            val seasonDetails = JellyfinMapper.mapMediaItemDetails(seasonDto)
            seasonDetails.series.shouldNotBeNull().ratingKey shouldBe "show-p"
            seasonDetails.season.shouldNotBeNull().title shouldBe "Season 3"
            seasonDetails.parentTitle shouldBe "Fallback Show"

            val episodeNoParents =
                JellyfinBaseItemDto(
                    id = "ep-fb",
                    name = "Ep 1",
                    type = "Episode",
                    seriesId = "show-2",
                    seriesName = "Series Two",
                    seasonName = " ",
                    parentIndexNumber = 2,
                    indexNumber = 4,
                )
            val epDetails = JellyfinMapper.mapMediaItemDetails(episodeNoParents)
            epDetails.series.shouldNotBeNull().ratingKey shouldBe "show-2"
            epDetails.season.shouldNotBeNull().title shouldBe "Season 2"
        }

        test("scopes Jellyfin music ProviderIds so sibling tracks never share album/artist MBIDs and populates artist grandparent GUIDs") {
            val sharedProviderIds =
                mapOf(
                    "MusicBrainzAlbum" to "11111111-shared-album",
                    "MusicBrainzReleaseGroup" to "22222222-shared-rg",
                    "MusicBrainzAlbumArtist" to "33333333-album-artist",
                    "MusicBrainzArtist" to "44444444-track-artist",
                )
            val track1 =
                JellyfinBaseItemDto(
                    id = "trk-1",
                    name = "Track One",
                    type = "Audio",
                    album = "Shared Album",
                    albumArtist = "Nujabes",
                    providerIds =
                        sharedProviderIds +
                            mapOf(
                                "MusicBrainzRecording" to "zzzz-rec-1",
                                "MusicBrainzTrack" to "0000-trk-1",
                            ),
                    userData = JellyfinUserItemDataDto(played = true, lastPlayedDate = "2026-06-01T10:00:00Z"),
                )
            val track2 =
                JellyfinBaseItemDto(
                    id = "trk-2",
                    name = "Track Two",
                    type = "Audio",
                    album = "Shared Album",
                    albumArtist = "Nujabes",
                    providerIds =
                        sharedProviderIds +
                            mapOf(
                                "MusicBrainzRecording" to "zzzz-rec-2",
                                "MusicBrainzTrack" to "0000-trk-2",
                            ),
                )

            val lib1 = JellyfinMapper.mapLibraryItem("sec-music", track1)
            val lib2 = JellyfinMapper.mapLibraryItem("sec-music", track2)
            lib1.providerGuid shouldBe "mbid://zzzz-rec-1"
            lib1.externalGuids shouldContainExactly listOf("mbid://zzzz-rec-1", "mbid://0000-trk-1")
            lib1.grandparentProviderGuid shouldBe "mbid://33333333-album-artist"
            lib1.grandparentExternalGuids shouldContainExactly
                listOf("mbid://33333333-album-artist", "mbid://44444444-track-artist")
            lib2.providerGuid shouldBe "mbid://zzzz-rec-2"
            lib2.externalGuids shouldContainExactly listOf("mbid://zzzz-rec-2", "mbid://0000-trk-2")
            (lib1.externalGuids.toSet() intersect lib2.externalGuids.toSet()).shouldBeEmpty()

            val live1 = JellyfinMapper.mapSession(JellyfinSessionDto(id = "s-1"), track1)
            live1.media.providerGuid shouldBe "mbid://zzzz-rec-1"
            live1.media.externalGuids shouldContainExactly listOf("mbid://zzzz-rec-1", "mbid://0000-trk-1")
            live1.media.grandparentProviderGuid shouldBe "mbid://33333333-album-artist"
            live1.media.grandparentExternalGuids shouldContainExactly
                listOf("mbid://33333333-album-artist", "mbid://44444444-track-artist")

            val details1 = JellyfinMapper.mapMediaItemDetails(track1)
            details1.externalGuids shouldContainExactly listOf("mbid://zzzz-rec-1", "mbid://0000-trk-1")

            val historyChunk =
                JellyfinMapper.mapHistoryItems(
                    user = MediaUser(externalId = "u-1", username = "alice", displayName = "Alice"),
                    sectionKey = "sec-music",
                    items = listOf(track1),
                    sinceMs = null,
                )
            val histMedia = historyChunk.entries.single().media
            histMedia.providerGuid shouldBe "mbid://zzzz-rec-1"
            histMedia.externalGuids shouldContainExactly listOf("mbid://zzzz-rec-1", "mbid://0000-trk-1")
            histMedia.grandparentProviderGuid shouldBe "mbid://33333333-album-artist"
            histMedia.grandparentExternalGuids shouldContainExactly
                listOf("mbid://33333333-album-artist", "mbid://44444444-track-artist")
        }

        test("detects LiveTvProgram, Channel, IsLive, LiveStreamId, prefers EPG offset over ticks, and uses RunTimeTicks fallback") {
            JellyfinMapper.mapMediaType(JellyfinBaseItemDto(type = "LiveTvProgram")) shouldBe MediaType.LIVE_TV
            JellyfinMapper.mapMediaType(JellyfinBaseItemDto(type = "Channel")) shouldBe MediaType.LIVE_TV
            JellyfinMapper.mapMediaType(JellyfinBaseItemDto(type = "Video", isLive = true)) shouldBe MediaType.LIVE_TV

            val nowMs = java.time.Instant.parse("2026-06-01T20:15:00Z").toEpochMilli()
            // Mid-program tune-in with non-zero PositionTicks (15s) and StartDate + RunTimeTicks (1h) without EndDate
            val liveViaStreamId =
                JellyfinMapper.mapSession(
                    session =
                        JellyfinSessionDto(
                            id = "jf-live-streamid",
                            playState =
                                JellyfinPlayStateDto(
                                    playMethod = "DirectStream",
                                    positionTicks = 150_000_000L, // 15 seconds since tune-in
                                    liveStreamId = "live-stream-42",
                                ),
                        ),
                    item =
                        JellyfinBaseItemDto(
                            id = "prog-42",
                            name = "Monday Night Football",
                            episodeTitle = "Week 12",
                            type = "Video",
                            channelName = "ESPN HD",
                            startDate = "2026-06-01T20:00:00Z",
                            endDate = null,
                            runTimeTicks = 36_000_000_000L, // 1 hour
                        ),
                    nowMs = nowMs,
                )

            liveViaStreamId.media.mediaType shouldBe MediaType.LIVE_TV
            liveViaStreamId.media.grandparentTitle shouldBe "ESPN HD"
            liveViaStreamId.media.title shouldBe "Monday Night Football"
            liveViaStreamId.media.parentTitle shouldBe "Week 12"
            liveViaStreamId.media.durationMs shouldBe 3_600_000L
            // Prefers EPG offset (15m = 900_000ms) over tune-in PositionTicks (15s)
            liveViaStreamId.viewOffsetMs shouldBe 900_000L
        }
    })
