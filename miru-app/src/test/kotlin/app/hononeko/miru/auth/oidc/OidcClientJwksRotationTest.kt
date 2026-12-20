package app.hononeko.miru.auth.oidc

import app.hononeko.miru.config.OidcConfig
import app.hononeko.miru.domain.error.MiruError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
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
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds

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
    })
