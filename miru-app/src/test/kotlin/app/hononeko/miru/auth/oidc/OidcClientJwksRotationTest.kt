package app.hononeko.miru.auth.oidc

import app.hononeko.miru.config.OidcConfig
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
    })
