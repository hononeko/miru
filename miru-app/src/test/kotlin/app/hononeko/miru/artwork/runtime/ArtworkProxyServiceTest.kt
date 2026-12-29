package app.hononeko.miru.artwork.runtime

import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.toProblemDetails
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import app.hononeko.miru.artwork.ArtworkKind
import app.hononeko.miru.artwork.BoundedArtworkCache
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.ImageOutputFormat
import app.hononeko.miru.artwork.ImageTranscoder
import app.hononeko.miru.artwork.TranscodedImage

private val publicTestDns = DnsResolver { listOf(InetAddress.getByName("93.184.216.34")) }

private class InMemoryUserRepository(
    users: List<UserRecord>,
) : UserRepository {
    private val byId = users.associateBy { it.id }.toMutableMap()

    // Like the real repository, upsert keeps the stored alias.
    override suspend fun upsert(user: UserRecord): Either<MiruError.PersistenceError, UserRecord> {
        val saved = user.copy(alias = byId[user.id]?.alias)
        byId[user.id] = saved
        return saved.right()
    }

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, UserRecord?> = byId[id].right()

    override suspend fun findByIds(ids: Collection<String>): Either<MiruError.PersistenceError, List<UserRecord>> =
        ids.distinct().mapNotNull { byId[it] }.right()

    override suspend fun findByExternalId(
        serverId: String,
        externalUserId: String,
    ): Either<MiruError.PersistenceError, UserRecord?> =
        byId.values.firstOrNull { it.serverId == serverId && it.externalUserId == externalUserId }.right()

    override suspend fun findByServer(serverId: String): Either<MiruError.PersistenceError, List<UserRecord>> =
        byId.values.filter { it.serverId == serverId }.right()

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<UserRecord>> = byId.values.toList().right()

    override suspend fun updateLastSeen(
        id: String,
        lastSeenAtMs: Long,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> = false.right()

    override suspend fun updateAlias(
        id: String,
        alias: String?,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, UserRecord?> {
        val updated = byId[id]?.copy(alias = alias, updatedAtMs = updatedAtMs) ?: return null.right()
        byId[id] = updated
        return updated.right()
    }

    override suspend fun setAliasIfUnset(
        id: String,
        alias: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> {
        val user = byId[id]?.takeIf { it.alias == null } ?: return false.right()
        byId[id] = user.copy(alias = alias, updatedAtMs = updatedAtMs)
        return true.right()
    }
}

private val adminPrincipal =
    MiruPrincipal(
        accountId = "acc-admin",
        username = "admin",
        email = null,
        role = MiruRole.ADMIN,
        linkedMediaUserIds = emptySet(),
        authSource = AuthSource.SESSION_COOKIE,
    )

private fun userWithThumb(
    id: String,
    thumbUrl: String,
): UserRecord =
    UserRecord(
        id = id,
        serverId = "srv-1",
        externalUserId = "ext-$id",
        username = id,
        thumbUrl = thumbUrl,
        createdAtMs = 1_000L,
        updatedAtMs = 1_000L,
    )

private fun createService(
    users: List<UserRecord>,
    plexBaseUrl: String? = "http://plex.local:32400",
    dnsResolver: DnsResolver = publicTestDns,
    handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
): Pair<ArtworkProxyService, MutableList<HttpRequestData>> {
    val requests = mutableListOf<HttpRequestData>()
    val client =
        createAvatarHttpClient(
            engine =
                MockEngine { request ->
                    requests += request
                    handler(request)
                },
        )
    val adapter = mockk<MediaServerAdapter>(relaxed = true)
    val service =
        ArtworkProxyService(
            adapterResolver = ServerAdapterResolver.single(adapter = adapter, baseUrlProvider = { plexBaseUrl }),
            userRepository = InMemoryUserRepository(users),
            externalAvatarClient = client,
            cache = BoundedArtworkCache(),
            dnsResolver = dnsResolver,
        )
    return service to requests
}

class ArtworkProxyServiceTest :
    FunSpec({
        test("follows allowlisted 302 redirects from plex.tv to assets.plex.tv and secure.gravatar.com and caches") {
            val assetsPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x01)
            val gravatarJpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x02)
            val relativePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x03)

            val (service, requests) =
                createService(
                    users =
                        listOf(
                            userWithThumb("u-assets", "https://plex.tv/users/hash1/avatar?c=100"),
                            userWithThumb("u-gravatar", "https://plex.tv/users/hash2/avatar?c=200"),
                            userWithThumb("u-relative", "https://plex.tv/users/hash3/avatar?c=300"),
                        ),
                ) { request ->
                    when (request.url.toString()) {
                        "https://plex.tv/users/hash1/avatar?c=100" ->
                            respond(
                                content = "",
                                status = HttpStatusCode.Found,
                                headers = headersOf(HttpHeaders.Location, "https://assets.plex.tv/avatars/hash1.png"),
                            )
                        "https://assets.plex.tv/avatars/hash1.png" ->
                            respond(
                                content = assetsPng,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "image/png"),
                            )
                        "https://plex.tv/users/hash2/avatar?c=200" ->
                            respond(
                                content = "",
                                status = HttpStatusCode.MovedPermanently,
                                headers = headersOf(HttpHeaders.Location, "https://secure.gravatar.com/avatar/hash2?s=200"),
                            )
                        "https://secure.gravatar.com/avatar/hash2?s=200" ->
                            respond(
                                content = gravatarJpg,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "image/jpeg"),
                            )
                        "https://plex.tv/users/hash3/avatar?c=300" ->
                            respond(
                                content = "",
                                status = HttpStatusCode.TemporaryRedirect,
                                headers = headersOf(HttpHeaders.Location, "/avatars/relative-hash3.png"),
                            )
                        "https://plex.tv/avatars/relative-hash3.png" ->
                            respond(
                                content = relativePng,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "image/png"),
                            )
                        else -> error("Unexpected external request: ${request.url}")
                    }
                }

            val assetsFirst = service.getUserAvatar(adminPrincipal, "u-assets").shouldBeRight()
            assetsFirst.bytes shouldBe assetsPng
            assetsFirst.contentType shouldBe "image/png"
            requests shouldHaveSize 2

            // Second call hits cache under original cacheKey without hitting network
            val assetsCached = service.getUserAvatar(adminPrincipal, "u-assets").shouldBeRight()
            assetsCached shouldBe assetsFirst
            requests shouldHaveSize 2

            val gravatar = service.getUserAvatar(adminPrincipal, "u-gravatar").shouldBeRight()
            gravatar.bytes shouldBe gravatarJpg
            gravatar.contentType shouldBe "image/jpeg"
            requests shouldHaveSize 4

            val relative = service.getUserAvatar(adminPrincipal, "u-relative").shouldBeRight()
            relative.bytes shouldBe relativePng
            requests shouldHaveSize 6
        }

        test("follows 2-hop Gravatar default avatar redirect to i0.wp.com/plex.tv/avatars/ and caches") {
            val photonPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0A)
            val gravatarUrl =
                "https://secure.gravatar.com/avatar/abc?d=https%3A%2F%2Fplex.tv%2Favatars%2FBC9BB7%2F47%2F3&s=80"
            val photonUrl = "https://i0.wp.com/plex.tv/avatars/BC9BB7/47/3?ssl=1"

            val (service, requests) =
                createService(
                    users = listOf(userWithThumb("u-photon", "https://plex.tv/users/hash4/avatar?c=400")),
                ) { request ->
                    when (request.url.toString()) {
                        "https://plex.tv/users/hash4/avatar?c=400" ->
                            respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, gravatarUrl))
                        gravatarUrl ->
                            respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, photonUrl))
                        photonUrl ->
                            respond(photonPng, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
                        else -> error("Unexpected external request: ${request.url}")
                    }
                }

            val avatar = service.getUserAvatar(adminPrincipal, "u-photon").shouldBeRight()
            avatar.bytes shouldBe photonPng
            avatar.contentType shouldBe "image/png"
            requests shouldHaveSize 3

            service.getUserAvatar(adminPrincipal, "u-photon").shouldBeRight() shouldBe avatar
            requests shouldHaveSize 3
        }

        test("allows multi-hop redirect chain up to 3 hops and rejects >3 hops with 502 UpstreamUnavailable") {
            val finalBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x09)
            val (service, requests) =
                createService(
                    users =
                        listOf(
                            userWithThumb("u-3hops", "https://plex.tv/hop0"),
                            userWithThumb("u-4hops", "https://plex.tv/chain0"),
                        ),
                ) { request ->
                    when (request.url.toString()) {
                        "https://plex.tv/hop0" ->
                            respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://assets.plex.tv/hop1"))
                        "https://assets.plex.tv/hop1" ->
                            respond("", HttpStatusCode.SeeOther, headersOf(HttpHeaders.Location, "https://gravatar.com/hop2"))
                        "https://gravatar.com/hop2" ->
                            respond(
                                content = "",
                                status = HttpStatusCode.PermanentRedirect,
                                headers = headersOf(HttpHeaders.Location, "https://secure.gravatar.com/hop3"),
                            )
                        "https://secure.gravatar.com/hop3" ->
                            respond(finalBytes, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))

                        "https://plex.tv/chain0" ->
                            respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://assets.plex.tv/chain1"))
                        "https://assets.plex.tv/chain1" ->
                            respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://gravatar.com/chain2"))
                        "https://gravatar.com/chain2" ->
                            respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://secure.gravatar.com/chain3"))
                        "https://secure.gravatar.com/chain3" ->
                            respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://plex.tv/chain4"))
                        "https://plex.tv/chain4" ->
                            respond(finalBytes, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
                        else -> error("Unexpected request: ${request.url}")
                    }
                }

            val ok = service.getUserAvatar(adminPrincipal, "u-3hops").shouldBeRight()
            ok.bytes shouldBe finalBytes
            requests shouldHaveSize 4

            // Cached on second read
            service.getUserAvatar(adminPrincipal, "u-3hops").shouldBeRight() shouldBe ok
            requests shouldHaveSize 4

            // 4th redirect hop must be rejected with 502 without fetching chain4
            val err = service.getUserAvatar(adminPrincipal, "u-4hops").shouldBeLeft()
            err.shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            err.provider shouldBe "avatar"
            err.toProblemDetails().status shouldBe 502
            requests shouldHaveSize 8
        }

        test("rejects external allowlisted avatar URLs specifying a non-443 port (MRU-193)") {
            val (service, requests) =
                createService(
                    users = listOf(userWithThumb("u-bad-port", "https://secure.gravatar.com:8443/avatar/abc")),
                ) { error("Must not fetch non-443 external avatar URL") }

            val err = service.getUserAvatar(adminPrincipal, "u-bad-port").shouldBeLeft()
            err.shouldBeInstanceOf<MiruError.ValidationError>()
            requests shouldHaveSize 0
        }

        test(
            "blocks redirects to HTTP downgrade, internal IPs, local Plex origin, " +
                "disallowed hosts, traversal, or missing Location with 502",
        ) {
            val blockedTargets =
                mapOf(
                    "u-http" to "http://assets.plex.tv/avatar.png",
                    "u-loopback" to "https://127.0.0.1/admin",
                    "u-metadata" to "https://169.254.169.254/latest/meta-data",
                    "u-rfc1918" to "https://10.0.0.1/internal.png",
                    "u-ipv6" to "https://[::1]/internal.png",
                    "u-evil" to "https://evil.example/avatar.png",
                    "u-suffix-spoof" to "https://plex.tv.evil.com/avatar.png",
                    "u-userinfo" to "https://plex.tv@evil.com/avatar.png",
                    "u-plex-origin" to "http://plex.local:32400/users/1/avatar",
                    "u-traversal" to "https://plex.tv/avatars/../secret.png",
                    "u-photon-evil" to "https://i0.wp.com/evil.example/avatar.png",
                    "u-photon-metadata" to "https://i0.wp.com/169.254.169.254/latest/meta-data",
                    "u-photon-other-sub" to "https://evil.wp.com/plex.tv/avatars/BC9BB7/47/3?ssl=1",
                    "u-photon-double-slash" to "https://i0.wp.com/plex.tv/avatars//evil",
                )
            val users =
                blockedTargets.keys.map { id -> userWithThumb(id, "https://plex.tv/redir/$id") } +
                    listOf(
                        userWithThumb("u-missing-loc", "https://plex.tv/redir/u-missing-loc"),
                        userWithThumb("u-blank-loc", "https://plex.tv/redir/u-blank-loc"),
                    )

            val (service, requests) =
                createService(users = users) { request ->
                    val path = request.url.encodedPath
                    if (!path.startsWith("/redir/")) {
                        error("Blocked redirect target was unexpectedly requested: ${request.url}")
                    }
                    val id = path.removePrefix("/redir/")
                    when (id) {
                        "u-missing-loc" -> respond("", HttpStatusCode.Found)
                        "u-blank-loc" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "   "))
                        else ->
                            respond(
                                content = "",
                                status = HttpStatusCode.Found,
                                headers = headersOf(HttpHeaders.Location, blockedTargets.getValue(id)),
                            )
                    }
                }

            val allIds = blockedTargets.keys + listOf("u-missing-loc", "u-blank-loc")
            allIds.forEach { id ->
                val error = service.getUserAvatar(adminPrincipal, id).shouldBeLeft()
                val upstream = error.shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                upstream.provider shouldBe "avatar"
                upstream.toProblemDetails().status shouldBe 502
            }

            // Exactly 1 outbound request per user (only the initial allowlisted plex.tv hop, never the blocked target)
            requests shouldHaveSize allIds.size
        }

        test("rejects malformed redirect Location, ResponseException 404/500, and IOException cleanly") {
            val (malformedService, _) =
                createService(
                    users =
                        listOf(
                            userWithThumb("u-bad-loc", "https://plex.tv/bad-loc"),
                            userWithThumb("u-io", "https://plex.tv/io-fail"),
                        ),
                ) { request ->
                    when (request.url.encodedPath) {
                        "/bad-loc" ->
                            respond(
                                content = "",
                                status = HttpStatusCode.Found,
                                headers = headersOf(HttpHeaders.Location, "https://[invalid host"),
                            )
                        "/io-fail" -> throw IOException("connection reset")
                        else -> error("Unexpected request: ${request.url}")
                    }
                }

            val badLocErr = malformedService.getUserAvatar(adminPrincipal, "u-bad-loc").shouldBeLeft()
            badLocErr.shouldBeInstanceOf<MiruError.UpstreamUnavailable>().toProblemDetails().status shouldBe 502

            val ioErr = malformedService.getUserAvatar(adminPrincipal, "u-io").shouldBeLeft()
            ioErr.shouldBeInstanceOf<MiruError.UpstreamUnavailable>().toProblemDetails().status shouldBe 502

            val strictClient =
                HttpClient(
                    MockEngine { request ->
                        when (request.url.encodedPath) {
                            "/not-found" -> respond("missing", HttpStatusCode.NotFound)
                            "/server-err" -> respond("error", HttpStatusCode.InternalServerError)
                            else -> respond("ok", HttpStatusCode.OK)
                        }
                    },
                ) {
                    expectSuccess = true
                }
            val strictService =
                ArtworkProxyService(
                    adapterResolver = ServerAdapterResolver.single(adapter = mockk(relaxed = true)),
                    userRepository =
                        InMemoryUserRepository(
                            listOf(
                                userWithThumb("u-404", "https://plex.tv/not-found"),
                                userWithThumb("u-500", "https://plex.tv/server-err"),
                            ),
                        ),
                    externalAvatarClient = strictClient,
                    cache = BoundedArtworkCache(),
                    dnsResolver = publicTestDns,
                )

            strictService.getUserAvatar(adminPrincipal, "u-404").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            strictService
                .getUserAvatar(adminPrincipal, "u-500")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .toProblemDetails()
                .status shouldBe 502
        }

        test("blocks external avatar when allowlisted host resolves to loopback, metadata, or ULA IP without sending HTTP request") {
            val blockedIps = listOf("127.0.0.1", "169.254.169.254", "fd00::1")
            blockedIps.forEach { ip ->
                val (service, requests) =
                    createService(
                        users = listOf(userWithThumb("u-dns", "https://plex.tv/avatar.png")),
                        dnsResolver = DnsResolver { listOf(InetAddress.getByName(ip)) },
                    ) {
                        error("Should not contact external avatar host when DNS resolves to $ip")
                    }

                val err = service.getUserAvatar(adminPrincipal, "u-dns").shouldBeLeft()
                err.shouldBeInstanceOf<MiruError.UpstreamUnavailable>().toProblemDetails().status shouldBe 502
                requests shouldHaveSize 0
            }
        }

        test("blocks external avatar 302 redirect when redirect target host resolves to non-public IP") {
            val rebindingDns =
                DnsResolver { host ->
                    when (host) {
                        "plex.tv" -> listOf(InetAddress.getByName("93.184.216.34"))
                        "secure.gravatar.com" -> listOf(InetAddress.getByName("169.254.169.254"))
                        else -> error("Unexpected DNS query for $host")
                    }
                }
            val (service, requests) =
                createService(
                    users = listOf(userWithThumb("u-redir", "https://plex.tv/users/1/avatar")),
                    dnsResolver = rebindingDns,
                ) { request ->
                    when (request.url.host) {
                        "plex.tv" ->
                            respond(
                                content = ByteArray(0),
                                status = HttpStatusCode.Found,
                                headers = headersOf(HttpHeaders.Location, "https://secure.gravatar.com/avatar/secret"),
                            )
                        else -> error("Should not contact redirect target ${request.url}")
                    }
                }

            val err = service.getUserAvatar(adminPrincipal, "u-redir").shouldBeLeft()
            err.shouldBeInstanceOf<MiruError.UpstreamUnavailable>().toProblemDetails().status shouldBe 502
            requests shouldHaveSize 1
        }

        test("bucketDimension snaps validated dimensions upward onto canonical ladder and preserves null") {
            ArtworkProxyService.CANONICAL_DIMENSION_BUCKETS shouldBe listOf(160, 320, 640, 960, 1280)
            ArtworkProxyService.bucketDimension(null) shouldBe null
            ArtworkProxyService.bucketDimension(1) shouldBe 160
            ArtworkProxyService.bucketDimension(159) shouldBe 160
            ArtworkProxyService.bucketDimension(160) shouldBe 160
            ArtworkProxyService.bucketDimension(161) shouldBe 320
            ArtworkProxyService.bucketDimension(300) shouldBe 320
            ArtworkProxyService.bucketDimension(320) shouldBe 320
            ArtworkProxyService.bucketDimension(321) shouldBe 640
            ArtworkProxyService.bucketDimension(450) shouldBe 640
            ArtworkProxyService.bucketDimension(640) shouldBe 640
            ArtworkProxyService.bucketDimension(641) shouldBe 960
            ArtworkProxyService.bucketDimension(960) shouldBe 960
            ArtworkProxyService.bucketDimension(961) shouldBe 1280
            ArtworkProxyService.bucketDimension(1280) shouldBe 1280
            ArtworkProxyService.bucketDimension(1281) shouldBe 1280
            ArtworkProxyService.bucketDimension(2000) shouldBe 1280
        }

        test("coalesces concurrent media artwork requests across dimensions snapping to the same bucket") {
            val adapter = mockk<MediaServerAdapter>(relaxed = true)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val recordedDims = mutableListOf<Pair<Int?, Int?>>()
            val fetchCalls = AtomicInteger(0)

            every { adapter.serverType } returns "plex"
            every { adapter.mediaArtworkPath("rk-42", false) } returns "/library/metadata/rk-42/thumb"
            coEvery { adapter.fetchArtwork("/library/metadata/rk-42/thumb", any(), any()) } coAnswers {
                val requestedWidth = secondArg<Int?>()
                val requestedHeight = thirdArg<Int?>()
                recordedDims += requestedWidth to requestedHeight
                if (fetchCalls.incrementAndGet() == 1) {
                    entered.complete(Unit)
                    release.await()
                }
                ArtworkData(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()), "image/jpeg").right()
            }

            val service =
                ArtworkProxyService(
                    adapterResolver = ServerAdapterResolver.single(adapter = adapter, serverId = "srv-1"),
                    userRepository = InMemoryUserRepository(emptyList()),
                    cache = BoundedArtworkCache(),
                )

            val results =
                coroutineScope {
                    val req300 =
                        async {
                            service.getMediaArtwork(adminPrincipal, "rk-42", ArtworkKind.THUMB, width = 300, serverId = "srv-1")
                        }
                    entered.await()
                    val req319 =
                        async {
                            service.getMediaArtwork(adminPrincipal, "rk-42", ArtworkKind.THUMB, width = 319, serverId = "srv-1")
                        }
                    val req320 =
                        async {
                            service.getMediaArtwork(adminPrincipal, "rk-42", ArtworkKind.THUMB, width = 320, serverId = "srv-1")
                        }
                    delay(25)
                    release.complete(Unit)
                    awaitAll(req300, req319, req320)
                }.map { it.shouldBeRight() }

            fetchCalls.get() shouldBe 1
            recordedDims shouldBe listOf(320 to null)
            results.map { it.etag }.distinct() shouldHaveSize 1

            // Subsequent request in the same bucket serves from L1 without hitting upstream
            val warm161 =
                service
                    .getMediaArtwork(adminPrincipal, "rk-42", ArtworkKind.THUMB, width = 161, serverId = "srv-1")
                    .shouldBeRight()
            warm161.etag shouldBe results.first().etag
            fetchCalls.get() shouldBe 1

            // Different bucket fetches with snapped dimension 640
            service.getMediaArtwork(adminPrincipal, "rk-42", ArtworkKind.THUMB, width = 321, serverId = "srv-1").shouldBeRight()
            fetchCalls.get() shouldBe 2
            recordedDims.last() shouldBe (640 to null)

            // Omitted dimensions preserve null/null
            service
                .getMediaArtwork(adminPrincipal, "rk-42", ArtworkKind.THUMB, width = null, height = null, serverId = "srv-1")
                .shouldBeRight()
            fetchCalls.get() shouldBe 3
            recordedDims.last() shouldBe (null to null)
        }

        test("passes snapped bucket dimensions to local ImageTranscoder and coalesces local transcodes across snapped widths") {
            val adapter = mockk<MediaServerAdapter>(relaxed = true)
            val rawJpeg = ByteArray(1_024) { 0x22 }
            val webpBytes = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0, 0, 0, 0, 0x57, 0x45, 0x42, 0x50)
            every { adapter.serverType } returns "jellyfin"
            every { adapter.mediaArtworkPath("jf-9", false) } returns "/Items/jf-9/Images/Primary"
            coEvery { adapter.fetchArtwork("/Items/jf-9/Images/Primary", null, null) } returns
                ArtworkData(rawJpeg, "image/jpeg").right()

            val transcoderCalls = mutableListOf<Triple<Int?, Int?, Int>>()
            val transcoder =
                object : ImageTranscoder {
                    override val isAvailable: Boolean = true

                    override suspend fun transcode(
                        input: ByteArray,
                        maxWidth: Int?,
                        maxHeight: Int?,
                        format: ImageOutputFormat,
                        quality: Int,
                    ): Either<MiruError, TranscodedImage> {
                        transcoderCalls += Triple(maxWidth, maxHeight, quality)
                        return TranscodedImage(webpBytes, "image/webp", maxWidth ?: 800, maxHeight ?: 1200).right()
                    }
                }

            val service =
                ArtworkProxyService(
                    adapterResolver = ServerAdapterResolver.single(adapter = adapter, serverId = "srv-jf"),
                    userRepository = InMemoryUserRepository(emptyList()),
                    imageTranscoder = transcoder,
                )

            val first =
                service
                    .getMediaArtwork(
                        principal = adminPrincipal,
                        ratingKey = "jf-9",
                        kind = ArtworkKind.THUMB,
                        width = 300,
                        serverId = "srv-jf",
                        preferredFormat = ImageOutputFormat.WEBP,
                    ).shouldBeRight()
            val second =
                service
                    .getMediaArtwork(
                        principal = adminPrincipal,
                        ratingKey = "jf-9",
                        kind = ArtworkKind.THUMB,
                        width = 320,
                        serverId = "srv-jf",
                        preferredFormat = ImageOutputFormat.WEBP,
                    ).shouldBeRight()
            first.etag shouldBe second.etag
            transcoderCalls shouldBe listOf(Triple(320, null, 78))

            service
                .getMediaArtwork(
                    principal = adminPrincipal,
                    ratingKey = "jf-9",
                    kind = ArtworkKind.THUMB,
                    width = 1500,
                    serverId = "srv-jf",
                    preferredFormat = ImageOutputFormat.WEBP,
                ).shouldBeRight()
            transcoderCalls shouldBe listOf(Triple(320, null, 78), Triple(1280, null, 82))
        }

        test("local transcode mode preserves 404 NotFound without resized upstream fallback and populates negative cache") {
            val adapter = mockk<MediaServerAdapter>(relaxed = true)
            every { adapter.serverType } returns "plex"
            every { adapter.mediaArtworkPath("rk-missing", true) } returns "/library/metadata/rk-missing/art"
            coEvery { adapter.fetchArtwork("/library/metadata/rk-missing/art", null, null) } returns
                MiruError.NotFound(resource = "Artwork", id = "rk-missing").left()

            val transcoder =
                object : ImageTranscoder {
                    override val isAvailable: Boolean = true

                    override suspend fun transcode(
                        input: ByteArray,
                        maxWidth: Int?,
                        maxHeight: Int?,
                        format: ImageOutputFormat,
                        quality: Int,
                    ): Either<MiruError, TranscodedImage> =
                        error("transcoder must not be invoked on upstream 404")
                }

            val service =
                ArtworkProxyService(
                    adapterResolver = ServerAdapterResolver.single(adapter = adapter, serverId = "srv-plex"),
                    userRepository = InMemoryUserRepository(emptyList()),
                    imageTranscoder = transcoder,
                )

            // First call gets NotFound from original fetch and must NOT call fetchArtwork with width=960
            service
                .getMediaArtwork(
                    principal = adminPrincipal,
                    ratingKey = "rk-missing",
                    kind = ArtworkKind.ART,
                    width = 960,
                    serverId = "srv-plex",
                    preferredFormat = ImageOutputFormat.WEBP,
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.NotFound>()

            // Second call is served from the negative cache (still only 1 upstream call total)
            service
                .getMediaArtwork(
                    principal = adminPrincipal,
                    ratingKey = "rk-missing",
                    kind = ArtworkKind.ART,
                    width = 960,
                    serverId = "srv-plex",
                    preferredFormat = ImageOutputFormat.WEBP,
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.NotFound>()

            coVerify(exactly = 1) { adapter.fetchArtwork("/library/metadata/rk-missing/art", null, null) }
            coVerify(exactly = 0) { adapter.fetchArtwork("/library/metadata/rk-missing/art", 960, any()) }
        }

        test("local transcode mode does not retry resized fetch on upstream HTTP 5xx or 429 errors") {
            val adapter = mockk<MediaServerAdapter>(relaxed = true)
            every { adapter.serverType } returns "silo"
            every { adapter.mediaArtworkPath("series-tvdb-251085", false) } returns
                "/api/v2/item-posters/series-tvdb-251085"
            coEvery { adapter.fetchArtwork("/api/v2/item-posters/series-tvdb-251085", null, null) } returns
                MiruError.UpstreamUnavailable("silo", "Silo returned HTTP 503 during fetch artwork").left()

            val transcoder =
                object : ImageTranscoder {
                    override val isAvailable: Boolean = true

                    override suspend fun transcode(
                        input: ByteArray,
                        maxWidth: Int?,
                        maxHeight: Int?,
                        format: ImageOutputFormat,
                        quality: Int,
                    ): Either<MiruError, TranscodedImage> =
                        error("transcoder must not be invoked on upstream 503")
                }

            val service =
                ArtworkProxyService(
                    adapterResolver = ServerAdapterResolver.single(adapter = adapter, serverId = "srv-silo"),
                    userRepository = InMemoryUserRepository(emptyList()),
                    imageTranscoder = transcoder,
                )

            service
                .getMediaArtwork(
                    principal = adminPrincipal,
                    ratingKey = "series-tvdb-251085",
                    kind = ArtworkKind.THUMB,
                    width = 160,
                    serverId = "srv-silo",
                    preferredFormat = ImageOutputFormat.WEBP,
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()

            coVerify(exactly = 1) { adapter.fetchArtwork("/api/v2/item-posters/series-tvdb-251085", null, null) }
            coVerify(exactly = 0) { adapter.fetchArtwork("/api/v2/item-posters/series-tvdb-251085", 160, any()) }
        }

        test("sanitizeImageContentType allows only safe raster image types and blocks SVG") {
            val allowed =
                listOf(
                    "image/png" to "image/png",
                    "IMAGE/JPEG; charset=utf-8" to "image/jpeg",
                    "image/webp" to "image/webp",
                    "image/gif" to "image/gif",
                    "image/avif" to "image/avif",
                    "image/bmp" to "image/bmp",
                )
            allowed.forEach { (raw, expected) ->
                ArtworkProxyService.sanitizeImageContentType(raw) shouldBe expected
            }

            val blocked =
                listOf(
                    null,
                    "",
                    "image/svg+xml",
                    "image/svg+xml; charset=utf-8",
                    "IMAGE/SVG+XML",
                    "image/x-icon",
                    "text/html",
                    "application/javascript",
                    "image/png\r\nX-Injected: 1",
                )
            blocked.forEach { raw ->
                ArtworkProxyService.sanitizeImageContentType(raw) shouldBe "application/octet-stream"
            }
        }

        test("validateAvatarTarget enforces media server image path allowlist and blocks arbitrary Plex endpoints") {
            val adapter = mockk<MediaServerAdapter>(relaxed = true)
            val service =
                ArtworkProxyService(
                    adapterResolver =
                        ServerAdapterResolver.single(
                            adapter = adapter,
                            baseUrlProvider = { "http://plex.local:32400" },
                        ),
                    userRepository = InMemoryUserRepository(emptyList()),
                )

            val allowedRelativePaths =
                listOf(
                    "/library/metadata/42/thumb",
                    "/library/sections/1/thumb",
                    "/photo/:/transcode",
                    "/:/resources/avatar.png",
                    "/users/101/avatar",
                    "/Users/u1/Images/Primary",
                    "/Items/i1/Images/Primary/0",
                    "/avatars/presets/fox.png",
                    "/api/v2/profile-avatars/farm-cow.5d41402abc4b2a76b9719d911017c592.png?exp=1767225600&sig=abc",
                )
            allowedRelativePaths.forEach { path ->
                service.validateAvatarTarget(path).shouldBeRight() shouldBe AvatarTarget.ServerPath(path)
            }

            val rejectedRelativePaths =
                listOf(
                    "/:/prefs",
                    "/accounts",
                    "/status/sessions",
                    "/library/all",
                    "/photo/:/transcodeEvil",
                    "/photo/:/transcode?url=http://169.254.169.254",
                    "/avatars/presets/fox.png?evil=1",
                    "/api/v2/profile-avatars/farm-cow.png?exp=1&sig=abc&extra=1",
                    "/Users/u1/Policy",
                    "http://plex.local:32400/:/prefs",
                    "http://plex.local:32400/accounts",
                    "http://plex.local:32400/status/sessions",
                    "/users/1%2f..%2faccounts",
                )
            rejectedRelativePaths.forEach { path ->
                service
                    .validateAvatarTarget(path)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            }
        }

        test("getExternalPoster snaps TMDB size buckets, caches hits, and rejects malformed paths, redirects, and non-raster types") {
            val seenUrls = mutableListOf<String>()
            val fetchCount = AtomicInteger(0)
            val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            val fakeFetcher =
                ExternalAvatarFetcher { url, _ ->
                    fetchCount.incrementAndGet()
                    seenUrls += url
                    when {
                        url.endsWith("/redirect.jpg") ->
                            ExternalAvatarHttpResponse(
                                statusCode = 302,
                                contentType = "text/plain",
                                contentLength = 0L,
                                locationHeader = "https://evil.example/x.jpg",
                                bytes = ByteArray(0),
                            ).right()
                        url.endsWith("/html.jpg") ->
                            ExternalAvatarHttpResponse(
                                statusCode = 200,
                                contentType = "text/html",
                                contentLength = 12L,
                                locationHeader = null,
                                bytes = "<html></html>".toByteArray(),
                            ).right()
                        url.endsWith("/missing.jpg") ->
                            ExternalAvatarHttpResponse(
                                statusCode = 404,
                                contentType = "text/plain",
                                contentLength = 0L,
                                locationHeader = null,
                                bytes = ByteArray(0),
                            ).right()
                        else ->
                            ExternalAvatarHttpResponse(
                                statusCode = 200,
                                contentType = "image/png",
                                contentLength = pngBytes.size.toLong(),
                                locationHeader = null,
                                bytes = pngBytes,
                            ).right()
                    }
                }
            val adapterResolver =
                mockk<ServerAdapterResolver> {
                    coEvery { activeServerAdapters() } returns emptyList()
                    coEvery { adapterForServer(any()) } returns null
                }
            val service =
                ArtworkProxyService(
                    adapterResolver = adapterResolver,
                    userRepository = InMemoryUserRepository(emptyList()),
                    dnsResolver = publicTestDns,
                    cache = BoundedArtworkCache(),
                    tmdbPosterFetcher = fakeFetcher,
                )
            try {
                service
                    .getExternalPoster("/../evil.jpg", width = 160)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                service
                    .getExternalPoster("/valid.jpg", width = 9999)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()

                val small = service.getExternalPoster("/odyssey.jpg", width = 160).shouldBeRight()
                small.bytes shouldBe pngBytes
                small.contentType shouldBe "image/png"
                // Cache hit does not trigger another upstream fetch; without transcoder, WEBP shares the same cache entry
                service.getExternalPoster("/odyssey.jpg", width = 160, preferredFormat = ImageOutputFormat.WEBP).shouldBeRight()
                service.getExternalPoster("/odyssey.jpg", width = 320).shouldBeRight()
                service.getExternalPoster("/odyssey.jpg", width = 342).shouldBeRight()
                service.getExternalPoster("/odyssey.jpg", width = 343).shouldBeRight()
                fetchCount.get() shouldBe 3
                seenUrls shouldBe
                    listOf(
                        "https://image.tmdb.org/t/p/w185/odyssey.jpg",
                        "https://image.tmdb.org/t/p/w342/odyssey.jpg",
                        "https://image.tmdb.org/t/p/w500/odyssey.jpg",
                    )

                service
                    .getExternalPoster("/redirect.jpg", width = 320)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                service
                    .getExternalPoster("/html.jpg", width = 320)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                service
                    .getExternalPoster("/missing.jpg", width = 320)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.NotFound>()
            } finally {
                service.close()
            }
        }

        test("getExternalPoster retries 5xx, rejects empty or oversized payloads, and transcodes when ImageTranscoder is available") {
            val serverErrorCalls = AtomicInteger(0)
            val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            val webpBytes = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x01, 0x02, 0x03, 0x04)
            val fakeFetcher =
                ExternalAvatarFetcher { url, _ ->
                    when {
                        url.endsWith("/flaky.jpg") ->
                            if (serverErrorCalls.incrementAndGet() == 1) {
                                ExternalAvatarHttpResponse(503, "text/plain", 0L, null, ByteArray(0)).right()
                            } else {
                                ExternalAvatarHttpResponse(200, "image/png", pngBytes.size.toLong(), null, pngBytes).right()
                            }
                        url.endsWith("/empty.jpg") ->
                            ExternalAvatarHttpResponse(200, "image/png", 0L, null, ByteArray(0)).right()
                        url.endsWith("/toolarge-header.jpg") ->
                            ExternalAvatarHttpResponse(200, "image/png", 5L * 1024 * 1024, null, ByteArray(0)).right()
                        url.endsWith("/toolarge-body.jpg") ->
                            ExternalAvatarHttpResponse(200, "image/png", null, null, ByteArray(4 * 1024 * 1024 + 1)).right()
                        else ->
                            ExternalAvatarHttpResponse(200, "image/png", pngBytes.size.toLong(), null, pngBytes).right()
                    }
                }
            val transcoder =
                object : ImageTranscoder {
                    override val isAvailable: Boolean = true

                    override suspend fun transcode(
                        input: ByteArray,
                        maxWidth: Int?,
                        maxHeight: Int?,
                        format: ImageOutputFormat,
                        quality: Int,
                    ): Either<MiruError, TranscodedImage> =
                        TranscodedImage(
                            bytes = webpBytes,
                            contentType = format.contentType,
                            width = maxWidth ?: 342,
                            height = maxHeight ?: 513,
                        ).right()
                }
            val adapterResolver =
                mockk<ServerAdapterResolver> {
                    coEvery { activeServerAdapters() } returns emptyList()
                    coEvery { adapterForServer(any()) } returns null
                }
            val service =
                ArtworkProxyService(
                    adapterResolver = adapterResolver,
                    userRepository = InMemoryUserRepository(emptyList()),
                    dnsResolver = publicTestDns,
                    cache = BoundedArtworkCache(),
                    imageTranscoder = transcoder,
                    tmdbPosterFetcher = fakeFetcher,
                )
            try {
                // 503 is not negative-cached; retry succeeds
                service
                    .getExternalPoster("/flaky.jpg", width = 320)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                val recovered = service.getExternalPoster("/flaky.jpg", width = 320).shouldBeRight()
                recovered.bytes shouldBe pngBytes
                serverErrorCalls.get() shouldBe 2

                service
                    .getExternalPoster("/empty.jpg", width = 320)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                service
                    .getExternalPoster("/toolarge-header.jpg", width = 320)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                service
                    .getExternalPoster("/toolarge-body.jpg", width = 320)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()

                val transcoded =
                    service.getExternalPoster("/transcode.jpg", width = 320, preferredFormat = ImageOutputFormat.WEBP).shouldBeRight()
                transcoded.bytes shouldBe webpBytes
                transcoded.contentType shouldBe ImageOutputFormat.WEBP.contentType
            } finally {
                service.close()
            }
        }
    })
