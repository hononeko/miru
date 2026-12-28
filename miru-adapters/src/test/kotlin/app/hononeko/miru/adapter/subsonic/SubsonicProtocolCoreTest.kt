package app.hononeko.miru.adapter.subsonic

import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.http.MAX_UPSTREAM_ARTWORK_BYTES
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

private const val SUBSONIC_BASE_URL = "http://music.local:4533"

private fun subsonicJsonHeaders() = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

class SubsonicProtocolCoreTest :
    FunSpec({
        test("SubsonicAuthSigner uses apiKey without username for Token and per-request salted MD5 for UsernamePassword") {
            var counter = 0
            val signer = SubsonicAuthSigner(saltGenerator = { "salt-${++counter}" })

            val tokenParams = signer.buildAuthParams(ServerCredentials.Token("api-secret-key-999"), "miru-test").toMap()
            tokenParams["apiKey"] shouldBe "api-secret-key-999"
            tokenParams["v"] shouldBe SubsonicAuthSigner.SUBSONIC_API_VERSION
            tokenParams["c"] shouldBe "miru-test"
            tokenParams["f"] shouldBe "json"
            tokenParams.containsKey("u") shouldBe false
            tokenParams.containsKey("t") shouldBe false
            tokenParams.containsKey("s") shouldBe false
            tokenParams.containsKey("p") shouldBe false

            val pwCreds = ServerCredentials.UsernamePassword("alice", "super-secret-pw")
            val first = signer.buildAuthParams(pwCreds).toMap()
            val second = signer.buildAuthParams(pwCreds).toMap()

            first["u"] shouldBe "alice"
            first["s"] shouldBe "salt-1"
            first["t"] shouldBe "6c8ed5810ca7c95a5821c342eb2f88fb"
            first.containsKey("p") shouldBe false
            first.containsKey("apiKey") shouldBe false

            second["s"] shouldBe "salt-2"
            second["t"] shouldNotBe first["t"]

            // Official Subsonic 1.16.1 specification vector: md5("sesame" + "c19b2d")
            val specSigner = SubsonicAuthSigner(saltGenerator = { "c19b2d" })
            val specParams = specSigner.buildAuthParams(ServerCredentials.UsernamePassword("joe", "sesame")).toMap()
            specParams["t"] shouldBe "26719a1196d2a940705a59634eb18eab"

            shouldThrow<IllegalArgumentException> {
                SubsonicAuthSigner(saltGenerator = { "" }).buildAuthParams(pwCreds)
            }

            val preSigned = signer.buildPreSignedAuthParams("alice", "pre-token", "pre-salt").toMap()
            preSigned["u"] shouldBe "alice"
            preSigned["t"] shouldBe "pre-token"
            preSigned["s"] shouldBe "pre-salt"
            preSigned["c"] shouldBe SubsonicAuthSigner.DEFAULT_CLIENT_NAME

            SubsonicAuthSigner.generateRandomSalt().length shouldBe 24
            SubsonicAuthSigner.secretsForRedaction(pwCreds) shouldContainExactly listOf("super-secret-pw")
        }

        test("SubsonicHttpClient maps Subsonic error codes 40..44, 50, 70, and others cleanly without leaking secrets") {
            val secret = "ultra-secret-api-key-42"

            fun clientReturning(body: String): SubsonicHttpClient =
                SubsonicHttpClient(
                    providerName = "opensubsonic",
                    baseUrl = SUBSONIC_BASE_URL,
                    credentials = ServerCredentials.Token(secret),
                    httpClient =
                        createSubsonicHttpClient(
                            engine = MockEngine { respond(body, HttpStatusCode.OK, subsonicJsonHeaders()) },
                        ),
                )

            listOf(40, 41, 42, 43, 44).forEach { code ->
                val err =
                    clientReturning(
                        """{"subsonic-response":{"status":"failed","error":{"code":$code,"message":"Auth failed for apiKey=$secret"}}}""",
                    ).getJson("ping").shouldBeLeft()
                err.shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                err.message shouldNotContain secret
            }

            val forbidden =
                clientReturning(
                    """{"subsonic-response":{"status":"failed","error":{"code":50,"message":"User is not authorized"}}}""",
                ).getJson("getUsers").shouldBeLeft()
            forbidden.shouldBeInstanceOf<MiruError.Forbidden>()

            val notFound =
                clientReturning(
                    """{"subsonic-response":{"status":"failed","error":{"code":70,"message":"Song not found"}}}""",
                ).getJson("getSong").shouldBeLeft()
            notFound.shouldBeInstanceOf<MiruError.NotFound>()

            val generic =
                clientReturning(
                    """{"subsonic-response":{"status":"failed","error":{"code":10,""" +
                        """"message":"Failed for /rest/getSong?t=abc123&s=xyz&jwt=eyJ123"}}}""",
                ).getJson("getSong").shouldBeLeft()
            generic.shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            generic.message shouldNotContain "abc123"
            generic.message shouldNotContain "xyz"
            generic.message shouldNotContain "eyJ123"

            val ioClient =
                SubsonicHttpClient(
                    providerName = "opensubsonic",
                    baseUrl = SUBSONIC_BASE_URL,
                    credentials = ServerCredentials.Token(secret),
                    httpClient =
                        createSubsonicHttpClient(
                            engine = MockEngine { throw IOException("Timeout calling $SUBSONIC_BASE_URL/rest/ping?apiKey=$secret") },
                        ),
                )
            val ioErr = ioClient.getJson("ping").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            ioErr.message shouldNotContain secret
        }

        test("SubsonicHttpClient.getCoverArt maps HTTP 200 JSON error 70 to NotFound and returns binary image bytes on success") {
            val error70Client =
                SubsonicHttpClient(
                    providerName = "opensubsonic",
                    baseUrl = SUBSONIC_BASE_URL,
                    credentials = ServerCredentials.Token("k1"),
                    httpClient =
                        createSubsonicHttpClient(
                            engine =
                                MockEngine {
                                    respond(
                                        """{"subsonic-response":{"status":"failed","error":{"code":70,"message":"Cover art not found"}}}""",
                                        HttpStatusCode.OK,
                                        subsonicJsonHeaders(),
                                    )
                                },
                        ),
                )
            error70Client.getCoverArt("al-missing", size = 300).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

            val okJsonNoBinaryClient =
                SubsonicHttpClient(
                    providerName = "opensubsonic",
                    baseUrl = SUBSONIC_BASE_URL,
                    credentials = ServerCredentials.Token("k1"),
                    httpClient =
                        createSubsonicHttpClient(
                            engine =
                                MockEngine {
                                    respond(
                                        """{"subsonic-response":{"status":"ok","version":"1.16.1"}}""",
                                        HttpStatusCode.OK,
                                        subsonicJsonHeaders(),
                                    )
                                },
                        ),
                )
            okJsonNoBinaryClient.getCoverArt("al-empty").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

            var capturedSize: String? = null
            val imageClient =
                SubsonicHttpClient(
                    providerName = "opensubsonic",
                    baseUrl = SUBSONIC_BASE_URL,
                    credentials = ServerCredentials.Token("k1"),
                    httpClient =
                        createSubsonicHttpClient(
                            engine =
                                MockEngine { req ->
                                    capturedSize = req.url.parameters["size"]
                                    respond(
                                        byteArrayOf(9, 8, 7),
                                        HttpStatusCode.OK,
                                        headersOf(HttpHeaders.ContentType, "image/webp"),
                                    )
                                },
                        ),
                )
            val data = imageClient.getCoverArt("al-1", size = 512).shouldBeRight()
            capturedSize shouldBe "512"
            data.bytes shouldBe byteArrayOf(9, 8, 7)
            data.contentType shouldBe "image/webp"
        }

        test("SubsonicMapper normalizes prefixed keys, mbid GUIDs, server identity, users, library items, and details") {
            SubsonicMapper.parseKey("artist:ar-1") shouldBe (MediaType.ARTIST to "ar-1")
            SubsonicMapper.parseKey("album:al-2") shouldBe (MediaType.ALBUM to "al-2")
            SubsonicMapper.parseKey("track:tr-3") shouldBe (MediaType.TRACK to "tr-3")
            SubsonicMapper.parseKey("unprefixed").shouldBeNull()
            SubsonicMapper.parseKey("artist:").shouldBeNull()

            val thumb = SubsonicMapper.artworkPathForRatingKey("album:al-1", isBackdrop = false)
            val art = SubsonicMapper.artworkPathForRatingKey("album:al-1", isBackdrop = true)
            thumb shouldBe "/rest/getCoverArt/al-1"
            art shouldBe "/rest/getCoverArt/al-1/art"
            SubsonicMapper.extractCoverArtIdFromPath(thumb!!) shouldBe "al-1"
            SubsonicMapper.extractCoverArtIdFromPath(art!!) shouldBe "al-1"
            SubsonicMapper.extractCoverArtIdFromPath("/other/path").shouldBeNull()

            SubsonicMapper.musicBrainzGuid("a74b1b7f-71a5-4011-9441-d0b5e4122711") shouldBe
                "mbid://a74b1b7f-71a5-4011-9441-d0b5e4122711"
            SubsonicMapper.musicBrainzGuid("   ").shouldBeNull()

            val identity1 =
                SubsonicMapper.toServerIdentity(
                    SubsonicResponse(status = "ok", type = "gonic", serverVersion = "0.16.4", version = "1.16.1"),
                    baseUrl = "http://music.local:4533/",
                )
            val identity2 =
                SubsonicMapper.toServerIdentity(
                    SubsonicResponse(status = "ok", type = "gonic", serverVersion = "0.16.4", version = "1.16.1"),
                    baseUrl = "http://MUSIC.LOCAL:4533",
                )
            identity1.machineIdentifier shouldBe identity2.machineIdentifier
            identity1.friendlyName shouldBe "Gonic"
            identity1.version shouldBe "0.16.4"

            val trackDto =
                SubsonicChildDto(
                    id = "tr-1",
                    title = "Paranoid Android",
                    album = "OK Computer",
                    albumId = "al-1",
                    artist = "Radiohead",
                    artistId = "ar-1",
                    track = 2,
                    discNumber = 1,
                    year = 1997,
                    genre = "Alternative",
                    genres = listOf(SubsonicGenreRefDto("Rock"), SubsonicGenreRefDto("Alternative")),
                    size = 42_000_000L,
                    suffix = "FLAC",
                    duration = 383,
                    bitRate = 1024,
                    channelCount = 2,
                    created = "2024-03-10T12:00:00Z",
                    musicBrainzId = "9f9cf187-d6f9-437f-9d98-d59cdbd52757",
                )
            val trackItem = SubsonicMapper.toTrackLibraryItem(trackDto, sectionKey = "1")
            trackItem.ratingKey shouldBe "track:tr-1"
            trackItem.fileSizeBytes shouldBe 42_000_000L
            trackItem.audioCodec shouldBe "flac"
            trackItem.genres shouldContainExactly listOf("Alternative", "Rock")
            trackItem.providerGuid shouldBe "mbid://9f9cf187-d6f9-437f-9d98-d59cdbd52757"
            trackItem.addedAtEpochSeconds.shouldNotBeNull()

            val trackDetails = SubsonicMapper.toTrackDetails(trackDto)
            trackDetails.parentRatingKey shouldBe "album:al-1"
            trackDetails.grandparentRatingKey shouldBe "artist:ar-1"
            trackDetails.technical.shouldNotBeNull().fileSizeBytes shouldBe 42_000_000L
            trackDetails.technical!!.bitrateKbps shouldBe 1024
        }

        test("SubsonicNowPlayingNormalizer filters stale entries and uses OpenSubsonic playbackReport when supported") {
            val normalizer = SubsonicNowPlayingNormalizer()
            val freshDirect =
                SubsonicNowPlayingEntryDto(
                    id = "t1",
                    title = "Time",
                    album = "Inception OST",
                    artist = "Hans Zimmer",
                    duration = 240,
                    minutesAgo = 2,
                    username = "alice",
                    playerId = "7",
                    playerName = "Symfonium",
                    suffix = "flac",
                    positionMs = 95_000L,
                    state = "paused",
                )
            val staleKnownDuration =
                SubsonicNowPlayingEntryDto(
                    id = "t2",
                    title = "Stale Track",
                    duration = 180,
                    minutesAgo = 6, // 360s > 180s + 90s grace
                    username = "alice",
                )
            val staleUnknownDuration =
                SubsonicNowPlayingEntryDto(
                    id = "t3",
                    title = "Stale Unknown Duration",
                    duration = null,
                    minutesAgo = 12, // > 10 min
                    username = "bob",
                )
            val freshTranscode =
                SubsonicNowPlayingEntryDto(
                    id = "t4",
                    title = "Transcoded",
                    duration = 300,
                    minutesAgo = 1,
                    username = "bob",
                    playerName = "Feishin",
                    suffix = "flac",
                    transcodedSuffix = "opus",
                    bitRate = 192,
                )

            val standard =
                normalizer.normalize(
                    listOf(freshDirect, staleKnownDuration, staleUnknownDuration, freshTranscode),
                    supportsPlaybackReport = false,
                    defaultSectionKey = "1",
                )
            standard shouldHaveSize 2
            standard[0].state shouldBe PlaybackState.PLAYING
            standard[0].viewOffsetMs shouldBe 0L
            standard[0].technical.decision shouldBe StreamDecision.DIRECT_PLAY
            standard[0].media.librarySectionId shouldBe "1"
            standard[1].technical.decision shouldBe StreamDecision.TRANSCODE
            standard[1].technical.transcodeAudioCodec shouldBe "opus"

            val withPlaybackReport =
                normalizer.normalize(
                    listOf(freshDirect),
                    supportsPlaybackReport = true,
                )
            withPlaybackReport shouldHaveSize 1
            withPlaybackReport[0].state shouldBe PlaybackState.PAUSED
            withPlaybackReport[0].viewOffsetMs shouldBe 95_000L
        }

        test("SubsonicHttpClient.getCoverArt rejects XML, HTML, and sniffed JSON/XML errors and never attaches raw Throwable cause") {
            val xmlErrClient =
                SubsonicHttpClient(
                    providerName = "opensubsonic",
                    baseUrl = "http://music.local:4533",
                    credentials = ServerCredentials.Token("secret-key-xyz"),
                    httpClient =
                        createSubsonicHttpClient(
                            engine =
                                MockEngine {
                                    respond(
                                        """<?xml version="1.0" encoding="UTF-8"?>""" +
                                            """<subsonic-response status="failed">""" +
                                            """<error code="70" message="Cover art not found"/></subsonic-response>""",
                                        HttpStatusCode.OK,
                                        headersOf(HttpHeaders.ContentType, ContentType.Text.Xml.toString()),
                                    )
                                },
                        ),
                )
            xmlErrClient.getCoverArt("al-missing").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

            val htmlClient =
                SubsonicHttpClient(
                    providerName = "opensubsonic",
                    baseUrl = "http://music.local:4533",
                    credentials = ServerCredentials.Token("secret-key-xyz"),
                    httpClient =
                        createSubsonicHttpClient(
                            engine =
                                MockEngine {
                                    respond(
                                        "<html><body>Login</body></html>",
                                        HttpStatusCode.OK,
                                        headersOf(HttpHeaders.ContentType, ContentType.Text.Html.toString()),
                                    )
                                },
                        ),
                )
            htmlClient.getCoverArt("al-html").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()

            val sniffedJsonClient =
                SubsonicHttpClient(
                    providerName = "opensubsonic",
                    baseUrl = "http://music.local:4533",
                    credentials = ServerCredentials.Token("secret-key-xyz"),
                    httpClient =
                        createSubsonicHttpClient(
                            engine =
                                MockEngine {
                                    respond(
                                        """{"subsonic-response":{"status":"failed","error":{"code":70,"message":"Not found"}}}""",
                                        HttpStatusCode.OK,
                                        headersOf(HttpHeaders.ContentType, ContentType.Application.OctetStream.toString()),
                                    )
                                },
                        ),
                )
            sniffedJsonClient.getCoverArt("al-sniff").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

            val timeoutClient =
                SubsonicHttpClient(
                    providerName = "opensubsonic",
                    baseUrl = "http://music.local:4533",
                    credentials = ServerCredentials.Token("secret-key-xyz"),
                    httpClient =
                        createSubsonicHttpClient(
                            engine =
                                MockEngine {
                                    throw java.io.IOException(
                                        "Timeout on http://music.local:4533/rest/ping?apiKey=secret-key-xyz",
                                    )
                                },
                        ),
                )
            val ioErr = timeoutClient.getJson("ping").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            ioErr.message shouldNotContain "secret-key-xyz"
            ioErr.cause shouldBe null
        }

        test(
            "SubsonicJson tolerates explicit null collections and string/int IDs; " +
                "normalizer hashes non-ASCII playerName and deduplicates",
        ) {
            val payload =
                """{"subsonic-response":{"status":"ok","version":"1.16.1","nowPlaying":{"entry":null},""" +
                    """"users":{"user":[{"username":"alice","adminRole":false,"folder":["1",2]}]},""" +
                    """"musicFolders":{"musicFolder":[{"id":"1","name":"Music"}]}}}"""
            val envelope = SubsonicJson.decodeFromString<SubsonicEnvelope>(payload)
            envelope.response.nowPlaying!!.entry.shouldBeEmpty()
            envelope.response.users!!.user.first().folder shouldBe listOf("1", "2")
            envelope.response.musicFolders!!.musicFolder.first().id shouldBe "1"

            val normalizer = SubsonicNowPlayingNormalizer()
            val nonAscii1 = SubsonicNowPlayingEntryDto(id = "t1", title = "A", username = "alice", playerName = "音楽1", minutesAgo = 0)
            val nonAscii2 = SubsonicNowPlayingEntryDto(id = "t1", title = "A", username = "alice", playerName = "音楽2", minutesAgo = 0)
            val dupOlder = SubsonicNowPlayingEntryDto(id = "t1", title = "A", username = "alice", playerName = "音楽1", minutesAgo = 2)
            val normalized = normalizer.normalize(listOf(dupOlder, nonAscii1, nonAscii2))
            normalized shouldHaveSize 2
            normalized[0].sessionKey shouldNotBe normalized[1].sessionKey
        }

        test("SubsonicHttpClient maps HTTP 403 to Forbidden and HTTP 401 to UpstreamAuthError") {
            val apiKey = TestCredentials.apiKey(prefix = "sub", seed = "sub-http-403-key")

            fun clientWithStatus(status: HttpStatusCode): SubsonicHttpClient =
                SubsonicHttpClient(
                    providerName = "opensubsonic",
                    baseUrl = SUBSONIC_BASE_URL,
                    credentials = ServerCredentials.Token(apiKey),
                    httpClient = createSubsonicHttpClient(engine = MockEngine { respond("", status) }),
                )

            clientWithStatus(HttpStatusCode.Forbidden)
                .getJson("getUsers")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()
            clientWithStatus(HttpStatusCode.Forbidden)
                .getCoverArt("al-1")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()
            clientWithStatus(HttpStatusCode.Unauthorized)
                .getJson("ping")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
        }

        test("SubsonicNowPlayingNormalizer retains paused tracks on playbackReport servers until paused cutoff") {
            val normalizer = SubsonicNowPlayingNormalizer()
            val pausedShortTrack =
                SubsonicNowPlayingEntryDto(
                    id = "t-paused",
                    title = "Interlude",
                    duration = 60,
                    minutesAgo = 5,
                    username = "alice",
                    state = "paused",
                    positionMs = 20_000L,
                )
            val stalePausedTrack = pausedShortTrack.copy(id = "t-paused-old", minutesAgo = 61)
            val stalePlayingTrack = pausedShortTrack.copy(id = "t-playing-old", state = "playing")

            normalizer.isStale(pausedShortTrack, supportsPlaybackReport = true) shouldBe false
            normalizer.isStale(pausedShortTrack, supportsPlaybackReport = false) shouldBe true
            normalizer.isStale(stalePausedTrack, supportsPlaybackReport = true) shouldBe true
            normalizer.isStale(stalePlayingTrack, supportsPlaybackReport = true) shouldBe true

            val withReport =
                normalizer.normalize(
                    listOf(pausedShortTrack, stalePausedTrack, stalePlayingTrack),
                    supportsPlaybackReport = true,
                )
            withReport shouldHaveSize 1
            withReport.single().media.ratingKey shouldBe "track:t-paused"
            withReport.single().state shouldBe PlaybackState.PAUSED

            normalizer.normalize(listOf(pausedShortTrack), supportsPlaybackReport = false).shouldBeEmpty()
        }

        test("SubsonicNowPlayingNormalizer prevents player ID collisions across playerId and non-ASCII names sharing digits") {
            val normalizer = SubsonicNowPlayingNormalizer()
            val nonAsciiA =
                SubsonicNowPlayingEntryDto(id = "t1", title = "Song", username = "alice", playerName = "音楽1", minutesAgo = 0)
            val nonAsciiADup =
                SubsonicNowPlayingEntryDto(id = "t1", title = "Song", username = "alice", playerName = "音楽1", minutesAgo = 1)
            val nonAsciiB =
                SubsonicNowPlayingEntryDto(id = "t1", title = "Song", username = "alice", playerName = "プレイヤー1", minutesAgo = 0)
            val numericPlayerId =
                SubsonicNowPlayingEntryDto(
                    id = "t1",
                    title = "Song",
                    username = "alice",
                    playerId = "1",
                    playerName = "Symfonium",
                    minutesAgo = 0,
                )
            val asciiName =
                SubsonicNowPlayingEntryDto(id = "t1", title = "Song", username = "alice", playerName = "Feishin", minutesAgo = 0)
            val matchingPlayerId =
                SubsonicNowPlayingEntryDto(
                    id = "t1",
                    title = "Song",
                    username = "alice",
                    playerId = "feishin",
                    playerName = "Other",
                    minutesAgo = 0,
                )

            val normalized =
                normalizer.normalize(
                    listOf(nonAsciiADup, nonAsciiA, nonAsciiB, numericPlayerId, asciiName, matchingPlayerId),
                )
            normalized shouldHaveSize 5
            normalized.map { it.sessionKey }.distinct() shouldHaveSize 5
            normalized.map { it.player.machineIdentifier }.distinct() shouldHaveSize 5
        }

        test("SubsonicHttpClient.getCoverArt streams responses and aborts oversized payloads before buffering") {
            val apiKey = TestCredentials.apiKey(prefix = "sub", seed = "sub-stream-cap-key")

            // 1. Declared Content-Length exceeding MAX_UPSTREAM_ARTWORK_BYTES rejected immediately
            val headerCapClient =
                SubsonicHttpClient(
                    providerName = "opensubsonic",
                    baseUrl = SUBSONIC_BASE_URL,
                    credentials = ServerCredentials.Token(apiKey),
                    httpClient =
                        createSubsonicHttpClient(
                            engine =
                                MockEngine {
                                    respond(
                                        content = byteArrayOf(1, 2, 3),
                                        status = HttpStatusCode.OK,
                                        headers =
                                            headersOf(
                                                HttpHeaders.ContentType to listOf("image/jpeg"),
                                                HttpHeaders.ContentLength to listOf((MAX_UPSTREAM_ARTWORK_BYTES + 1).toString()),
                                            ),
                                    )
                                },
                        ),
                )
            val hdrErr = headerCapClient.getCoverArt("al-huge-hdr").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            hdrErr.message shouldContain "exceeds maximum size"

            // 2. Chunked / unknown-length stream exceeding MAX_UPSTREAM_ARTWORK_BYTES aborts mid-stream
            val channel = ByteChannel(autoFlush = true)
            val chunksWritten = AtomicInteger(0)
            val writerJob =
                launch(Dispatchers.IO) {
                    val chunk = ByteArray(16 * 1024) { 0x5A }
                    try {
                        // Attempt to stream 32 MiB (2048 x 16 KiB)
                        repeat(2048) {
                            channel.writeFully(chunk, 0, chunk.size)
                            chunksWritten.incrementAndGet()
                        }
                        channel.close()
                    } catch (_: Throwable) {
                        // Expected once getCoverArt aborts mid-stream
                    }
                }
            try {
                val streamClient =
                    SubsonicHttpClient(
                        providerName = "opensubsonic",
                        baseUrl = SUBSONIC_BASE_URL,
                        credentials = ServerCredentials.Token(apiKey),
                        httpClient =
                            createSubsonicHttpClient(
                                engine =
                                    MockEngine {
                                        respond(
                                            content = channel,
                                            status = HttpStatusCode.OK,
                                            headers = headersOf(HttpHeaders.ContentType, "image/jpeg"),
                                        )
                                    },
                            ),
                    )
                val streamErr =
                    streamClient
                        .getCoverArt("al-huge-stream")
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                streamErr.message shouldContain "exceeds maximum size"
                // Must have stopped well before draining 32 MiB (2048 chunks), allowing headroom for Ktor's 2-stage ByteChannel buffers
                chunksWritten.get() shouldBeLessThan 1024
            } finally {
                writerJob.cancel()
                channel.close()
            }
        }

        test("SubsonicOperations caches ARTIST pages per sync window, invalidates on start=0, and expires after TTL") {
            val timeSource = TestTimeSource()
            val apiKey = TestCredentials.apiKey(prefix = "sub", seed = "sub-artist-page-key")
            var artistCount = 10
            var getArtistsCalls = 0
            val engine =
                MockEngine { req ->
                    req.url.encodedPath shouldBe "/rest/getArtists"
                    getArtistsCalls++
                    val entries =
                        (1..artistCount).joinToString(",") { i ->
                            """{"id":"ar-$i","name":"Artist $i","coverArt":"ca-$i"}"""
                        }
                    respond(
                        """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                            """"artists":{"index":[{"name":"A","artist":[$entries]}]}}}""",
                        HttpStatusCode.OK,
                        subsonicJsonHeaders(),
                    )
                }
            val ops =
                SubsonicOperations(
                    client =
                        SubsonicHttpClient(
                            providerName = "opensubsonic",
                            baseUrl = SUBSONIC_BASE_URL,
                            credentials = ServerCredentials.Token(apiKey),
                            httpClient = createSubsonicHttpClient(engine = engine),
                        ),
                    defaultDisplayName = "Test Music",
                    timeSource = timeSource,
                )

            // Sync 1: 4 pages + out-of-range page share a single getArtists HTTP call
            val artistType = app.hononeko.miru.adapter.LibraryItemType.ARTIST
            val p0 = ops.fetchLibraryItems("1", start = 0, size = 3, itemType = artistType).shouldBeRight()
            val p1 = ops.fetchLibraryItems("1", start = 3, size = 3, itemType = artistType).shouldBeRight()
            val p2 = ops.fetchLibraryItems("1", start = 6, size = 3, itemType = artistType).shouldBeRight()
            val p3 = ops.fetchLibraryItems("1", start = 9, size = 3, itemType = artistType).shouldBeRight()
            val p4 = ops.fetchLibraryItems("1", start = 12, size = 3, itemType = artistType).shouldBeRight()
            getArtistsCalls shouldBe 1
            (p0.items + p1.items + p2.items + p3.items).map { it.ratingKey } shouldContainExactly (1..10).map { "artist:ar-$it" }
            p0.totalSize shouldBe 10
            p4.items.shouldBeEmpty()

            // Server adds an 11th artist; start > 0 reuses snapshot, start == 0 invalidates and refreshes
            artistCount = 11
            ops.fetchLibraryItems("1", start = 3, size = 3, itemType = artistType)
                .shouldBeRight().totalSize shouldBe 10
            getArtistsCalls shouldBe 1

            val fresh = ops.fetchLibraryItems("1", start = 0, size = 3, itemType = artistType).shouldBeRight()
            fresh.totalSize shouldBe 11
            getArtistsCalls shouldBe 2

            // TTL expiration refreshes snapshot even on start > 0
            timeSource += 11.minutes
            artistCount = 12
            val expired = ops.fetchLibraryItems("1", start = 3, size = 3, itemType = artistType).shouldBeRight()
            expired.totalSize shouldBe 12
            getArtistsCalls shouldBe 3
        }

        test("SubsonicOperations paginates TRACK pages linearly across album batches and invalidates on start=0") {
            val apiKey = TestCredentials.apiKey(prefix = "sub", seed = "sub-track-linear-key")
            val totalAlbums = 510
            val tracksPerAlbum = 2
            var getAlbumListCalls = 0
            var getAlbumCalls = 0
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/rest/getAlbumList2" -> {
                            getAlbumListCalls++
                            val offset = req.url.parameters["offset"]!!.toInt()
                            val size = req.url.parameters["size"]!!.toInt()
                            val end = minOf(offset + size, totalAlbums)
                            val albums =
                                if (offset >= totalAlbums) {
                                    emptyList()
                                } else {
                                    (offset until end).map { idx ->
                                        """{"id":"al-$idx","name":"Album $idx","songCount":$tracksPerAlbum}"""
                                    }
                                }
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                                    """"albumList2":{"album":[${albums.joinToString(",")}]}}}""",
                                HttpStatusCode.OK,
                                subsonicJsonHeaders(),
                            )
                        }

                        "/rest/getAlbum" -> {
                            getAlbumCalls++
                            val albumId = req.url.parameters["id"]!!
                            val idx = albumId.removePrefix("al-").toInt()
                            val songs =
                                (1..tracksPerAlbum).joinToString(",") { trackNum ->
                                    """{"id":"tr-$idx-$trackNum","title":"Track $idx-$trackNum",""" +
                                        """"album":"Album $idx","albumId":"$albumId"}"""
                                }
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                                    """"album":{"id":"$albumId","name":"Album $idx","song":[$songs]}}}""",
                                HttpStatusCode.OK,
                                subsonicJsonHeaders(),
                            )
                        }

                        else -> error("Unexpected path: ${req.url.encodedPath}")
                    }
                }
            val ops =
                SubsonicOperations(
                    client =
                        SubsonicHttpClient(
                            providerName = "opensubsonic",
                            baseUrl = SUBSONIC_BASE_URL,
                            credentials = ServerCredentials.Token(apiKey),
                            httpClient = createSubsonicHttpClient(engine = engine),
                        ),
                    defaultDisplayName = "Test Music",
                )

            // Use odd page size (151) to hit partial-album boundaries and cross the 500-album batch boundary
            val collectedKeys = mutableListOf<String>()
            var start = 0
            while (true) {
                val page =
                    ops.fetchLibraryItems(
                        sectionKey = "1",
                        start = start,
                        size = 151,
                        itemType = app.hononeko.miru.adapter.LibraryItemType.TRACK,
                    ).shouldBeRight()
                if (page.items.isEmpty()) break
                collectedKeys += page.items.map { it.ratingKey }
                val nextStart = start + page.items.size
                if (nextStart >= page.totalSize) break
                start = nextStart
            }

            val expectedKeys =
                (0 until totalAlbums).flatMap { idx ->
                    (1..tracksPerAlbum).map { trackNum -> "track:tr-$idx-$trackNum" }
                }
            collectedKeys shouldContainExactly expectedKeys
            // Linear HTTP scaling: 2 album-list batches (0 and 500), 1 getAlbum per album (510)
            getAlbumListCalls shouldBe 2
            getAlbumCalls shouldBe totalAlbums

            // Starting a new sync (start=0) invalidates cursor checkpoint and fetches album list fresh
            ops.fetchLibraryItems("1", start = 0, size = 10, itemType = app.hononeko.miru.adapter.LibraryItemType.TRACK)
                .shouldBeRight().items shouldHaveSize 10
            getAlbumListCalls shouldBe 3
        }

        test("SubsonicOperations handles oversized album resume, exact batch boundary, and random-offset fallback") {
            val apiKey = TestCredentials.apiKey(prefix = "sub", seed = "sub-track-edge-key")
            val batchAlbums = 500
            var albumListCalls = 0
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/rest/getAlbumList2" -> {
                            albumListCalls++
                            val offset = req.url.parameters["offset"]!!.toInt()
                            val size = req.url.parameters["size"]!!.toInt()
                            val end = minOf(offset + size, batchAlbums)
                            val albums =
                                if (offset >= batchAlbums) {
                                    emptyList()
                                } else {
                                    (offset until end).map { idx ->
                                        val count = if (idx == 0) 600 else if (idx == 1) 0 else 1
                                        """{"id":"al-$idx","name":"Album $idx","songCount":$count}"""
                                    }
                                }
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                                    """"albumList2":{"album":[${albums.joinToString(",")}]}}}""",
                                HttpStatusCode.OK,
                                subsonicJsonHeaders(),
                            )
                        }

                        "/rest/getAlbum" -> {
                            val albumId = req.url.parameters["id"]!!
                            val idx = albumId.removePrefix("al-").toInt()
                            val count = if (idx == 0) 600 else if (idx == 1) 0 else 1
                            val songs =
                                (0 until count).joinToString(",") { s ->
                                    """{"id":"tr-$idx-$s","title":"Track $idx-$s","albumId":"$albumId"}"""
                                }
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                                    """"album":{"id":"$albumId","name":"Album $idx","song":[$songs]}}}""",
                                HttpStatusCode.OK,
                                subsonicJsonHeaders(),
                            )
                        }

                        else -> error("Unexpected path: ${req.url.encodedPath}")
                    }
                }
            val ops =
                SubsonicOperations(
                    client =
                        SubsonicHttpClient(
                            providerName = "opensubsonic",
                            baseUrl = SUBSONIC_BASE_URL,
                            credentials = ServerCredentials.Token(apiKey),
                            httpClient = createSubsonicHttpClient(engine = engine),
                        ),
                    defaultDisplayName = "Test Music",
                )

            // Album 0 has 600 tracks -> page 0 leaves 550 (> 500 cap, pendingSongs = null), page 1 resumes via albumSongOffset
            val trackType = app.hononeko.miru.adapter.LibraryItemType.TRACK
            val p0 = ops.fetchLibraryItems("1", start = 0, size = 50, itemType = trackType).shouldBeRight()
            p0.items.map { it.ratingKey } shouldContainExactly (0 until 50).map { "track:tr-0-$it" }
            val p1 = ops.fetchLibraryItems("1", start = 50, size = 550, itemType = trackType).shouldBeRight()
            p1.items.map { it.ratingKey } shouldContainExactly (50 until 600).map { "track:tr-0-$it" }
            // Remaining 498 single-track albums end exactly on batch boundary (rawCount == 500)
            val p2 = ops.fetchLibraryItems("1", start = 600, size = 498, itemType = trackType).shouldBeRight()
            p2.items shouldHaveSize 498
            p2.totalSize shouldBe 1099
            val p3 = ops.fetchLibraryItems("1", start = 1098, size = 10, itemType = trackType).shouldBeRight()
            p3.items.shouldBeEmpty()
            p3.totalSize shouldBe 1098
            albumListCalls shouldBeLessThanOrEqual 2

            // Random-offset jump without matching checkpoint falls back cleanly
            val jump = ops.fetchLibraryItems("1", start = 599, size = 2, itemType = trackType).shouldBeRight()
            jump.items.map { it.ratingKey } shouldContainExactly listOf("track:tr-0-599", "track:tr-2-0")
        }

        test("SubsonicOperations isolates cursor checkpoints and artist caches across concurrent sections and list types") {
            val apiKey = TestCredentials.apiKey(prefix = "sub", seed = "sub-concurrent-sections-key")
            var sec1GetArtistsCalls = 0
            var sec1AlbumListCalls = 0
            val sec1GetAlbumCalls = mutableListOf<String>()
            val sec1MidPageEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
            val sec1MidPageRelease = kotlinx.coroutines.CompletableDeferred<Unit>()

            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/rest/getArtists" -> {
                            val folderId = req.url.parameters["musicFolderId"]!!
                            if (folderId == "1") sec1GetArtistsCalls++
                            val entries =
                                (1..4).joinToString(",") { i ->
                                    """{"id":"ar-$folderId-$i","name":"Artist $folderId-$i"}"""
                                }
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                                    """"artists":{"index":[{"name":"A","artist":[$entries]}]}}}""",
                                HttpStatusCode.OK,
                                subsonicJsonHeaders(),
                            )
                        }

                        "/rest/getAlbumList2" -> {
                            val folderId = req.url.parameters["musicFolderId"]!!
                            val listType = req.url.parameters["type"]!!
                            if (folderId == "1" && listType == SubsonicOperations.ALBUM_LIST_ALPHABETICAL) {
                                sec1AlbumListCalls++
                            }
                            val albums =
                                (0 until 6).joinToString(",") { idx ->
                                    """{"id":"al-$folderId-$listType-$idx","name":"Album $idx","songCount":1}"""
                                }
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                                    """"albumList2":{"album":[$albums]}}}""",
                                HttpStatusCode.OK,
                                subsonicJsonHeaders(),
                            )
                        }

                        "/rest/getAlbum" -> {
                            val albumId = req.url.parameters["id"]!!
                            if (albumId.startsWith("al-1-${SubsonicOperations.ALBUM_LIST_ALPHABETICAL}-")) {
                                sec1GetAlbumCalls += albumId
                                if (albumId.endsWith("-2")) {
                                    sec1MidPageEntered.complete(Unit)
                                    sec1MidPageRelease.await()
                                }
                            }
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                                    """"album":{"id":"$albumId","name":"$albumId",""" +
                                    """"song":[{"id":"tr-$albumId-0","title":"Track","albumId":"$albumId"}]}}}""",
                                HttpStatusCode.OK,
                                subsonicJsonHeaders(),
                            )
                        }

                        else -> error("Unexpected path: ${req.url.encodedPath}")
                    }
                }
            val ops =
                SubsonicOperations(
                    client =
                        SubsonicHttpClient(
                            providerName = "opensubsonic",
                            baseUrl = SUBSONIC_BASE_URL,
                            credentials = ServerCredentials.Token(apiKey),
                            httpClient = createSubsonicHttpClient(engine = engine),
                        ),
                    defaultDisplayName = "Test Music",
                )

            // Artist cache: section "2" start=0 must NOT invalidate section "1"'s snapshot
            val artistType = app.hononeko.miru.adapter.LibraryItemType.ARTIST
            ops.fetchLibraryItems("1", start = 0, size = 2, itemType = artistType).shouldBeRight().items shouldHaveSize 2
            ops.fetchLibraryItems("2", start = 0, size = 2, itemType = artistType).shouldBeRight().items shouldHaveSize 2
            ops.fetchLibraryItems("1", start = 2, size = 2, itemType = artistType).shouldBeRight().items shouldHaveSize 2
            sec1GetArtistsCalls shouldBe 1

            // Track cursor: section "2" newest start=0 while section "1" alphabeticalByName is mid-pagination
            // must NOT drop section "1"'s cursor.
            val trackType = app.hononeko.miru.adapter.LibraryItemType.TRACK
            val p0 = ops.fetchLibraryItems("1", start = 0, size = 2, itemType = trackType).shouldBeRight()
            p0.items.map { it.ratingKey } shouldContainExactly
                listOf("track:tr-al-1-alphabeticalByName-0-0", "track:tr-al-1-alphabeticalByName-1-0")

            kotlinx.coroutines.coroutineScope {
                val sec1Page1 = launch {
                    val p1 = ops.fetchLibraryItems("1", start = 2, size = 2, itemType = trackType).shouldBeRight()
                    p1.items.map { it.ratingKey } shouldContainExactly
                        listOf("track:tr-al-1-alphabeticalByName-2-0", "track:tr-al-1-alphabeticalByName-3-0")
                }
                sec1MidPageEntered.await()
                // Concurrent start=0 on section "2" with newest listType
                ops.fetchRecentLibraryItems("2", start = 0, size = 2, itemType = trackType).shouldBeRight().items shouldHaveSize 2
                sec1MidPageRelease.complete(Unit)
                sec1Page1.join()
            }

            // Section "1" page 2 resumes directly from its preserved checkpoint (albums 4 & 5)
            // without refetching album list or albums 0..3.
            val p2 = ops.fetchLibraryItems("1", start = 4, size = 2, itemType = trackType).shouldBeRight()
            p2.items.map { it.ratingKey } shouldContainExactly
                listOf("track:tr-al-1-alphabeticalByName-4-0", "track:tr-al-1-alphabeticalByName-5-0")
            sec1AlbumListCalls shouldBe 1
            sec1GetAlbumCalls shouldContainExactly
                (0 until 6).map { "al-1-${SubsonicOperations.ALBUM_LIST_ALPHABETICAL}-$it" }
        }
    })
