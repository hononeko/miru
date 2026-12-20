package app.hononeko.miru.auth.oidc

import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.interfaces.EdECPublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong

private val b64Url = Base64.getUrlEncoder().withoutPadding()

private fun bigIntToBase64Url(value: BigInteger): String {
    val raw = value.toByteArray()
    val unsigned = if (raw.size > 1 && raw[0].toInt() == 0) raw.copyOfRange(1, raw.size) else raw
    return b64Url.encodeToString(unsigned)
}

private fun bigIntFixedBase64Url(
    value: BigInteger,
    byteLen: Int,
): String {
    val raw = value.toByteArray()
    val out = ByteArray(byteLen)
    if (raw.size >= byteLen) {
        System.arraycopy(raw, raw.size - byteLen, out, 0, byteLen)
    } else {
        System.arraycopy(raw, 0, out, byteLen - raw.size, raw.size)
    }
    return b64Url.encodeToString(out)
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

private fun ecToJwk(
    pub: ECPublicKey,
    kid: String,
    alg: String = "ES256",
    crv: String = "P-256",
    coordBytes: Int = 32,
): JwkKey =
    JwkKey(
        kty = "EC",
        use = "sig",
        kid = kid,
        alg = alg,
        crv = crv,
        x = bigIntFixedBase64Url(pub.w.affineX, coordBytes),
        y = bigIntFixedBase64Url(pub.w.affineY, coordBytes),
    )

private fun ed25519ToJwk(
    pub: EdECPublicKey,
    kid: String,
): JwkKey {
    val yLittle = pub.point.y.toByteArray().reversedArray()
    val encoded = ByteArray(32)
    System.arraycopy(yLittle, 0, encoded, 0, minOf(yLittle.size, 32))
    if (pub.point.isXOdd) {
        encoded[31] = (encoded[31].toInt() or 0x80).toByte()
    }
    return JwkKey(
        kty = "OKP",
        use = "sig",
        kid = kid,
        alg = "EdDSA",
        crv = "Ed25519",
        x = b64Url.encodeToString(encoded),
    )
}

private fun signJwt(
    header: JsonObject,
    payload: JsonObject,
    alg: String,
    privateKey: PrivateKey?,
): String {
    val headerPart = b64Url.encodeToString(header.toString().toByteArray(Charsets.UTF_8))
    val payloadPart = b64Url.encodeToString(payload.toString().toByteArray(Charsets.UTF_8))
    val signingInput = "$headerPart.$payloadPart".toByteArray(Charsets.US_ASCII)

    if (privateKey == null) {
        return "$headerPart.$payloadPart.unsigned"
    }

    val jcaAlg =
        when (alg) {
            "RS256" -> "SHA256withRSA"
            "RS384" -> "SHA384withRSA"
            "RS512" -> "SHA512withRSA"
            "ES256" -> "SHA256withECDSAinP1363Format"
            "ES384" -> "SHA384withECDSAinP1363Format"
            "ES512" -> "SHA512withECDSAinP1363Format"
            "EdDSA" -> "Ed25519"
            else -> error("Unsupported test alg $alg")
        }

    val sig = Signature.getInstance(jcaAlg)
    sig.initSign(privateKey)
    sig.update(signingInput)
    val sigBytes = sig.sign()
    return "$headerPart.$payloadPart.${b64Url.encodeToString(sigBytes)}"
}

class OidcJwtVerifierTest :
    FunSpec({
        val nowMs = AtomicLong(1_700_000_000_000L)
        val nowSec = 1_700_000_000L
        val verifier = OidcJwtVerifier(clockSkewSeconds = 60L, clock = { nowMs.get() })

        val rsaKeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val ecKeyPair =
            KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val edKeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

        val rsaJwk = rsaToJwk(rsaKeyPair.public as RSAPublicKey, kid = "rsa-1")
        val ecJwk = ecToJwk(ecKeyPair.public as ECPublicKey, kid = "ec-1")
        val edJwk = ed25519ToJwk(edKeyPair.public as EdECPublicKey, kid = "ed-1")
        val jwkSet = JwkSet(keys = listOf(rsaJwk, ecJwk, edJwk))

        fun basePayload(
            iss: String = "https://idp.example.com",
            sub: String = "user-123",
            aud: String = "miru-client",
            nonce: String = "nonce-xyz",
            exp: Long = nowSec + 300L,
            iat: Long = nowSec - 10L,
            nbf: Long? = null,
        ): JsonObject =
            buildJsonObject {
                put("iss", iss)
                put("sub", sub)
                put("aud", aud)
                put("nonce", nonce)
                put("exp", exp)
                put("iat", iat)
                if (nbf != null) put("nbf", nbf)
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

        test("verifies valid RS256, ES256, and EdDSA tokens and extracts claims and groups") {
            val rsaToken =
                signJwt(
                    header = buildJsonObject { put("alg", "RS256"); put("kid", "rsa-1"); put("typ", "JWT") },
                    payload = basePayload(),
                    alg = "RS256",
                    privateKey = rsaKeyPair.private,
                )
            val rsaClaims =
                verifier
                    .verify(
                        idToken = rsaToken,
                        jwkSet = jwkSet,
                        expectedIssuer = "https://idp.example.com",
                        expectedClientId = "miru-client",
                        expectedNonce = "nonce-xyz",
                    ).shouldBeRight()
            rsaClaims.subject shouldBe "user-123"
            rsaClaims.preferredUsername shouldBe "sergiu"
            rsaClaims.email shouldBe "sergiu@example.com"
            rsaClaims.groups shouldBe setOf("miru-admins", "media")

            val ecToken =
                signJwt(
                    header = buildJsonObject { put("alg", "ES256"); put("kid", "ec-1") },
                    payload =
                        buildJsonObject {
                            put("iss", "https://idp.example.com")
                            put("sub", "ec-user")
                            put("aud", buildJsonArray { add(JsonPrimitive("miru-client")); add(JsonPrimitive("other")) })
                            put("azp", "miru-client")
                            put("nonce", "nonce-ec")
                            put("exp", nowSec + 300L)
                            put("iat", nowSec)
                            put("roles", "miru-users")
                        },
                    alg = "ES256",
                    privateKey = ecKeyPair.private,
                )
            val ecClaims =
                verifier
                    .verify(
                        idToken = ecToken,
                        jwkSet = jwkSet,
                        expectedIssuer = "https://idp.example.com",
                        expectedClientId = "miru-client",
                        expectedNonce = "nonce-ec",
                        groupsClaim = "roles",
                    ).shouldBeRight()
            ecClaims.subject shouldBe "ec-user"
            ecClaims.audiences shouldContainExactly listOf("miru-client", "other")
            ecClaims.groups shouldBe setOf("miru-users")

            val edToken =
                signJwt(
                    header = buildJsonObject { put("alg", "EdDSA"); put("kid", "ed-1") },
                    payload = basePayload(),
                    alg = "EdDSA",
                    privateKey = edKeyPair.private,
                )
            verifier
                .verify(
                    idToken = edToken,
                    jwkSet = jwkSet,
                    expectedIssuer = "https://idp.example.com",
                    expectedClientId = "miru-client",
                    expectedNonce = "nonce-xyz",
                ).shouldBeRight()
                .subject shouldBe "user-123"
        }

        test("rejects bad signature, alg=none, HS256, expired, wrong iss, aud, azp, nbf, iat, and nonce") {
            val otherRsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val badSigToken =
                signJwt(
                    header = buildJsonObject { put("alg", "RS256"); put("kid", "rsa-1") },
                    payload = basePayload(),
                    alg = "RS256",
                    privateKey = otherRsa.private,
                )
            verifier
                .verify(badSigToken, jwkSet, "https://idp.example.com", "miru-client", "nonce-xyz")
                .shouldBeLeft()
                .message shouldContain "signature"

            val algNoneToken =
                signJwt(
                    header = buildJsonObject { put("alg", "none") },
                    payload = basePayload(),
                    alg = "none",
                    privateKey = null,
                )
            verifier
                .verify(algNoneToken, jwkSet, "https://idp.example.com", "miru-client", "nonce-xyz")
                .shouldBeLeft()
                .message shouldContain "Unsupported"

            val hsToken =
                signJwt(
                    header = buildJsonObject { put("alg", "HS256") },
                    payload = basePayload(),
                    alg = "HS256",
                    privateKey = null,
                )
            verifier
                .verify(hsToken, jwkSet, "https://idp.example.com", "miru-client", "nonce-xyz")
                .shouldBeLeft()
                .message shouldContain "Unsupported"

            val expiredToken =
                signJwt(
                    header = buildJsonObject { put("alg", "RS256"); put("kid", "rsa-1") },
                    payload = basePayload(exp = nowSec - 120L),
                    alg = "RS256",
                    privateKey = rsaKeyPair.private,
                )
            verifier
                .verify(expiredToken, jwkSet, "https://idp.example.com", "miru-client", "nonce-xyz")
                .shouldBeLeft()
                .message shouldContain "expired"

            val futureNbfToken =
                signJwt(
                    header = buildJsonObject { put("alg", "RS256"); put("kid", "rsa-1") },
                    payload = basePayload(nbf = nowSec + 120L),
                    alg = "RS256",
                    privateKey = rsaKeyPair.private,
                )
            verifier
                .verify(futureNbfToken, jwkSet, "https://idp.example.com", "miru-client", "nonce-xyz")
                .shouldBeLeft()
                .message shouldContain "nbf"

            val wrongIssToken =
                signJwt(
                    header = buildJsonObject { put("alg", "RS256"); put("kid", "rsa-1") },
                    payload = basePayload(iss = "https://evil.example.com"),
                    alg = "RS256",
                    privateKey = rsaKeyPair.private,
                )
            verifier
                .verify(wrongIssToken, jwkSet, "https://idp.example.com", "miru-client", "nonce-xyz")
                .shouldBeLeft()
                .message shouldContain "iss"

            val wrongAudToken =
                signJwt(
                    header = buildJsonObject { put("alg", "RS256"); put("kid", "rsa-1") },
                    payload = basePayload(aud = "other-client"),
                    alg = "RS256",
                    privateKey = rsaKeyPair.private,
                )
            verifier
                .verify(wrongAudToken, jwkSet, "https://idp.example.com", "miru-client", "nonce-xyz")
                .shouldBeLeft()
                .message shouldContain "aud"

            val wrongNonceToken =
                signJwt(
                    header = buildJsonObject { put("alg", "RS256"); put("kid", "rsa-1") },
                    payload = basePayload(nonce = "wrong-nonce"),
                    alg = "RS256",
                    privateKey = rsaKeyPair.private,
                )
            verifier
                .verify(wrongNonceToken, jwkSet, "https://idp.example.com", "miru-client", "nonce-xyz")
                .shouldBeLeft()
                .message shouldContain "nonce"
        }

        test("returns UnknownKeyId failure when encountering an unknown kid") {
            val rotatedKeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val rotatedToken =
                signJwt(
                    header = buildJsonObject { put("alg", "RS256"); put("kid", "rsa-2") },
                    payload = basePayload(),
                    alg = "RS256",
                    privateKey = rotatedKeyPair.private,
                )

            verifier
                .verifyDetailed(rotatedToken, jwkSet, "https://idp.example.com", "miru-client", "nonce-xyz")
                .shouldBeLeft()
                .shouldBeInstanceOf<JwtVerificationFailure.UnknownKeyId>()
        }

        test("rejects malformed JWT structure, encoding, JSON, and missing alg header") {
            verifier.verify("only.two", jwkSet, "https://idp.example.com", "miru-client", null).shouldBeLeft()
            verifier.verify("a..c", jwkSet, "https://idp.example.com", "miru-client", null).shouldBeLeft()
            verifier.verify("!!!.abc.def", jwkSet, "https://idp.example.com", "miru-client", null).shouldBeLeft()
            verifier.verify("e30.!!!.def", jwkSet, "https://idp.example.com", "miru-client", null).shouldBeLeft()
            verifier.verify("e30.e30.!!!", jwkSet, "https://idp.example.com", "miru-client", null).shouldBeLeft()

            val badHeaderJson = b64Url.encodeToString("not-json".toByteArray())
            val emptyObj = b64Url.encodeToString("{}".toByteArray())
            verifier.verify("$badHeaderJson.$emptyObj.sig", jwkSet, "https://idp.example.com", "miru-client", null).shouldBeLeft()
            verifier.verify("$emptyObj.$badHeaderJson.sig", jwkSet, "https://idp.example.com", "miru-client", null).shouldBeLeft()

            val missingAlg =
                signJwt(
                    header = buildJsonObject { put("kid", "rsa-1") },
                    payload = basePayload(),
                    alg = "RS256",
                    privateKey = rsaKeyPair.private,
                )
            verifier
                .verify(missingAlg, jwkSet, "https://idp.example.com", "miru-client", "nonce-xyz")
                .shouldBeLeft()
                .message shouldContain "alg"
        }

        test("matches compatible keys when kid is omitted and skips malformed or non-sig JWKs") {
            val noKidToken =
                signJwt(
                    header = buildJsonObject { put("alg", "RS256") },
                    payload = basePayload(),
                    alg = "RS256",
                    privateKey = rsaKeyPair.private,
                )
            val mixedSet =
                JwkSet(
                    keys =
                        listOf(
                            rsaJwk.copy(use = "enc"),
                            rsaJwk.copy(alg = "RS384"),
                            JwkKey(kty = "RSA", use = null, alg = null, n = null, e = rsaJwk.e),
                            JwkKey(kty = "RSA", use = null, alg = null, n = rsaJwk.n, e = null),
                            JwkKey(kty = "RSA", use = null, alg = null, n = "", e = ""),
                            rsaJwk.copy(use = null, alg = null),
                        ),
                )
            verifier
                .verify(noKidToken, mixedSet, "https://idp.example.com", "miru-client", "nonce-xyz")
                .shouldBeRight()
                .subject shouldBe "user-123"

            verifier
                .verify(noKidToken, JwkSet(keys = emptyList()), "https://idp.example.com", "miru-client", "nonce-xyz")
                .shouldBeLeft()
                .message shouldContain "No compatible"

            // Malformed EC and OKP JWKs fail verification cleanly instead of throwing
            val badEcKeys =
                JwkSet(
                    keys =
                        listOf(
                            JwkKey(kty = "EC", kid = "ec-bad", crv = null, x = ecJwk.x, y = ecJwk.y),
                            JwkKey(kty = "EC", kid = "ec-bad", crv = "P-384", x = ecJwk.x, y = ecJwk.y),
                            JwkKey(kty = "EC", kid = "ec-bad", crv = "P-256", x = null, y = ecJwk.y),
                            JwkKey(kty = "EC", kid = "ec-bad", crv = "P-256", x = ecJwk.x, y = null),
                            JwkKey(kty = "EC", kid = "ec-bad", crv = "P-256", x = "", y = ""),
                        ),
                )
            val ecBadKidToken =
                signJwt(
                    header = buildJsonObject { put("alg", "ES256"); put("kid", "ec-bad") },
                    payload = basePayload(),
                    alg = "ES256",
                    privateKey = ecKeyPair.private,
                )
            verifier.verify(ecBadKidToken, badEcKeys, "https://idp.example.com", "miru-client", "nonce-xyz").shouldBeLeft()

            val badEdKeys =
                JwkSet(
                    keys =
                        listOf(
                            JwkKey(kty = "OKP", kid = "ed-bad", crv = "Ed448", x = edJwk.x),
                            JwkKey(kty = "OKP", kid = "ed-bad", crv = "Ed25519", x = null),
                            JwkKey(kty = "OKP", kid = "ed-bad", crv = "Ed25519", x = b64Url.encodeToString(byteArrayOf(1, 2, 3))),
                        ),
                )
            val edBadKidToken =
                signJwt(
                    header = buildJsonObject { put("alg", "EdDSA"); put("kid", "ed-bad") },
                    payload = basePayload(),
                    alg = "EdDSA",
                    privateKey = edKeyPair.private,
                )
            verifier.verify(edBadKidToken, badEdKeys, "https://idp.example.com", "miru-client", "nonce-xyz").shouldBeLeft()
        }

        test("validates missing/invalid claims, azp, nbf, future iat, optional nonce, and nested dot-path groups") {
            fun signRsa(payload: JsonObject) =
                signJwt(
                    header = buildJsonObject { put("alg", "RS256"); put("kid", "rsa-1") },
                    payload = payload,
                    alg = "RS256",
                    privateKey = rsaKeyPair.private,
                )

            // Missing iss, sub, aud, exp, iat, nonce
            verifier
                .verify(
                    signRsa(buildJsonObject { put("sub", "u") }),
                    jwkSet,
                    "https://idp.example.com",
                    "miru-client",
                    null,
                ).shouldBeLeft()
            verifier
                .verify(
                    signRsa(buildJsonObject { put("iss", "https://idp.example.com"); put("sub", "   ") }),
                    jwkSet,
                    "https://idp.example.com",
                    "miru-client",
                    null,
                ).shouldBeLeft()
            verifier
                .verify(
                    signRsa(buildJsonObject { put("iss", "https://idp.example.com"); put("sub", "u"); put("aud", "   ") }),
                    jwkSet,
                    "https://idp.example.com",
                    "miru-client",
                    null,
                ).shouldBeLeft()
            verifier
                .verify(
                    signRsa(
                        buildJsonObject {
                            put("iss", "https://idp.example.com")
                            put("sub", "u")
                            put("aud", buildJsonArray { add(JsonPrimitive(123)) })
                        },
                    ),
                    jwkSet,
                    "https://idp.example.com",
                    "miru-client",
                    null,
                ).shouldBeLeft()
            verifier
                .verify(
                    signRsa(
                        buildJsonObject {
                            put("iss", "https://idp.example.com")
                            put("sub", "u")
                            put("aud", "miru-client")
                            put("azp", "wrong-azp")
                            put("exp", nowSec + 300L)
                            put("iat", nowSec)
                        },
                    ),
                    jwkSet,
                    "https://idp.example.com",
                    "miru-client",
                    null,
                ).shouldBeLeft()
            verifier
                .verify(
                    signRsa(
                        buildJsonObject {
                            put("iss", "https://idp.example.com")
                            put("sub", "u")
                            put("aud", "miru-client")
                            put("iat", nowSec)
                        },
                    ),
                    jwkSet,
                    "https://idp.example.com",
                    "miru-client",
                    null,
                ).shouldBeLeft()
            verifier
                .verify(
                    signRsa(
                        buildJsonObject {
                            put("iss", "https://idp.example.com")
                            put("sub", "u")
                            put("aud", "miru-client")
                            put("exp", nowSec + 300L)
                        },
                    ),
                    jwkSet,
                    "https://idp.example.com",
                    "miru-client",
                    null,
                ).shouldBeLeft()
            verifier
                .verify(
                    signRsa(basePayload(iat = nowSec + 600L)),
                    jwkSet,
                    "https://idp.example.com",
                    "miru-client",
                    "nonce-xyz",
                ).shouldBeLeft()
            verifier
                .verify(
                    signRsa(
                        buildJsonObject {
                            put("iss", "https://idp.example.com")
                            put("sub", "u")
                            put("aud", "miru-client")
                            put("exp", nowSec + 300L)
                            put("iat", nowSec)
                        },
                    ),
                    jwkSet,
                    "https://idp.example.com",
                    "miru-client",
                    "expected-nonce",
                ).shouldBeLeft()

            // Valid nested dot-path groups, past nbf, name, email_verified, and optional nonce=null
            val nestedPayload =
                buildJsonObject {
                    put("iss", "https://idp.example.com")
                    put("sub", "u-nested")
                    put("aud", "miru-client")
                    put("azp", "miru-client")
                    put("exp", nowSec + 300L)
                    put("iat", nowSec - 10L)
                    put("nbf", nowSec - 5L)
                    put("name", "  Jane Doe  ")
                    put("preferred_username", "  ")
                    put("email", "  ")
                    put("email_verified", true)
                    put(
                        "realm_access",
                        buildJsonObject {
                            put(
                                "roles",
                                buildJsonArray {
                                    add(JsonPrimitive("  admin  "))
                                    add(JsonPrimitive("   "))
                                    add(JsonPrimitive(42))
                                },
                            )
                        },
                    )
                }
            val nestedClaims =
                verifier
                    .verify(
                        idToken = signRsa(nestedPayload),
                        jwkSet = jwkSet,
                        expectedIssuer = "https://idp.example.com",
                        expectedClientId = "miru-client",
                        expectedNonce = null,
                        groupsClaim = "realm_access.roles",
                    ).shouldBeRight()
            nestedClaims.name shouldBe "Jane Doe"
            nestedClaims.preferredUsername shouldBe null
            nestedClaims.email shouldBe null
            nestedClaims.emailVerified shouldBe true
            nestedClaims.groups shouldBe setOf("admin")

            // Missing nested path or non-object intermediate returns empty groups
            val missingNested =
                verifier
                    .verify(
                        idToken = signRsa(nestedPayload),
                        jwkSet = jwkSet,
                        expectedIssuer = "https://idp.example.com",
                        expectedClientId = "miru-client",
                        expectedNonce = null,
                        groupsClaim = "realm_access.missing.path",
                    ).shouldBeRight()
            missingNested.groups shouldBe emptySet()

            // Blank string groups claim returns empty set
            val blankGroupsPayload =
                buildJsonObject {
                    put("iss", "https://idp.example.com")
                    put("sub", "u-blank-groups")
                    put("aud", "miru-client")
                    put("exp", nowSec + 300L)
                    put("iat", nowSec)
                    put("groups", "   ")
                }
            verifier
                .verify(signRsa(blankGroupsPayload), jwkSet, "https://idp.example.com", "miru-client", null)
                .shouldBeRight()
                .groups shouldBe emptySet()
        }
    })
