package app.hononeko.miru.adapter.plex

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe

class PlexMapperTest :
    FunSpec({
        test("maps server root info and identity-only fallback") {
            val root = MiruJson.decodeFromString<PlexServerInfoResponse>(PlexFixtures.serverRootJson)
            val mappedRoot = PlexMapper.mapServerIdentity(root.mediaContainer)
            mappedRoot.machineIdentifier shouldBe "abc123machine"
            mappedRoot.friendlyName shouldBe "KerrLab Plex"
            mappedRoot.version shouldBe "1.41.3.9314-a0bfb8370"
            mappedRoot.platform shouldBe "Linux"

            val identityOnly = MiruJson.decodeFromString<PlexServerInfoResponse>(PlexFixtures.serverIdentityOnlyJson)
            val mappedIdentity = PlexMapper.mapServerIdentity(identityOnly.mediaContainer)
            mappedIdentity.machineIdentifier shouldBe "identity-only-id"
            mappedIdentity.friendlyName shouldBe "identity-only-id"
            mappedIdentity.version shouldBe "1.41.3.9314"
            mappedIdentity.platform.shouldBeNull()
        }

        test("maps empty /status/sessions without Metadata to empty list") {
            val response = MiruJson.decodeFromString<PlexSessionsResponse>(PlexFixtures.emptySessionsJson)
            PlexMapper.mapSessions(response.mediaContainer).shouldBeEmpty()
        }

        test("takes the session ID only from the Session element") {
            fun sessionIdOf(metadata: String): String? =
                PlexMapper
                    .mapSession(MiruJson.decodeFromString<PlexMetadataDto>(metadata))
                    .sessionId

            sessionIdOf("""{"ratingKey":"1","sessionKey":"23","Session":{"id":"abc"}}""") shouldBe "abc"
            sessionIdOf("""{"ratingKey":"1","sessionKey":"23","Session":{"id":" "}}""").shouldBeNull()
            sessionIdOf("""{"ratingKey":"1","sessionKey":"23"}""").shouldBeNull()
        }

        test("maps movie direct play LAN session") {
            val response = MiruJson.decodeFromString<PlexSessionsResponse>(PlexFixtures.movieDirectPlayLanJson)
            val sessions = PlexMapper.mapSessions(response.mediaContainer)
            sessions shouldHaveSize 1

            val stream = sessions.single()
            stream.sessionId shouldBe "session-movie-1"
            stream.sessionKey shouldBe "11"
            stream.state shouldBe PlaybackState.PLAYING
            stream.viewOffsetMs shouldBe 1_800_000L

            stream.media.ratingKey shouldBe "12345"
            stream.media.mediaType shouldBe MediaType.MOVIE
            stream.media.title shouldBe "Spirited Away"
            stream.media.year shouldBe 2001
            stream.media.durationMs shouldBe 7_500_000L
            stream.media.thumbPath shouldBe "/library/metadata/12345/thumb/1700000000"
            stream.media.artPath shouldBe "/library/metadata/12345/art/1700000000"
            stream.media.librarySectionId shouldBe "1"

            stream.user.externalId shouldBe "2002"
            stream.user.username shouldBe "yuki"
            stream.user.thumbUrl shouldBe "https://plex.tv/users/yuki/avatar"

            stream.player.machineIdentifier shouldBe "player-appletv-1"
            stream.player.product shouldBe "Plex for Apple TV"
            stream.player.platform shouldBe "tvOS"
            stream.player.device shouldBe "Apple TV 4K"
            stream.player.address shouldBe "10.10.20.15"
            stream.player.location shouldBe StreamLocation.LAN
            stream.player.isLocal shouldBe true

            stream.technical.decision shouldBe StreamDecision.DIRECT_PLAY
            stream.technical.videoDecision shouldBe StreamDecision.DIRECT_PLAY
            stream.technical.audioDecision shouldBe StreamDecision.DIRECT_PLAY
            stream.technical.isHwTranscode shouldBe false
            stream.technical.videoCodec shouldBe "h264"
            stream.technical.audioCodec shouldBe "dts"
            stream.technical.container shouldBe "mkv"
            stream.technical.videoResolution shouldBe "1080"
            stream.technical.bitrateKbps shouldBe 14_000
        }

        test("maps TV episode HW transcode WAN session") {
            val response = MiruJson.decodeFromString<PlexSessionsResponse>(PlexFixtures.episodeHwTranscodeWanJson)
            val stream = PlexMapper.mapSessions(response.mediaContainer).single()

            stream.state shouldBe PlaybackState.PAUSED
            stream.media.mediaType shouldBe MediaType.EPISODE
            stream.media.title shouldBe "Ozymandias"
            stream.media.parentTitle shouldBe "Season 5"
            stream.media.grandparentTitle shouldBe "Breaking Bad"
            stream.media.parentIndex shouldBe 5
            stream.media.index shouldBe 14
            stream.media.durationMs shouldBe 2_880_000L

            stream.player.location shouldBe StreamLocation.WAN
            stream.player.isLocal shouldBe false

            stream.technical.decision shouldBe StreamDecision.TRANSCODE
            stream.technical.videoDecision shouldBe StreamDecision.TRANSCODE
            stream.technical.audioDecision shouldBe StreamDecision.DIRECT_STREAM
            stream.technical.isHwTranscode shouldBe true
            // The session's Media describes the transcoded output, so the source video codec and container are
            // unknown here (the adapter fills them in). Audio is copied, so its session codec is the file's.
            stream.technical.videoCodec shouldBe null
            stream.technical.transcodeVideoCodec shouldBe "h264"
            stream.technical.audioCodec shouldBe "eac3"
            stream.technical.transcodeAudioCodec shouldBe null
            stream.technical.container shouldBe null
            stream.technical.transcodeContainer shouldBe "mp4"
            stream.technical.subtitleDecision shouldBe "burn"
            stream.technical.videoResolution shouldBe null
            stream.technical.transcodeVideoResolution shouldBe "4k"
            stream.technical.bitrateKbps shouldBe 4_500
            stream.technical.transcodeProgress shouldBe 42.5
            stream.technical.transcodeSpeed shouldBe 3.4
        }

        test("detects software transcode when HW requested fell back and maps direct stream remux") {
            val swResponse = MiruJson.decodeFromString<PlexSessionsResponse>(PlexFixtures.episodeSwTranscodeJson)
            val swStream = PlexMapper.mapSessions(swResponse.mediaContainer).single()
            swStream.state shouldBe PlaybackState.BUFFERING
            swStream.technical.decision shouldBe StreamDecision.TRANSCODE
            swStream.technical.isHwTranscode shouldBe false
            // With no Media element, the source codecs come from the transcode session.
            swStream.technical.videoCodec shouldBe "hevc"
            swStream.technical.transcodeVideoCodec shouldBe "h264"
            swStream.technical.audioCodec shouldBe "truehd"
            swStream.technical.transcodeAudioCodec shouldBe "opus"
            swStream.technical.subtitleDecision shouldBe null

            val remuxResponse = MiruJson.decodeFromString<PlexSessionsResponse>(PlexFixtures.directStreamRemuxJson)
            val remuxStream = PlexMapper.mapSessions(remuxResponse.mediaContainer).single()
            remuxStream.technical.decision shouldBe StreamDecision.DIRECT_STREAM
            remuxStream.technical.videoDecision shouldBe StreamDecision.DIRECT_STREAM
            remuxStream.technical.audioDecision shouldBe StreamDecision.DIRECT_STREAM
            remuxStream.technical.isHwTranscode shouldBe false
            remuxStream.technical.videoCodec shouldBe "h264"
            remuxStream.technical.transcodeVideoCodec shouldBe null
            remuxStream.technical.container shouldBe null
            remuxStream.technical.transcodeContainer shouldBe "mp4"
        }

        test("treats a '*' transcode codec as unknown") {
            val response = MiruJson.decodeFromString<PlexSessionsResponse>(PlexFixtures.episodeSwTranscodeJson)
            val metadata = response.mediaContainer.metadata.orEmpty().single()
            metadata.transcodeSession = metadata.transcodeSession?.copy(sourceVideoCodec = "*", videoCodec = "*")
            val tech = PlexMapper.mapSession(metadata).technical
            tech.videoCodec shouldBe null
            tech.transcodeVideoCodec shouldBe null
        }

        test("never marks audio-only transcode as HW transcode even when Plex reports transcodeHwRequested") {
            val response = MiruJson.decodeFromString<PlexSessionsResponse>(PlexFixtures.episodeSwTranscodeJson)
            val metadata = response.mediaContainer.metadata.orEmpty().single()
            metadata.transcodeSession =
                metadata.transcodeSession?.copy(
                    videoDecision = "copy",
                    audioDecision = "transcode",
                    transcodeHwRequested = true,
                    transcodeHwFullPipeline = null,
                    transcodeHwEncoding = null,
                )
            val tech = PlexMapper.mapSession(metadata).technical
            tech.decision shouldBe StreamDecision.TRANSCODE
            tech.videoDecision shouldBe StreamDecision.DIRECT_STREAM
            tech.audioDecision shouldBe StreamDecision.TRANSCODE
            tech.isHwTranscode shouldBe false
        }

        test("maps Plexamp music track and Live TV with missing duration and Media") {
            val trackResponse = MiruJson.decodeFromString<PlexSessionsResponse>(PlexFixtures.musicTrackJson)
            val track = PlexMapper.mapSessions(trackResponse.mediaContainer).single()
            track.media.mediaType shouldBe MediaType.TRACK
            track.media.title shouldBe "Resonance"
            track.media.parentTitle shouldBe "Odyssey"
            track.media.grandparentTitle shouldBe "HOME"
            track.media.parentIndex shouldBe 1
            track.media.index shouldBe 5
            track.technical.decision shouldBe StreamDecision.DIRECT_PLAY
            track.technical.audioCodec shouldBe "flac"
            track.technical.videoCodec.shouldBeNull()

            val liveResponse = MiruJson.decodeFromString<PlexSessionsResponse>(PlexFixtures.liveTvMissingFieldsJson)
            val live = PlexMapper.mapSessions(liveResponse.mediaContainer).single()
            live.media.mediaType shouldBe MediaType.LIVE_TV
            live.media.title shouldBe "Evening News"
            live.media.grandparentTitle shouldBe "NHK General"
            live.media.durationMs.shouldBeNull()
            live.player.location shouldBe StreamLocation.LAN
            live.player.isLocal shouldBe true
            live.technical.decision shouldBe StreamDecision.DIRECT_PLAY
            live.technical.videoCodec.shouldBeNull()
        }

        test("maps Plex Live TV EPG beginsAt/endsAt windows, channel fallbacks, and channelThumb") {
            val nowMs = 1_750_001_800_000L // 30 minutes after beginsAt (1_750_000_000)
            val metadata =
                MiruJson.decodeFromString<PlexMetadataDto>(
                    """{
                        "ratingKey": "live-prog-1",
                        "sessionKey": "42",
                        "type": "episode",
                        "title": "SportsCenter",
                        "grandparentTitle": "SportsCenter",
                        "live": "1",
                        "channelTitle": "ESPN HD",
                        "channelCallSign": "ESPN",
                        "channelVcn": "206",
                        "channelThumb": "/library/metadata/ch-206/thumb",
                        "beginsAt": 1750000000,
                        "endsAt": 1750003600,
                        "viewOffset": 0,
                        "User": { "id": "2002", "title": "yuki" },
                        "Player": { "machineIdentifier": "atv-1", "title": "Living Room", "local": true },
                        "Session": { "id": "sess-live-1", "location": "lan" }
                    }""",
                )

            val mapped = PlexMapper.mapSession(metadata, nowMs = nowMs)
            mapped.media.mediaType shouldBe MediaType.LIVE_TV
            mapped.media.grandparentTitle shouldBe "ESPN HD"
            mapped.media.title shouldBe "SportsCenter"
            mapped.media.thumbPath shouldBe "/library/metadata/ch-206/thumb"
            mapped.media.durationMs shouldBe 3_600_000L
            mapped.viewOffsetMs shouldBe 1_800_000L

            // Fallback to VCN and channelArt when channelTitle/callsign/channelThumb are absent
            val vcnMetadata =
                MiruJson.decodeFromString<PlexMetadataDto>(
                    """{
                        "ratingKey": "live-prog-2",
                        "sessionKey": "43",
                        "type": "episode",
                        "title": "SportsCenter",
                        "live": "1",
                        "channelVcn": "7.1",
                        "channelArt": "/library/metadata/ch-7/art",
                        "User": { "id": "2002", "title": "yuki" },
                        "Player": { "machineIdentifier": "atv-1", "title": "Living Room", "local": true },
                        "Session": { "id": "sess-live-2", "location": "lan" }
                    }""",
                )
            val vcnOnly = PlexMapper.mapSession(vcnMetadata, nowMs = nowMs)
            vcnOnly.media.grandparentTitle shouldBe "Channel 7.1"
            vcnOnly.media.thumbPath.shouldBeNull()
            vcnOnly.media.artPath shouldBe "/library/metadata/ch-7/art"
            vcnOnly.media.durationMs.shouldBeNull()
            vcnOnly.viewOffsetMs shouldBe 0L
        }

        test("maps Plex Live TV Media attributes, prefers EPG offset over tune-in viewOffset, preserves show title, and skips DVR items") {
            val nowMs = 1_750_001_800_000L // 30 minutes after beginsAt (1_750_000_000)

            // Live TV where channel metadata and EPG window live on <Media protocol="livetv"> + episode with "Season 35"
            val mediaLiveTv =
                MiruJson.decodeFromString<PlexMetadataDto>(
                    """{
                        "ratingKey": "live-simpsons-1",
                        "sessionKey": "55",
                        "type": "episode",
                        "title": "Bart's Brain",
                        "parentTitle": "Season 35",
                        "grandparentTitle": "The Simpsons",
                        "viewOffset": 15000,
                        "Media": [
                          {
                            "protocol": "livetv",
                            "channelTitle": "FOX HD",
                            "channelCallSign": "FOX",
                            "channelThumb": "/library/metadata/ch-5/thumb",
                            "channelArt": "/library/metadata/ch-5/art",
                            "beginsAt": 1750000000,
                            "endsAt": 1750003600,
                            "selected": true
                          }
                        ],
                        "User": { "id": "2002", "title": "yuki" },
                        "Player": { "machineIdentifier": "atv-1", "title": "Living Room", "local": true },
                        "Session": { "id": "sess-live-media", "location": "lan" }
                    }""",
                )
            val mappedLive = PlexMapper.mapSession(mediaLiveTv, nowMs = nowMs)
            mappedLive.media.mediaType shouldBe MediaType.LIVE_TV
            mappedLive.media.grandparentTitle shouldBe "FOX HD"
            mappedLive.media.title shouldBe "The Simpsons"
            mappedLive.media.parentTitle shouldBe "Bart's Brain"
            mappedLive.media.thumbPath shouldBe "/library/metadata/ch-5/thumb"
            mappedLive.media.artPath shouldBe "/library/metadata/ch-5/art"
            mappedLive.media.durationMs shouldBe 3_600_000L
            // Prefers EPG broadcast offset (30m) over tune-in viewOffset (15s)
            mappedLive.viewOffsetMs shouldBe 1_800_000L

            // Recorded DVR library episode with live="0" and channelTitle="CBS" must stay EPISODE, NOT LIVE_TV
            val dvrEpisode =
                MiruJson.decodeFromString<PlexMetadataDto>(
                    """{
                        "ratingKey": "dvr-ep-1",
                        "sessionKey": "56",
                        "type": "episode",
                        "title": "60 Minutes Special",
                        "parentTitle": "Season 58",
                        "grandparentTitle": "60 Minutes",
                        "live": "0",
                        "librarySectionID": "2",
                        "channelTitle": "CBS",
                        "duration": 3600000,
                        "viewOffset": 120000,
                        "User": { "id": "2002", "title": "yuki" },
                        "Player": { "machineIdentifier": "atv-1", "title": "Living Room", "local": true }
                    }""",
                )
            val mappedDvrEpisode = PlexMapper.mapSession(dvrEpisode, nowMs = nowMs)
            mappedDvrEpisode.media.mediaType shouldBe MediaType.EPISODE
            mappedDvrEpisode.media.title shouldBe "60 Minutes Special"
            mappedDvrEpisode.media.grandparentTitle shouldBe "60 Minutes"
            mappedDvrEpisode.viewOffsetMs shouldBe 120_000L
            PlexMapper.mapLibraryItem("2", dvrEpisode).mediaType shouldBe MediaType.EPISODE

            // Recorded DVR movie without explicit live flag but with librarySectionID stays MOVIE
            val dvrMovie =
                MiruJson.decodeFromString<PlexMetadataDto>(
                    """{
                        "ratingKey": "dvr-mov-1",
                        "type": "movie",
                        "title": "Heat",
                        "librarySectionID": "1",
                        "channelTitle": "HBO"
                    }""",
                )
            PlexMapper.mapMediaType(dvrMovie) shouldBe MediaType.MOVIE
        }

        test("normalizes local owner User.id == 1 consistently with owner metadata") {
            val response = MiruJson.decodeFromString<PlexSessionsResponse>(PlexFixtures.localOwnerSessionJson)
            val resolvedOwner =
                MediaUser(
                    externalId = "99887766",
                    username = "kerrlab",
                    displayName = "Alex Kerr",
                    email = "alex@kerrlab.app",
                    thumbUrl = "https://plex.tv/users/owner/avatar",
                    isAdmin = true,
                )

            val normalized = PlexMapper.mapSessions(response.mediaContainer, ownerUser = resolvedOwner).single()
            normalized.user.externalId shouldBe "99887766"
            normalized.user.username shouldBe "kerrlab"
            normalized.user.thumbUrl shouldBe "https://plex.tv/users/owner/avatar"

            val unnormalized = PlexMapper.mapSessions(response.mediaContainer, ownerUser = null).single()
            unnormalized.user.externalId shouldBe "1"
            unnormalized.user.username shouldBe "Local Admin"
        }

        test("merges /accounts with optional plex.tv user and friends and filters dummy id 0") {
            val accounts = MiruJson.decodeFromString<PlexAccountsResponse>(PlexFixtures.accountsJson).mediaContainer.account.orEmpty()
            val tvUser = MiruJson.decodeFromString<PlexTvUserDto>(PlexFixtures.plexTvUserJson)
            val tvFriends = PlexTvUsersXmlParser.parse(PlexFixtures.plexTvUsersXml)

            val offlineUsers = PlexMapper.mapUsers(accounts)
            offlineUsers shouldHaveSize 3
            offlineUsers[0] shouldBe MediaUser(externalId = "1", username = "kerrlab", displayName = "kerrlab", isAdmin = true)
            offlineUsers[1] shouldBe MediaUser(externalId = "2002", username = "yuki", displayName = "yuki", isAdmin = false)
            offlineUsers[2] shouldBe MediaUser(externalId = "3003", username = "managed_kid", displayName = "managed_kid", isAdmin = false)

            val onlineUsers = PlexMapper.mapUsers(accounts, tvUser, tvFriends)
            onlineUsers shouldHaveSize 3
            onlineUsers[0] shouldBe
                MediaUser(
                    externalId = "99887766",
                    username = "kerrlab",
                    displayName = "Alex Kerr",
                    email = "alex@kerrlab.app",
                    thumbUrl = "https://plex.tv/users/owner/avatar",
                    isAdmin = true,
                )
            onlineUsers[1] shouldBe
                MediaUser(
                    externalId = "2002",
                    username = "yuki",
                    displayName = "Yuki Tanaka",
                    email = "yuki@example.com",
                    thumbUrl = "https://plex.tv/users/yuki/avatar",
                    isAdmin = false,
                )
            onlineUsers[2].externalId shouldBe "3003"
            onlineUsers[2].isAdmin shouldBe false
        }

        test("captures thumbUrl from local /accounts for owner fallback and managed/home users") {
            val accountsWithThumbs =
                listOf(
                    PlexAccountDto(id = 1L, name = "kerrlab", thumb = "https://plex.tv/users/local-owner/avatar"),
                    PlexAccountDto(id = 3003L, name = "managed_kid", thumb = "https://plex.tv/users/managed/avatar"),
                )
            val tvUserWithoutThumb = PlexTvUserDto(id = 99887766L, username = "kerrlab", thumb = null)

            val mapped = PlexMapper.mapUsers(accounts = accountsWithThumbs, plexTvUser = tvUserWithoutThumb)
            mapped shouldHaveSize 2
            mapped[0].externalId shouldBe "99887766"
            mapped[0].thumbUrl shouldBe "https://plex.tv/users/local-owner/avatar"
            mapped[1].externalId shouldBe "3003"
            mapped[1].thumbUrl shouldBe "https://plex.tv/users/managed/avatar"
        }

        test("filters unnamed and id-as-name numeric /accounts stubs while keeping plex.tv matches and managed users") {
            val accounts =
                MiruJson
                    .decodeFromString<PlexAccountsResponse>(PlexFixtures.accountsWithNumericGhostsJson)
                    .mediaContainer
                    .account
                    .orEmpty()
            val tvUser = MiruJson.decodeFromString<PlexTvUserDto>(PlexFixtures.plexTvUserJson)
            val tvFriends = PlexTvUsersXmlParser.parse(PlexFixtures.plexTvUsersXml)

            val mapped = PlexMapper.mapUsers(accounts = accounts, plexTvUser = tvUser, plexTvFriends = tvFriends)
            mapped.map { it.externalId to it.username } shouldBe
                listOf(
                    "99887766" to "kerrlab",
                    "2002" to "yuki",
                    "3003" to "managed_kid",
                )

            val offlineMapped = PlexMapper.mapUsers(accounts = accounts)
            offlineMapped.map { it.externalId to it.username } shouldBe
                listOf(
                    "1" to "kerrlab",
                    "3003" to "managed_kid",
                )
        }

        test("keeps only the owner, users the server is shared with, and Plex Home members when the share list is known") {
            val accounts =
                MiruJson
                    .decodeFromString<PlexAccountsResponse>(PlexFixtures.accountsWithFormerUsersJson)
                    .mediaContainer
                    .account
                    .orEmpty()
            val tvUser = MiruJson.decodeFromString<PlexTvUserDto>(PlexFixtures.plexTvUserJson)
            // 4004 is still a plex.tv friend but lost the share; 5005 is neither a friend nor shared.
            val roster =
                PlexTvUsersXmlParser.parse(PlexFixtures.plexTvUsersWithUnsharedFriendXml) +
                    listOf(
                        PlexTvFriendDto(id = 6006L, username = "friend_without_share"),
                        PlexTvFriendDto(id = 7007L, username = "shared_not_yet_seen", title = "Shared Not Yet Seen"),
                    )
            // 3003 has no share of its own here: Plex Home members are kept anyway.
            val shares = setOf(2002L, 7007L)

            val mapped = PlexMapper.mapUsers(accounts = accounts, plexTvUser = tvUser, plexTvFriends = roster, sharedUserIds = shares)

            mapped.map { it.externalId to it.isAdmin } shouldBe
                listOf(
                    "99887766" to true,
                    "2002" to false,
                    "3003" to false,
                    "7007" to false,
                )
            mapped.first { it.externalId == "7007" }.displayName shouldBe "Shared Not Yet Seen"
        }

        test("an empty share list keeps only the owner and Plex Home members") {
            val accounts =
                MiruJson
                    .decodeFromString<PlexAccountsResponse>(PlexFixtures.accountsWithFormerUsersJson)
                    .mediaContainer
                    .account
                    .orEmpty()
            val tvUser = MiruJson.decodeFromString<PlexTvUserDto>(PlexFixtures.plexTvUserJson)
            val roster = PlexTvUsersXmlParser.parse(PlexFixtures.plexTvUsersWithUnsharedFriendXml)

            PlexMapper
                .mapUsers(accounts = accounts, plexTvUser = tvUser, plexTvFriends = roster, sharedUserIds = emptySet())
                .map { it.externalId } shouldBe listOf("99887766", "3003")
        }

        test("keeps every named /accounts entry when the plex.tv friends list is unavailable, even if the share list answered") {
            val accounts =
                MiruJson
                    .decodeFromString<PlexAccountsResponse>(PlexFixtures.accountsWithFormerUsersJson)
                    .mediaContainer
                    .account
                    .orEmpty()

            val mapped = PlexMapper.mapUsers(accounts = accounts, plexTvFriends = null, sharedUserIds = setOf(2002L, 5005L))

            mapped.map { it.externalId } shouldBe listOf("1", "2002", "3003", "4004", "5005")
            mapped.first { it.externalId == "5005" }.thumbUrl shouldBe "https://plex.tv/users/ex/avatar"
        }

        test("falls back to the plex.tv friends list when the share list is unavailable") {
            val accounts =
                MiruJson
                    .decodeFromString<PlexAccountsResponse>(PlexFixtures.accountsWithFormerUsersJson)
                    .mediaContainer
                    .account
                    .orEmpty()
            val tvUser = MiruJson.decodeFromString<PlexTvUserDto>(PlexFixtures.plexTvUserJson)
            // The roster lists the shared friend 2002 and the managed Home user 3003, but not 4004 or 5005.
            val roster = PlexTvUsersXmlParser.parse(PlexFixtures.plexTvUsersXml)

            val mapped = PlexMapper.mapUsers(accounts = accounts, plexTvUser = tvUser, plexTvFriends = roster)

            mapped.map { it.externalId to it.isAdmin } shouldBe
                listOf(
                    "99887766" to true,
                    "2002" to false,
                    "3003" to false,
                )
        }

        test("without a share list, an empty roster keeps only the owner and an unknown one keeps every named account") {
            val accounts =
                MiruJson
                    .decodeFromString<PlexAccountsResponse>(PlexFixtures.accountsWithFormerUsersJson)
                    .mediaContainer
                    .account
                    .orEmpty()
            val tvUser = MiruJson.decodeFromString<PlexTvUserDto>(PlexFixtures.plexTvUserJson)

            val emptyRoster = PlexMapper.mapUsers(accounts = accounts, plexTvUser = tvUser, plexTvFriends = emptyList())
            emptyRoster.map { it.externalId } shouldBe listOf("99887766")
            emptyRoster.single().isAdmin shouldBe true

            val unknownRoster = PlexMapper.mapUsers(accounts = accounts, plexTvUser = tvUser, plexTvFriends = null)
            unknownRoster.map { it.externalId } shouldBe listOf("99887766", "2002", "3003", "4004", "5005")
            unknownRoster.first { it.externalId == "5005" }.thumbUrl shouldBe "https://plex.tv/users/ex/avatar"

            // Without plex.tv at all the local owner keeps id "1" and nothing is filtered by roster.
            PlexMapper.mapUsers(accounts = accounts).map { it.externalId } shouldBe listOf("1", "2002", "3003", "4004", "5005")
        }

        test("reuses fallbackOwner and omits local id 1 when allowLocalOwnerFallback is false") {
            val accounts =
                listOf(
                    PlexAccountDto(id = 1L, name = "kerrlab", thumb = "https://plex.tv/users/local-owner/avatar"),
                    PlexAccountDto(id = 2002L, name = "yuki"),
                )
            val cachedOwner =
                MediaUser(
                    externalId = "99887766",
                    username = "kerrlab",
                    displayName = "Alex Kerr",
                    email = "alex@kerrlab.app",
                    thumbUrl = null,
                    isAdmin = true,
                )

            val withFallback =
                PlexMapper.mapUsers(
                    accounts = accounts,
                    plexTvUser = null,
                    fallbackOwner = cachedOwner,
                    allowLocalOwnerFallback = false,
                )
            withFallback.map { it.externalId } shouldBe listOf("99887766", "2002")
            withFallback.first().thumbUrl shouldBe "https://plex.tv/users/local-owner/avatar"

            val withoutLocalAccount =
                PlexMapper.mapUsers(
                    accounts = listOf(PlexAccountDto(id = 2002L, name = "yuki")),
                    plexTvUser = null,
                    fallbackOwner = cachedOwner,
                    allowLocalOwnerFallback = false,
                )
            withoutLocalAccount.map { it.externalId } shouldBe listOf("2002", "99887766")

            val withoutFallback =
                PlexMapper.mapUsers(
                    accounts = accounts,
                    plexTvUser = null,
                    fallbackOwner = null,
                    allowLocalOwnerFallback = false,
                )
            withoutFallback.map { it.externalId } shouldBe listOf("2002")
        }

        test("adds plex.tv roster friends who are not in /accounts yet and keeps their merged identity") {
            val accounts = listOf(PlexAccountDto(id = 1L, name = "kerrlab"))
            val roster =
                listOf(
                    PlexTvFriendDto(id = 6006L, username = "new_friend", title = "New Friend", email = "new@example.com"),
                    PlexTvFriendDto(id = 7007L),
                )

            val mapped = PlexMapper.mapUsers(accounts = accounts, plexTvFriends = roster)

            mapped.map { it.externalId } shouldBe listOf("1", "6006")
            mapped[1] shouldBe
                MediaUser(
                    externalId = "6006",
                    username = "new_friend",
                    displayName = "New Friend",
                    email = "new@example.com",
                    isAdmin = false,
                )
        }

        test("PlexTvUsersXmlParser returns an empty roster for an empty MediaContainer and rejects other root elements") {
            PlexTvUsersXmlParser.parse(PlexFixtures.plexTvEmptyUsersXml).shouldBeEmpty()

            shouldThrow<IllegalArgumentException> {
                PlexTvUsersXmlParser.parse("""<errors><error code="1001" message="User could not be authenticated"/></errors>""")
            }
            shouldThrow<IllegalArgumentException> {
                PlexTvUsersXmlParser.parse("""<users><user id="2002" username="yuki"/></users>""")
            }
        }

        test("PlexTvUsersXmlParser parses shared/managed users and rejects XXE DOCTYPE declarations") {
            val parsed = PlexTvUsersXmlParser.parse(PlexFixtures.plexTvUsersXml)
            parsed shouldHaveSize 2
            parsed[0] shouldBe
                PlexTvFriendDto(
                    id = 2002L,
                    uuid = "yuki-uuid-2",
                    username = "yuki",
                    title = "Yuki Tanaka",
                    email = "yuki@example.com",
                    thumb = "https://plex.tv/users/yuki/avatar",
                )
            parsed[1] shouldBe
                PlexTvFriendDto(
                    id = 3003L,
                    uuid = null,
                    username = null,
                    title = "managed_kid",
                    email = null,
                    thumb = "https://plex.tv/users/managed/avatar",
                    home = true,
                )

            val xxeXml =
                """
                <?xml version="1.0"?>
                <!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
                <MediaContainer><User id="2002" username="&xxe;" /></MediaContainer>
                """.trimIndent()
            shouldThrow<IllegalArgumentException> {
                PlexTvUsersXmlParser.parse(xxeXml)
            }
        }

        test("maps library sections and paginated library items") {
            val sectionsResponse = MiruJson.decodeFromString<PlexLibrarySectionsResponse>(PlexFixtures.librarySectionsJson)
            val sections = PlexMapper.mapLibrarySections(sectionsResponse.mediaContainer)
            sections shouldHaveSize 5
            sections.map { it.type } shouldBe
                listOf(
                    LibrarySectionType.MOVIE,
                    LibrarySectionType.SHOW,
                    LibrarySectionType.ARTIST,
                    LibrarySectionType.PHOTO,
                    LibrarySectionType.OTHER,
                )

            val itemsResponse = MiruJson.decodeFromString<PlexLibraryItemsResponse>(PlexFixtures.libraryItemsPageJson)
            val page = PlexMapper.mapLibraryItemsPage(sectionKey = "1", requestedStart = 0, container = itemsResponse.mediaContainer)
            page.totalSize shouldBe 412
            page.offset shouldBe 20
            page.items shouldHaveSize 2

            val movie = page.items[0]
            movie.ratingKey shouldBe "12345"
            movie.sectionKey shouldBe "1"
            movie.mediaType shouldBe MediaType.MOVIE
            movie.fileSizeBytes shouldBe 11_718_750_000L
            movie.videoResolution shouldBe "1080"
            movie.videoCodec shouldBe "h264"
            movie.audioCodec shouldBe "dts"
            movie.addedAtEpochSeconds shouldBe 1_700_000_000L
            movie.grandparentRatingKey.shouldBeNull()

            val episode = page.items[1]
            episode.mediaType shouldBe MediaType.EPISODE
            episode.grandparentRatingKey shouldBe "54000"
            episode.parentTitle shouldBe "Season 5"
            episode.grandparentTitle shouldBe "Breaking Bad"
            episode.videoCodec shouldBe "hevc"
            episode.audioCodec shouldBe "eac3"
            episode.fileSizeBytes shouldBe 8_500_000_000L
        }

        test("ArtworkData implements value equality and safe toString") {
            val a1 = ArtworkData(byteArrayOf(1, 2, 3), "image/jpeg")
            val a2 = ArtworkData(byteArrayOf(1, 2, 3), "image/jpeg")
            val b = ArtworkData(byteArrayOf(4, 5, 6), "image/png")

            a1 shouldBe a2
            a1.hashCode() shouldBe a2.hashCode()
            a1 shouldNotBe b
            a1.toString() shouldBe "ArtworkData(size=3, contentType=image/jpeg)"
        }

        test("maps rich movie, episode, season, and show metadata details") {
            val movieDto =
                MiruJson
                    .decodeFromString<PlexLibraryItemsResponse>(PlexFixtures.movieMetadataDetailsJson)
                    .mediaContainer
                    .metadata!!
                    .single()
            val movie = PlexMapper.mapMediaItemDetails(movieDto)
            movie.ratingKey shouldBe "12345"
            movie.mediaType shouldBe MediaType.MOVIE
            movie.title shouldBe "Spirited Away"
            movie.originallyAvailableAt shouldBe "2001-07-20"
            movie.studio shouldBe "Studio Ghibli"
            movie.contentRating shouldBe "PG"
            movie.genres shouldBe listOf("Animation", "Fantasy")
            movie.directors shouldBe listOf("Hayao Miyazaki")
            movie.librarySectionId shouldBe "1"
            movie.librarySectionTitle shouldBe "Movies"
            movie.technical?.videoResolution shouldBe "1080"
            movie.technical?.videoCodec shouldBe "h264"
            movie.technical?.videoProfile shouldBe "high"
            movie.technical?.audioCodec shouldBe "dts"
            movie.technical?.audioChannels shouldBe 6
            movie.technical?.container shouldBe "mkv"
            movie.technical?.bitrateKbps shouldBe 14000
            movie.technical?.fileSizeBytes shouldBe 11_718_750_000L
            movie.technical?.subtitleLanguages shouldBe listOf("English", "Japanese")
            movie.series.shouldBeNull()
            movie.season.shouldBeNull()

            val episodeDto =
                MiruJson
                    .decodeFromString<PlexLibraryItemsResponse>(PlexFixtures.episodeMetadataDetailsJson)
                    .mediaContainer
                    .metadata!!
                    .single()
            val seasonDto =
                MiruJson
                    .decodeFromString<PlexLibraryItemsResponse>(PlexFixtures.seasonMetadataDetailsJson)
                    .mediaContainer
                    .metadata!!
                    .single()
            val showDto =
                MiruJson
                    .decodeFromString<PlexLibraryItemsResponse>(PlexFixtures.showMetadataDetailsJson)
                    .mediaContainer
                    .metadata!!
                    .single()

            val episode = PlexMapper.mapMediaItemDetails(episodeDto, parentSeason = seasonDto, grandparentSeries = showDto)
            episode.mediaType shouldBe MediaType.EPISODE
            episode.series?.ratingKey shouldBe "54000"
            episode.series?.title shouldBe "Breaking Bad"
            episode.series?.studio shouldBe "AMC"
            episode.series?.seasonCount shouldBe 5
            episode.series?.episodeCount shouldBe 62
            episode.series?.genres shouldBe listOf("Crime", "Drama")
            episode.series?.hasThumb shouldBe true
            episode.season?.ratingKey shouldBe "54300"
            episode.season?.title shouldBe "Season 5"
            episode.season?.seasonIndex shouldBe 5
            episode.season?.episodeCount shouldBe 16
            episode.season?.currentEpisodeIndex shouldBe 14
            episode.season?.hasThumb shouldBe true
            episode.technical?.videoProfile shouldBe "main 10"
            episode.technical?.subtitleLanguages shouldBe listOf("eng")

            val season = PlexMapper.mapMediaItemDetails(seasonDto, grandparentSeries = showDto)
            season.mediaType shouldBe MediaType.SEASON
            season.series?.title shouldBe "Breaking Bad"
            season.season?.seasonIndex shouldBe 5
            season.season?.currentEpisodeIndex.shouldBeNull()

            val show = PlexMapper.mapMediaItemDetails(showDto)
            show.mediaType shouldBe MediaType.SHOW
            show.series?.seasonCount shouldBe 5
            show.series?.episodeCount shouldBe 62
            show.season.shouldBeNull()
            show.technical.shouldBeNull()
        }

        test("resolves generic framework player platforms like Plezy Flutter to concrete OS from PlexPlayerDto metadata") {
            fun mappedPlatform(playerJson: String): String? =
                PlexMapper
                    .mapSession(
                        MiruJson.decodeFromString<PlexMetadataDto>(
                            """{"ratingKey":"99","sessionKey":"1","type":"movie","title":"Dune","Player":$playerJson}""",
                        ),
                    ).player
                    .platform

            mappedPlatform(
                """{"machineIdentifier":"m1","product":"Plezy","platform":"Flutter",""" +
                    """"platformVersion":"macOS 15.2","device":"MacBook Pro","title":"Desk"}""",
            ) shouldBe "macOS"
            mappedPlatform(
                """{"machineIdentifier":"m2","product":"Plezy","platform":"Flutter",""" +
                    """"model":"AppleTV14,1","vendor":"Apple","title":"Living Room"}""",
            ) shouldBe "tvOS"
            mappedPlatform(
                """{"machineIdentifier":"m3","product":"Plezy","platform":"Flutter","title":"John's iPhone"}""",
            ) shouldBe "iOS"
            mappedPlatform(
                """{"machineIdentifier":"m4","product":"Plezy","platform":"Flutter","title":"Living Room"}""",
            ) shouldBe "Flutter"
            mappedPlatform(
                """{"machineIdentifier":"m5","product":"Plezy","platform":"Generic","title":"Living Room"}""",
            ).shouldBeNull()
            mappedPlatform(
                """{"machineIdentifier":"m6","product":"Plex for Android (TV)","platform":"Android",""" +
                    """"device":"SHIELD Android TV","title":"SHIELD"}""",
            ) shouldBe "Android TV"
            mappedPlatform(
                """{"machineIdentifier":"m7","product":"Plexamp","platform":"Android","device":"Pixel 9","title":"Pixel 9"}""",
            ) shouldBe "Android"
        }

        test("mapLibraryItem parses genres, directors, top-10 cast, and studio from Plex metadata") {
            val rolesJson =
                (1..12).joinToString(",") { idx -> """{"tag":"Actor $idx"}""" } +
                    """,{"tag":"Actor 1"},{"tag":"   "}"""
            val metadata =
                MiruJson.decodeFromString<PlexMetadataDto>(
                    """
                    {
                      "ratingKey": "555",
                      "type": "movie",
                      "title": "Dune",
                      "year": 2021,
                      "studio": " Warner Bros. ",
                      "Genre": [{"tag": "Sci-Fi"}, {"tag": "Adventure"}, {"tag": "Sci-Fi"}, {"tag": ""}],
                      "Director": [{"tag": "Denis Villeneuve"}, {"tag": "  "}],
                      "Role": [$rolesJson]
                    }
                    """.trimIndent(),
                )
            val item = PlexMapper.mapLibraryItem(sectionKey = "1", metadata = metadata)
            item.genres shouldBe listOf("Sci-Fi", "Adventure")
            item.directors shouldBe listOf("Denis Villeneuve")
            item.cast shouldBe (1..10).map { "Actor $it" }
            item.studio shouldBe "Warner Bros."
        }

        test("maps artist and album MediaTypes and falls back to audio stream bitrate on music tracks") {
            val artistDto =
                MiruJson.decodeFromString<PlexMetadataDto>(
                    """{"ratingKey":"art-1","type":"artist","title":"Nujabes","librarySectionID":3,"librarySectionTitle":"Music"}""",
                )
            val albumDto =
                MiruJson.decodeFromString<PlexMetadataDto>(
                    """{"ratingKey":"alb-1","type":"album","title":"Modal Soul",""" +
                        """"parentTitle":"Nujabes","parentRatingKey":"art-1","year":2005}""",
                )
            val trackDto =
                MiruJson.decodeFromString<PlexMetadataDto>(
                    """
                    {
                      "ratingKey": "trk-1",
                      "sessionKey": "42",
                      "type": "track",
                      "title": "Feather",
                      "parentTitle": "Modal Soul",
                      "grandparentTitle": "Nujabes",
                      "duration": 175000,
                      "Media": [
                        {
                          "container": "flac",
                          "audioCodec": "flac",
                          "audioChannels": 2,
                          "Part": [
                            {
                              "size": 21000000,
                              "Stream": [
                                {"streamType": 2, "codec": "flac", "channels": 2, "bitrate": 980, "decision": "directplay"}
                              ]
                            }
                          ]
                        }
                      ]
                    }
                    """.trimIndent(),
                )

            PlexMapper.mapMediaItemDetails(artistDto).mediaType shouldBe MediaType.ARTIST
            PlexMapper.mapMediaItemDetails(albumDto).mediaType shouldBe MediaType.ALBUM
            val trackDetails = PlexMapper.mapMediaItemDetails(trackDto)
            trackDetails.mediaType shouldBe MediaType.TRACK
            trackDetails.technical?.bitrateKbps shouldBe 980
            val trackSession = PlexMapper.mapSession(trackDto)
            trackSession.technical.bitrateKbps shouldBe 980
            trackSession.technical.audioCodec shouldBe "flac"
            trackSession.technical.container shouldBe "flac"
        }

        test("prefers Player.local over stale Session.location when a stream roams between LAN and WAN") {
            val lanToWan =
                MiruJson
                    .decodeFromString<PlexSessionsResponse>(PlexFixtures.movieDirectPlayLanJson)
                    .mediaContainer
                    .metadata
                    .orEmpty()
                    .single()
            lanToWan.player = lanToWan.player?.copy(local = false, address = "185.32.2.114")
            // Session.location stays sticky at "lan" after a LAN -> WAN handoff
            val roamedToWan = PlexMapper.mapSession(lanToWan)
            roamedToWan.player.location shouldBe StreamLocation.WAN
            roamedToWan.player.isLocal shouldBe false
            roamedToWan.player.address shouldBe "185.32.2.114"

            val wanToLan =
                MiruJson
                    .decodeFromString<PlexSessionsResponse>(PlexFixtures.episodeHwTranscodeWanJson)
                    .mediaContainer
                    .metadata
                    .orEmpty()
                    .single()
            wanToLan.player = wanToLan.player?.copy(local = true, address = "192.168.1.145")
            // Session.location stays sticky at "wan" after a WAN -> LAN handoff
            val roamedToLan = PlexMapper.mapSession(wanToLan)
            roamedToLan.player.location shouldBe StreamLocation.LAN
            roamedToLan.player.isLocal shouldBe true
            roamedToLan.player.address shouldBe "192.168.1.145"

            // Falls back to Session.location when Player.local is omitted
            val missingPlayerLocal =
                MiruJson
                    .decodeFromString<PlexSessionsResponse>(PlexFixtures.movieDirectPlayLanJson)
                    .mediaContainer
                    .metadata
                    .orEmpty()
                    .single()
            missingPlayerLocal.player = missingPlayerLocal.player?.copy(local = null)
            val fallbackLan = PlexMapper.mapSession(missingPlayerLocal)
            fallbackLan.player.location shouldBe StreamLocation.LAN
            fallbackLan.player.isLocal shouldBe true

            missingPlayerLocal.session = missingPlayerLocal.session?.copy(location = "wan")
            val fallbackWan = PlexMapper.mapSession(missingPlayerLocal)
            fallbackWan.player.location shouldBe StreamLocation.WAN
            fallbackWan.player.isLocal shouldBe false
        }

        test("preserves full and compressed IPv6 player addresses for WAN and LAN sessions") {
            val fullWanIpv6 = "2001:0db8:85a3:0000:0000:8a2e:0370:7334"
            val ulaLanIpv6 = "fd12:3456:789a::42"

            val wanMetadata =
                MiruJson
                    .decodeFromString<PlexSessionsResponse>(PlexFixtures.episodeHwTranscodeWanJson)
                    .mediaContainer
                    .metadata
                    .orEmpty()
                    .single()
            wanMetadata.player = wanMetadata.player?.copy(local = false, address = fullWanIpv6)
            val wanSession = PlexMapper.mapSession(wanMetadata)
            wanSession.player.location shouldBe StreamLocation.WAN
            wanSession.player.isLocal shouldBe false
            wanSession.player.address shouldBe fullWanIpv6

            val lanMetadata =
                MiruJson
                    .decodeFromString<PlexSessionsResponse>(PlexFixtures.movieDirectPlayLanJson)
                    .mediaContainer
                    .metadata
                    .orEmpty()
                    .single()
            lanMetadata.player = lanMetadata.player?.copy(local = true, address = ulaLanIpv6)
            val lanSession = PlexMapper.mapSession(lanMetadata)
            lanSession.player.location shouldBe StreamLocation.LAN
            lanSession.player.isLocal shouldBe true
            lanSession.player.address shouldBe ulaLanIpv6
        }

        test("handles sparse/blank server identity, libraries, item/details fallbacks, and technical stream fallbacks") {
            val sparseIdentity =
                PlexMapper.mapServerIdentity(
                    PlexServerInfoContainer(
                        machineIdentifier = " ",
                        friendlyName = " ",
                        version = "",
                        platform = " ",
                    ),
                )
            sparseIdentity.machineIdentifier shouldBe "unknown"
            sparseIdentity.friendlyName shouldBe "Plex Media Server"
            sparseIdentity.version shouldBe "unknown"
            sparseIdentity.platform.shouldBeNull()

            val idFallbackName =
                PlexMapper.mapServerIdentity(
                    PlexServerInfoContainer(machineIdentifier = "mach-1", friendlyName = " "),
                )
            idFallbackName.friendlyName shouldBe "mach-1"

            val sections =
                PlexMapper.mapLibrarySections(
                    PlexLibrarySectionsContainer(
                        directory =
                            listOf(
                                PlexDirectoryDto(key = " ", title = "Skip", type = "movie"),
                                PlexDirectoryDto(key = "7", title = " ", type = "movie"),
                            ),
                    ),
                )
            sections.single().title shouldBe "Library 7"

            // Sparse episode + season + technical specs fallbacks (stream height/codec/profile/channels/bitrate/subtitle)
            val sparsePart =
                PlexPartDto(
                    duration = 2_400_000L,
                    container = "mkv",
                    stream =
                        listOf(
                            PlexStreamDto(streamType = 1, codec = "hevc", profile = "main 10", height = 1080, bitrate = 6_000),
                            PlexStreamDto(streamType = 2, codec = "aac", channels = 6, bitrate = 384),
                            PlexStreamDto(
                                streamType = 3,
                                language = " ",
                                languageTag = " ",
                                languageCode = " ",
                                displayTitle = "English (SRT)",
                            ),
                            PlexStreamDto(streamType = 3, language = " ", languageTag = "fr", languageCode = "fre"),
                            PlexStreamDto(streamType = 3, language = " ", languageTag = " ", languageCode = "jpn"),
                        ),
                )
            val sparseMedia =
                PlexMediaDto(
                    id = " ",
                    videoResolution = " ",
                    videoCodec = " ",
                    videoProfile = " ",
                    audioCodec = " ",
                    container = " ",
                    part = listOf(sparsePart),
                )
            val sparseEpisode =
                PlexMetadataDto().apply {
                    ratingKey = "ep-99"
                    type = "episode"
                    title = " "
                    parentTitle = " "
                    parentRatingKey = " "
                    parentIndex = 2
                    grandparentTitle = "Fallback Series"
                    grandparentRatingKey = " "
                    index = 5
                    originallyAvailableAt = " "
                    contentRating = " "
                    studio = " "
                    summary = " "
                    thumb = " "
                    art = " "
                    librarySectionID = " "
                    librarySectionTitle = " "
                    media = listOf(sparseMedia)
                }
            val libItem = PlexMapper.mapLibraryItem("sec-1", sparseEpisode)
            libItem.title shouldBe "Unknown"
            libItem.sectionKey shouldBe "sec-1"
            libItem.durationMs shouldBe 2_400_000L
            libItem.videoCodec shouldBe "hevc"
            libItem.audioCodec shouldBe "aac"
            libItem.studio.shouldBeNull()

            val details = PlexMapper.mapMediaItemDetails(sparseEpisode)
            details.title shouldBe "Unknown"
            details.durationMs shouldBe 2_400_000L
            details.series.shouldNotBeNull().title shouldBe "Fallback Series"
            details.season.shouldNotBeNull().title shouldBe "Season 2"
            val tech = details.technical.shouldNotBeNull()
            tech.videoResolution shouldBe "1080p"
            tech.videoCodec shouldBe "hevc"
            tech.videoProfile shouldBe "main 10"
            tech.audioCodec shouldBe "aac"
            tech.audioChannels shouldBe 6
            tech.container shouldBe "mkv"
            tech.bitrateKbps shouldBe 6_000
            tech.subtitleLanguages shouldBe listOf("English (SRT)", "fr", "jpn")

            // Season item without parentSeries falls back to parentTitle/parentRatingKey
            val sparseSeason =
                PlexMetadataDto().apply {
                    ratingKey = "sea-1"
                    type = "season"
                    title = " "
                    index = 1
                    parentTitle = "Parent Show"
                    parentRatingKey = "show-1"
                    parentThumb = "/thumb/show-1"
                    summary = " "
                }
            val seasonDetails = PlexMapper.mapMediaItemDetails(sparseSeason)
            seasonDetails.series.shouldNotBeNull().hasThumb shouldBe true
            seasonDetails.season.shouldNotBeNull().title shouldBe "Season 1"
        }
    })
