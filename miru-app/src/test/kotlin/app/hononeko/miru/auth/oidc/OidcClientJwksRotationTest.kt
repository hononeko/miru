package app.hononeko.miru.auth.oidc

import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.config.OidcConfig
import app.hononeko.miru.domain.error.MiruError
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds
import app.hononeko.miru.oidc.client.OidcClient

private val b64Url = Base64.getUrlEncoder().withoutPadding()

private fun bigIntToBase64Url(value: BigInteger): String {
    val raw = value.toByteArray()
    val unsigned = if (raw.size > 1 && raw[0].toInt() == 0) raw.copyOfRange(1, raw.size) else raw
    return b64Url.encodeToString(unsigned)
}

private fun rsaToJwk(
    pub: RSAPublicKey,
    kid: String,
    alg: String = "RS256",
): JwkKey =
    JwkKey(
        kty = "RSA",
        use = "sig",
        kid = kid,
        alg = alg,
        n = bigIntToBase64Url(pub.modulus),
        e = bigIntToBase64Url(pub.publicExponent),
    )

private fun signRs256Jwt(
    header: JsonObject,
    payload: JsonObject,
    privateKey: PrivateKey,
): String {
    val headerPart = b64Url.encodeToString(header.toString().toByteArray(Charsets.UTF_8))
    val payloadPart = b64Url.encodeToString(payload.toString().toByteArray(Charsets.UTF_8))
    val signingInput = "$headerPart.$payloadPart".toByteArray(Charsets.US_ASCII)
    val sig = Signature.getInstance("SHA256withRSA")
    sig.initSign(privateKey)
    sig.update(signingInput)
    return "$headerPart.$payloadPart.${b64Url.encodeToString(sig.sign())}"
}

