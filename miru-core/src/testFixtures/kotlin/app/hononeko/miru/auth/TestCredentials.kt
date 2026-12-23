package app.hononeko.miru.auth

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicLong

private const val MIN_SESSION_SECRET_LENGTH = 32
private const val DEFAULT_KEY_LENGTH = 48
private const val DEFAULT_PASSWORD_LENGTH = 16
private const val DEFAULT_TOKEN_BYTES = 18
private const val DEFAULT_API_KEY_BYTES = 24
private const val JELLYFIN_KEY_BYTES = 16
private const val WEBHOOK_SECRET_BYTES = 24
private const val S3_ACCESS_KEY_PREFIX = "TESTKEY"
private const val S3_ACCESS_KEY_SUFFIX_LENGTH = 13
private const val S3_SECRET_KEY_LENGTH = 40
private const val JWT_JTI_BYTES = 8
private const val JWT_SIGNATURE_BYTES = 32
private const val WEAK_PASSWORD_SUFFIX_LENGTH = 4
private const val USERNAME_SUFFIX_BYTES = 4
private const val MAX_USERNAME_LENGTH = 64
private const val SHA256_BYTES = 32

private const val UPPER_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
private const val LOWER_CHARS = "abcdefghijklmnopqrstuvwxyz"
private const val DIGIT_CHARS = "0123456789"
private const val SYMBOL_CHARS = "!@#%_-+="
private const val PASSWORD_POOL = UPPER_CHARS + LOWER_CHARS + DIGIT_CHARS + SYMBOL_CHARS
private const val UPPER_ALNUM_CHARS = UPPER_CHARS + DIGIT_CHARS
private const val URL_SAFE_CHARS = UPPER_CHARS + LOWER_CHARS + DIGIT_CHARS + "-_"

private val secureRandom = SecureRandom()
private val callCounter = AtomicLong(0L)
private val base64UrlEncoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
private val hexFormat: HexFormat = HexFormat.of()

/**
 * Generates clearly synthetic credentials for tests without embedding static secret literals in source.
 *
 * Every generator produces a fresh random value by default, or a deterministic value when [seed] is supplied
 * (useful when a test needs stable round-trip or redaction fixtures across invocations).
 */
object TestCredentials {
    fun token(
        prefix: String = "tok",
        byteLength: Int = DEFAULT_TOKEN_BYTES,
        seed: String? = null,
    ): String {
        require(byteLength > 0) { "byteLength must be > 0" }
        val cleanPrefix = sanitizePrefix(prefix)
        val encoded = base64UrlEncoder.encodeToString(generateBytes("token:$cleanPrefix:$byteLength", byteLength, seed))
        return if (cleanPrefix.isEmpty()) encoded else "${cleanPrefix}_$encoded"
    }

    fun apiKey(
        prefix: String = "miru",
        byteLength: Int = DEFAULT_API_KEY_BYTES,
        seed: String? = null,
    ): String {
        require(byteLength > 0) { "byteLength must be > 0" }
        val cleanPrefix = sanitizePrefix(prefix)
        val encoded = base64UrlEncoder.encodeToString(generateBytes("apiKey:$cleanPrefix:$byteLength", byteLength, seed))
        return if (cleanPrefix.isEmpty()) encoded else "${cleanPrefix}_$encoded"
    }

    fun plexToken(seed: String? = null): String = token(prefix = "plex", byteLength = DEFAULT_TOKEN_BYTES, seed = seed)

    fun jellyfinApiKey(seed: String? = null): String =
        hexFormat.formatHex(generateBytes("jellyfinApiKey", JELLYFIN_KEY_BYTES, seed))

    fun siloApiKey(seed: String? = null): String = apiKey(prefix = "sa", byteLength = DEFAULT_API_KEY_BYTES, seed = seed)

    fun password(
        length: Int = DEFAULT_PASSWORD_LENGTH,
        seed: String? = null,
    ): String {
        require(length >= PasswordPolicy.MIN_LENGTH) {
            "length must be at least ${PasswordPolicy.MIN_LENGTH} to satisfy PasswordPolicy"
        }
        val bytes = generateBytes("password:$length", length + length * 4, seed)
        val chars = CharArray(length)
        chars[0] = pickChar(UPPER_CHARS, bytes[0])
        chars[1] = pickChar(LOWER_CHARS, bytes[1])
        chars[2] = pickChar(DIGIT_CHARS, bytes[2])
        chars[3] = pickChar(SYMBOL_CHARS, bytes[3])
        for (i in 4 until length) {
            chars[i] = pickChar(PASSWORD_POOL, bytes[i])
        }
        for (i in length - 1 downTo 1) {
            val offset = length + i * 4
            val rand =
                ((bytes[offset].toLong() and 0xFF) shl 24) or
                    ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
                    ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
                    (bytes[offset + 3].toLong() and 0xFF)
            val swapIndex = (rand % (i + 1).toLong()).toInt()
            val tmp = chars[i]
            chars[i] = chars[swapIndex]
            chars[swapIndex] = tmp
        }
        return String(chars)
    }

    fun weakPassword(seed: String? = null): String {
        val bytes = generateBytes("weakPassword", WEAK_PASSWORD_SUFFIX_LENGTH, seed)
        val suffix = CharArray(WEAK_PASSWORD_SUFFIX_LENGTH) { i -> pickChar(LOWER_CHARS, bytes[i]) }
        return "weak${String(suffix)}"
    }

