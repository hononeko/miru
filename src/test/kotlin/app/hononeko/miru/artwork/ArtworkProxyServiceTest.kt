package app.hononeko.miru.artwork

import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.toProblemDetails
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
import io.mockk.mockk
import java.io.IOException
import java.net.InetAddress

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
            adapter = adapter,
            userRepository = InMemoryUserRepository(users),
            externalAvatarClient = client,
            cache = BoundedArtworkCache(),
            plexBaseUrl = plexBaseUrl,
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
                    adapter = mockk(relaxed = true),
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
    })