class OidcClientJwksRotationTest :
    FunSpec({
        test("refreshes JWKS once on key rotation when encountering an unknown kid") {
            val nowMs = AtomicLong(1_700_000_000_000L)
            val nowSec = 1_700_000_000L
            val verifier = OidcJwtVerifier(clockSkewSeconds = 60L, clock = { nowMs.get() })
            val rsaKeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val rotatedKeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val rsaJwk = rsaToJwk(rsaKeyPair.public as RSAPublicKey, kid = "rsa-1")
            val rotatedJwk = rsaToJwk(rotatedKeyPair.public as RSAPublicKey, kid = "rsa-2")
            val jwksFetches = AtomicInteger(0)

            val payload =
                buildJsonObject {
                    put("iss", "https://idp.example.com")
                    put("sub", "user-123")
                    put("aud", "miru-client")
                    put("nonce", "nonce-xyz")
                    put("exp", nowSec + 300L)
                    put("iat", nowSec - 10L)
                    put("preferred_username", "sergiu")
                    put("email", "sergiu@example.com")
                    put(
                        "groups",
                        buildJsonArray {
                            add(JsonPrimitive("miru-admins"))
                            add(JsonPrimitive("media"))
                        },
                    )
                }

            val rotatedToken =
                signRs256Jwt(
                    header = buildJsonObject { put("alg", "RS256"); put("kid", "rsa-2") },
                    payload = payload,
                    privateKey = rotatedKeyPair.private,
                )

            val jsonFormat = Json { encodeDefaults = true }
            val engine =
                MockEngine { request ->
                    when (request.url.encodedPath) {
                        "/.well-known/openid-configuration" ->
                            respond(
                                content =
                                    jsonFormat.encodeToString(
                                        OidcDiscoveryDocument(
                                            issuer = "https://idp.example.com",
                                            authorizationEndpoint = "https://idp.example.com/auth",
                                            tokenEndpoint = "https://idp.example.com/token",
                                            jwksUri = "https://idp.example.com/jwks",
                                        ),
                                    ),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )

                        "/jwks" -> {
                            val count = jwksFetches.incrementAndGet()
                            val keysToServe = if (count == 1) JwkSet(listOf(rsaJwk)) else JwkSet(listOf(rsaJwk, rotatedJwk))
                            respond(
                                content = jsonFormat.encodeToString(keysToServe),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }

                        else -> respond("not found", HttpStatusCode.NotFound)
                    }
                }

            OidcClient(
                config =
                    OidcConfig(
                        enabled = true,
                        issuerUrl = "https://idp.example.com",
                        clientId = "miru-client",
                        redirectUri = "http://localhost:8080/api/v1/auth/oidc/callback",
                        adminGroups = setOf("miru-admins"),
                    ),
                jwtVerifier = verifier,
                engine = engine,
                clock = { nowMs.get() },
            ).use { client ->
                val initialToken =
                    signRs256Jwt(
                        header = buildJsonObject { put("alg", "RS256"); put("kid", "rsa-1") },
                        payload = payload,
                        privateKey = rsaKeyPair.private,
                    )
                client.verifyIdToken(initialToken, "nonce-xyz").shouldBeRight()
                jwksFetches.get() shouldBe 1

                val claims = client.verifyIdToken(rotatedToken, "nonce-xyz").shouldBeRight()
                claims.subject shouldBe "user-123"
                jwksFetches.get() shouldBe 2
            }
        }

        test("propagates CancellationException during response body reads and maps invalid JSON or I/O errors cleanly") {
            val jsonFormat = Json { encodeDefaults = true }
            val validDiscovery =
                jsonFormat.encodeToString(
                    OidcDiscoveryDocument(
                        issuer = "https://idp.example.com",
                        authorizationEndpoint = "https://idp.example.com/auth",
                        tokenEndpoint = "https://idp.example.com/token",
                        userinfoEndpoint = "https://idp.example.com/userinfo",
                        jwksUri = "https://idp.example.com/jwks",
                    ),
                )

            // 1) Cancellation while reading discovery, userinfo, and JWKS bodies must propagate as CancellationException.
            suspend fun assertBodyReadCancellationPropagates(
                pathToStall: String,
                invoke: suspend (OidcClient) -> Unit,
            ) {
                val bodyRequested = CompletableDeferred<Unit>()
                val stalledChannel = ByteChannel(autoFlush = true)
                val engine =
                    MockEngine { request ->
                        when (request.url.encodedPath) {
                            pathToStall -> {
                                bodyRequested.complete(Unit)
                                respond(
                                    content = stalledChannel,
                                    status = HttpStatusCode.OK,
                                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                )
                            }

                            "/.well-known/openid-configuration" ->
                                respond(
                                    content = validDiscovery,
                                    status = HttpStatusCode.OK,
                                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                )

                            else -> respond("not found", HttpStatusCode.NotFound)
                        }
                    }

                OidcClient(
                    config =
                        OidcConfig(
                            enabled = true,
                            issuerUrl = "https://idp.example.com",
                            clientId = "miru-client",
                            redirectUri = "http://localhost:8080/api/v1/auth/oidc/callback",
                            adminGroups = setOf("miru-admins"),
                        ),
                    engine = engine,
                ).use { client ->
                    var caughtCancellation = false
                    var returnedNormally = false
                    val job =
                        launch(Dispatchers.Default) {
                            try {
                                invoke(client)
                                returnedNormally = true
                            } catch (e: CancellationException) {
                                caughtCancellation = true
                                throw e
                            }
                        }
                    withTimeout(5.seconds) { bodyRequested.await() }
                    job.cancel()
                    withTimeout(5.seconds) { job.join() }
                    caughtCancellation shouldBe true
                    returnedNormally shouldBe false
                    stalledChannel.close()
                }
            }

            assertBodyReadCancellationPropagates("/.well-known/openid-configuration") { it.getDiscovery() }
            assertBodyReadCancellationPropagates("/userinfo") { it.fetchUserInfo("access-tok") }
            assertBodyReadCancellationPropagates("/jwks") { it.verifyIdToken("a.b.c", null) }
            assertBodyReadCancellationPropagates("/token") { it.exchangeCode("code-1", "verifier-1") }

            // 2) Invalid JSON vs body-read I/O failures map to UpstreamAuthError / UpstreamUnavailable.
            val invalidJsonEngine =
                MockEngine { request ->
                    when (request.url.encodedPath) {
                        "/.well-known/openid-configuration" ->
                            respond(
                                content = validDiscovery,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )

                        "/userinfo" ->
                            respond(
                                content = "[]",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )

                        "/jwks" ->
                            respond(
                                content = "{not-json",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )

                        "/token" -> {
                            val broken = ByteChannel(autoFlush = true).apply { cancel(IOException("stream reset")) }
                            respond(
                                content = broken,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }

                        else -> respond("not found", HttpStatusCode.NotFound)
                    }
                }

            OidcClient(
                config =
                    OidcConfig(
                        enabled = true,
                        issuerUrl = "https://idp.example.com",
                        clientId = "miru-client",
                        redirectUri = "http://localhost:8080/api/v1/auth/oidc/callback",
                        adminGroups = setOf("miru-admins"),
                    ),
                engine = invalidJsonEngine,
            ).use { client ->
                client.fetchUserInfo("tok").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                client.verifyIdToken("a.b.c", null).shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                client.exchangeCode("c", "v").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            }

            // 3) Invalid discovery JSON -> UpstreamAuthError
            val badDiscoveryEngine =
                MockEngine {
                    respond(
                        content = "{bad",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            OidcClient(
                config =
                    OidcConfig(
                        enabled = true,
                        issuerUrl = "https://idp.example.com",
                        clientId = "miru-client",
                        redirectUri = "http://localhost:8080/api/v1/auth/oidc/callback",
                        adminGroups = setOf("miru-admins"),
                    ),
                engine = badDiscoveryEngine,
            ).use { client ->
                client.getDiscovery().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            }
        }

        test("rejects unsafe discovery URLs, handles token endpoint OIDC errors, missing userinfoEndpoint, and network failures") {
            val badEndpoints =
                listOf(
                    """{"issuer":"https://idp.example.com","authorization_endpoint":"ftp://idp/auth",""" +
                        """"token_endpoint":"https://idp/t","jwks_uri":"https://idp/j"}""",
                    """{"issuer":"https://idp.example.com","authorization_endpoint":"https://user:pw@idp/auth",""" +
                        """"token_endpoint":"https://idp/t","jwks_uri":"https://idp/j"}""",
                    """{"issuer":"https://idp.example.com","authorization_endpoint":"https://idp/auth",""" +
                        """"token_endpoint":"https://idp/t","jwks_uri":"https://idp/j","userinfo_endpoint":"https://bad host/u"}""",
                    """{"issuer":"https://idp.example.com","authorization_endpoint":"https://idp/auth",""" +
                        """"token_endpoint":"https://idp/t","jwks_uri":"https://idp/j","end_session_endpoint":"http:///no-host"}""",
                )
            for (discJson in badEndpoints) {
                OidcClient(
                    config =
                        OidcConfig(
                            enabled = true,
                            issuerUrl = "https://idp.example.com",
                            clientId = "miru-client",
                            redirectUri = "http://localhost:8080/api/v1/auth/oidc/callback",
                            adminGroups = setOf("miru-admins"),
                        ),
                    engine =
                        MockEngine {
                            respond(
                                discJson,
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        },
                ).use { client ->
                    client.getDiscovery().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                }
            }

            // Missing userinfo_endpoint returns Right(null); token 400 OIDC error JSON & network errors map cleanly
            val minimalDiscovery =
                """
                {
                  "issuer": "https://idp.example.com",
                  "authorization_endpoint": "https://idp.example.com/authorize",
                  "token_endpoint": "https://idp.example.com/token",
                  "jwks_uri": "https://idp.example.com/jwks"
                }
                """.trimIndent()
            var tokenMode = "oidc-error"
            OidcClient(
                config =
                    OidcConfig(
                        enabled = true,
                        issuerUrl = "https://idp.example.com",
                        clientId = "miru-client",
                        clientSecret = "super-oidc-secret",
                        redirectUri = "http://localhost:8080/api/v1/auth/oidc/callback",
                        adminGroups = setOf("miru-admins"),
                    ),
                engine =
                    MockEngine { req ->
                        when (req.url.encodedPath) {
                            "/.well-known/openid-configuration" ->
                                respond(
                                    minimalDiscovery,
                                    HttpStatusCode.OK,
                                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                )
                            "/token" ->
                                when (tokenMode) {
                                    "oidc-error" ->
                                        respond(
                                            """{"error":"invalid_grant","error_description":"code expired"}""",
                                            HttpStatusCode.BadRequest,
                                            headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                        )
                                    "plain-error" -> respond("upstream failed", HttpStatusCode.BadGateway)
                                    else -> throw IOException("socket reset with super-oidc-secret")
                                }
                            "/jwks" -> throw IOException("jwks down")
                            else -> respond("not found", HttpStatusCode.NotFound)
                        }
                    },
            ).use { client ->
                client.fetchUserInfo("at-1").shouldBeRight() shouldBe null

                client.exchangeCode("code-1", "ver-1").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                tokenMode = "plain-error"
                client.exchangeCode("code-1", "ver-1").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                tokenMode = "io-error"
                val netErr = client.exchangeCode("code-1", "ver-1").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                netErr.message.contains("super-oidc-secret") shouldBe false

                client.verifyIdToken("a.b.c", null).shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            }
        }

        test("rejects cloud metadata, link-local, non-canonical IPv4, and DNS-rebinding OIDC endpoints while permitting loopback/LAN") {
            val blockedUrls =
                listOf(
                    "http://169.254.169.254/latest/meta-data",
                    "http://100.100.100.200/latest/meta-data",
                    "http://[fd00:ec2::254]/latest/meta-data",
                    "http://[fe80::1]/token",
                    "http://metadata.google.internal/computeMetadata/v1",
                    "http://2130706433/token",
                    "http://0.0.0.0/token",
                    "http://224.0.0.1/token",
                    "http://[::ffff:169.254.169.254]/token",
                )
            for (blocked in blockedUrls) {
                val discoveryDocs =
                    listOf(
                        """{"issuer":"https://idp.example.com","authorization_endpoint":"$blocked",""" +
                            """"token_endpoint":"https://idp.example.com/t","jwks_uri":"https://idp.example.com/j"}""",
                        """{"issuer":"https://idp.example.com","authorization_endpoint":"https://idp.example.com/a",""" +
                            """"token_endpoint":"$blocked","jwks_uri":"https://idp.example.com/j"}""",
                        """{"issuer":"https://idp.example.com","authorization_endpoint":"https://idp.example.com/a",""" +
                            """"token_endpoint":"https://idp.example.com/t","jwks_uri":"$blocked"}""",
                        """{"issuer":"https://idp.example.com","authorization_endpoint":"https://idp.example.com/a",""" +
                            """"token_endpoint":"https://idp.example.com/t","jwks_uri":"https://idp.example.com/j",""" +
                            """"userinfo_endpoint":"$blocked"}""",
                        """{"issuer":"https://idp.example.com","authorization_endpoint":"https://idp.example.com/a",""" +
                            """"token_endpoint":"https://idp.example.com/t","jwks_uri":"https://idp.example.com/j",""" +
                            """"end_session_endpoint":"$blocked"}""",
                    )
                for (doc in discoveryDocs) {
                    OidcClient(
                        config =
                            OidcConfig(
                                enabled = true,
                                issuerUrl = "https://idp.example.com",
                                clientId = "miru-client",
                                redirectUri = "http://localhost:8080/api/v1/auth/oidc/callback",
                                adminGroups = setOf("miru-admins"),
                            ),
                        engine =
                            MockEngine {
                                respond(
                                    doc,
                                    HttpStatusCode.OK,
                                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                )
                            },
                    ).use { client ->
                        client.getDiscovery().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                    }
                }
            }

            // DNS rebinding after discovery is cached must block token, JWKS, and userinfo requests before hitting the wire
            var rebindToImds = false
            val engineHits = AtomicInteger(0)
            val dynamicDns =
                DnsResolver {
                    val ip = if (rebindToImds) "169.254.169.254" else "192.168.1.50"
                    listOf(InetAddress.getByName(ip))
                }
            val validDiscovery =
                """
                {
                  "issuer": "https://auth.lan.example",
                  "authorization_endpoint": "https://auth.lan.example/authorize",
                  "token_endpoint": "https://auth.lan.example/token",
                  "userinfo_endpoint": "https://auth.lan.example/userinfo",
                  "jwks_uri": "https://auth.lan.example/jwks"
                }
                """.trimIndent()
            OidcClient(
                config =
                    OidcConfig(
                        enabled = true,
                        issuerUrl = "https://auth.lan.example",
                        clientId = "miru-client",
                        clientSecret = TestCredentials.token(prefix = "oidc", seed = "oidc-rebind-secret"),
                        redirectUri = "http://localhost:8080/api/v1/auth/oidc/callback",
                        adminGroups = setOf("miru-admins"),
                    ),
                engine =
                    MockEngine { req ->
                        engineHits.incrementAndGet()
                        when (req.url.encodedPath) {
                            "/.well-known/openid-configuration" ->
                                respond(
                                    validDiscovery,
                                    HttpStatusCode.OK,
                                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                )
                            else -> respond("""{"ok":true}""", HttpStatusCode.OK)
                        }
                    },
                dnsResolver = dynamicDns,
                validateSsrfDns = true,
            ).use { client ->
                client.getDiscovery().shouldBeRight()
                engineHits.get() shouldBe 1

                rebindToImds = true
                client.exchangeCode("code-1", "ver-1").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                client.fetchUserInfo("tok-1").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                client.verifyIdToken("a.b.c", null).shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                // Zero outbound HTTP calls made after DNS flipped to IMDS
                engineHits.get() shouldBe 1
            }
        }

        test("enforces bounded streaming response size across discovery, token, JWKS, and userinfo without draining unbounded streams") {
            val maxBytes = 1024
            val validDiscovery =
                """
                {
                  "issuer": "https://idp.example.com",
                  "authorization_endpoint": "https://idp.example.com/authorize",
                  "token_endpoint": "https://idp.example.com/token",
                  "userinfo_endpoint": "https://idp.example.com/userinfo",
                  "jwks_uri": "https://idp.example.com/jwks"
                }
                """.trimIndent()

            // 1. Declared Content-Length over cap rejected immediately
            OidcClient(
                config =
                    OidcConfig(
                        enabled = true,
                        issuerUrl = "https://idp.example.com",
                        clientId = "miru-client",
                        redirectUri = "http://localhost:8080/api/v1/auth/oidc/callback",
                        adminGroups = setOf("miru-admins"),
                    ),
                engine =
                    MockEngine {
                        respond(
                            content = "x".repeat(maxBytes + 64),
                            status = HttpStatusCode.OK,
                            headers =
                                headersOf(
                                    HttpHeaders.ContentType to listOf(ContentType.Application.Json.toString()),
                                    HttpHeaders.ContentLength to listOf((maxBytes + 64).toString()),
                                ),
                        )
                    },
                maxResponseBodyBytes = maxBytes,
            ).use { client ->
                val err = client.getDiscovery().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                err.message shouldContain "exceeds maximum size"
            }

            // 2. Chunked / unknown-length oversized streams abort early on token, JWKS, and userinfo
            suspend fun assertChunkedOversizedAborts(
                oversizedPath: String,
                invoke: suspend (OidcClient) -> Unit,
            ) {
                val channel = ByteChannel(autoFlush = true)
                val chunksWritten = AtomicInteger(0)
                val writerJob =
                    launch(Dispatchers.IO) {
                        val chunk = ByteArray(16 * 1024) { 'a'.code.toByte() }
                        try {
                            // Attempt to stream 32 MiB (far exceeding Ktor's 1 MiB ByteChannel buffer)
                            repeat(2048) {
                                channel.writeFully(chunk, 0, chunk.size)
                                chunksWritten.incrementAndGet()
                            }
                            channel.close()
                        } catch (_: Throwable) {
                            // Expected when client stops reading after hitting maxResponseBodyBytes
                        }
                    }
                try {
                    OidcClient(
                        config =
                            OidcConfig(
                                enabled = true,
                                issuerUrl = "https://idp.example.com",
                                clientId = "miru-client",
                                redirectUri = "http://localhost:8080/api/v1/auth/oidc/callback",
                                adminGroups = setOf("miru-admins"),
                            ),
                        engine =
                            MockEngine { req ->
                                when (req.url.encodedPath) {
                                    oversizedPath ->
                                        respond(
                                            content = channel,
                                            status = HttpStatusCode.OK,
                                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                        )
                                    "/.well-known/openid-configuration" ->
                                        respond(
                                            content = validDiscovery,
                                            status = HttpStatusCode.OK,
                                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                        )
                                    else -> respond("not found", HttpStatusCode.NotFound)
                                }
                            },
                        maxResponseBodyBytes = maxBytes,
                    ).use { client ->
                        invoke(client)
                    }
                    // Must stop well before draining 32 MiB (2048 chunks), allowing headroom for Ktor's 2-stage ByteChannel buffers
                    chunksWritten.get() shouldBeLessThan 512
                } finally {
                    writerJob.cancel()
                    channel.close()
                }
            }

            assertChunkedOversizedAborts("/.well-known/openid-configuration") { client ->
                client.getDiscovery().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>().message shouldContain
                    "exceeds maximum size"
            }
            assertChunkedOversizedAborts("/token") { client ->
                client.exchangeCode("c", "v").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>().message shouldContain
                    "exceeds maximum size"
            }
            assertChunkedOversizedAborts("/jwks") { client ->
                client.verifyIdToken("a.b.c", null).shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>().message shouldContain
                    "exceeds maximum size"
            }
            assertChunkedOversizedAborts("/userinfo") { client ->
                client.fetchUserInfo("tok").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>().message shouldContain
                    "exceeds maximum size"
            }
        }

        test("default hardened engine allows loopback IdP, blocks HTTP redirects, and closes cleanly") {
            val redirectTargetHits = AtomicInteger(0)
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/.well-known/openid-configuration") { ex ->
                val base = "http://127.0.0.1:${server.address.port}"
                val payload =
                    (
                        """{"issuer":"$base","authorization_endpoint":"$base/auth",""" +
                            """"token_endpoint":"$base/token","jwks_uri":"$base/jwks"}"""
                    ).toByteArray(StandardCharsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
            server.createContext("/jwks") { ex ->
                ex.responseHeaders.add("Location", "http://127.0.0.1:${server.address.port}/redirected-secret")
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            server.createContext("/redirected-secret") { ex ->
                redirectTargetHits.incrementAndGet()
                val body = """{"keys":[]}""".toByteArray(StandardCharsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.start()
            try {
                val issuerUrl = "http://127.0.0.1:${server.address.port}"
                OidcClient(
                    config =
                        OidcConfig(
                            enabled = true,
                            issuerUrl = issuerUrl,
                            clientId = "miru-client",
                            redirectUri = "http://localhost:8080/api/v1/auth/oidc/callback",
                            adminGroups = setOf("miru-admins"),
                        ),
                ).use { client ->
                    // Real default engine + real SystemDnsResolver accepts 127.0.0.1 loopback IdP
                    client.getDiscovery().shouldBeRight().issuer shouldBe issuerUrl
                    // 302 redirect on JWKS must NOT be followed at either OkHttp or Ktor layer
                    val err = client.verifyIdToken("a.b.c", null).shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    err.message shouldContain "302"
                    redirectTargetHits.get() shouldBe 0
                }
            } finally {
                server.stop(0)
            }
        }

        test("closes DNS-rebinding TOCTOU at OkHttp TCP connect time before reaching metadata IP") {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val hits = AtomicInteger(0)
            server.createContext("/") { ex ->
                hits.incrementAndGet()
                val body = """{"issuer":"http://rebind-oidc.example.test:${server.address.port}"}""".toByteArray(StandardCharsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.start()
            try {
                val calls = AtomicInteger(0)
                val rebindingDns =
                    DnsResolver {
                        if (calls.incrementAndGet() == 1) {
                            listOf(InetAddress.getByName("93.184.216.34"))
                        } else {
                            listOf(InetAddress.getByName("169.254.169.254"))
                        }
                    }
                val issuerUrl = "http://rebind-oidc.example.test:${server.address.port}"
                OidcClient(
                    config =
                        OidcConfig(
                            enabled = true,
                            issuerUrl = issuerUrl,
                            clientId = "miru-client",
                            redirectUri = "http://localhost:8080/api/v1/auth/oidc/callback",
                            adminGroups = setOf("miru-admins"),
                        ),
                    dnsResolver = rebindingDns,
                    validateSsrfDns = true,
                ).use { client ->
                    val err = client.getDiscovery().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                    err.message shouldContain "blocked"
                    hits.get() shouldBe 0
                    calls.get() shouldBe 2
                }
            } finally {
                server.stop(0)
            }
        }
    })