    fun username(
        prefix: String = "user",
        seed: String? = null,
    ): String {
        val cleanPrefix =
            prefix
                .trim()
                .lowercase()
                .replace(Regex("[^a-z0-9_]"), "_")
                .trim('_')
                .ifEmpty { "user" }
        val suffix = hexFormat.formatHex(generateBytes("username:$cleanPrefix", USERNAME_SUFFIX_BYTES, seed))
        val maxPrefixLen = (MAX_USERNAME_LENGTH - suffix.length - 1).coerceAtLeast(1)
        return "${cleanPrefix.take(maxPrefixLen)}_$suffix"
    }

    fun encryptionKey(
        length: Int = DEFAULT_KEY_LENGTH,
        seed: String? = null,
    ): String {
        require(length >= CredentialCrypto.MIN_KEY_LENGTH) {
            "length must be at least ${CredentialCrypto.MIN_KEY_LENGTH} to satisfy CredentialCrypto.validateKey"
        }
        return generateStringFromAlphabet("encryptionKey:$length", URL_SAFE_CHARS, length, seed)
    }

    fun sessionSecret(
        length: Int = DEFAULT_KEY_LENGTH,
        seed: String? = null,
    ): String {
        require(length >= MIN_SESSION_SECRET_LENGTH) {
            "length must be at least $MIN_SESSION_SECRET_LENGTH"
        }
        return generateStringFromAlphabet("sessionSecret:$length", URL_SAFE_CHARS, length, seed)
    }

    fun webhookSecret(seed: String? = null): String {
        val encoded = base64UrlEncoder.encodeToString(generateBytes("webhookSecret", WEBHOOK_SECRET_BYTES, seed))
        return "whsec_$encoded"
    }

    fun s3AccessKeyId(seed: String? = null): String =
        S3_ACCESS_KEY_PREFIX + generateStringFromAlphabet("s3AccessKeyId", UPPER_ALNUM_CHARS, S3_ACCESS_KEY_SUFFIX_LENGTH, seed)

    fun s3SecretKey(seed: String? = null): String =
        generateStringFromAlphabet("s3SecretKey", URL_SAFE_CHARS, S3_SECRET_KEY_LENGTH, seed)

    fun jwt(
        subject: String = "test-user",
        issuer: String = "https://issuer.test",
        seed: String? = null,
    ): String {
        val jti = hexFormat.formatHex(generateBytes("jwt:jti:$issuer:$subject", JWT_JTI_BYTES, seed))
        val headerJson = """{"alg":"HS256","typ":"JWT"}"""
        val payloadJson =
            """{"iss":"${escapeJson(issuer)}","sub":"${escapeJson(subject)}","jti":"$jti"}"""
        val headerPart = base64UrlEncoder.encodeToString(headerJson.toByteArray(Charsets.UTF_8))
        val payloadPart = base64UrlEncoder.encodeToString(payloadJson.toByteArray(Charsets.UTF_8))
        val sigPart = base64UrlEncoder.encodeToString(generateBytes("jwt:sig:$issuer:$subject", JWT_SIGNATURE_BYTES, seed))
        return "$headerPart.$payloadPart.$sigPart"
    }
}

private fun sanitizePrefix(prefix: String): String =
    prefix
        .trim()
        .replace(Regex("[^A-Za-z0-9-]"), "")

private fun pickChar(
    alphabet: String,
    byte: Byte,
): Char = alphabet[(byte.toInt() and 0xFF) % alphabet.length]

private fun generateStringFromAlphabet(
    domain: String,
    alphabet: String,
    length: Int,
    seed: String?,
): String {
    val bytes = generateBytes(domain, length, seed)
    return String(CharArray(length) { i -> pickChar(alphabet, bytes[i]) })
}

private fun generateBytes(
    domain: String,
    count: Int,
    seed: String?,
): ByteArray {
    if (seed == null) {
        val randomBytes = ByteArray(count)
        secureRandom.nextBytes(randomBytes)
        // Mix a monotonic sequence counter into a SHA-256 expansion so rapid calls never collide.
        val seq = callCounter.incrementAndGet()
        return expandSha256(domain, randomBytes, seq, count)
    }
    return expandSha256(domain, seed.toByteArray(Charsets.UTF_8), 0L, count)
}

private fun expandSha256(
    domain: String,
    material: ByteArray,
    sequence: Long,
    count: Int,
): ByteArray {
    val out = ByteArray(count)
    val digest = MessageDigest.getInstance("SHA-256")
    var offset = 0
    var block = 0
    while (offset < count) {
        digest.reset()
        digest.update("miru-test-credentials:".toByteArray(Charsets.UTF_8))
        digest.update(domain.toByteArray(Charsets.UTF_8))
        digest.update(':'.code.toByte())
        digest.update(material)
        digest.update(":$sequence:$block".toByteArray(Charsets.UTF_8))
        val hash = digest.digest()
        val toCopy = minOf(SHA256_BYTES, count - offset)
        System.arraycopy(hash, 0, out, offset, toCopy)
        offset += toCopy
        block++
    }
    return out
}

private fun escapeJson(raw: String): String =
    buildString(raw.length) {
        for (ch in raw) {
            when {
                ch == '\\' -> append("\\\\")
                ch == '"' -> append("\\\"")
                ch == '\b' -> append("\\b")
                ch == '\u000C' -> append("\\f")
                ch == '\n' -> append("\\n")
                ch == '\r' -> append("\\r")
                ch == '\t' -> append("\\t")
                ch.code < 0x20 -> {
                    append("\\u")
                    append(ch.code.toString(16).padStart(4, '0'))
                }
                else -> append(ch)
            }
        }
    }
