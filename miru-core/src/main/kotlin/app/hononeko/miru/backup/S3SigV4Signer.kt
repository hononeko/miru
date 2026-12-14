package app.hononeko.miru.backup

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private const val ALGORITHM = "AWS4-HMAC-SHA256"
private const val SERVICE_S3 = "s3"
private const val TERMINATOR = "aws4_request"
private const val HMAC_SHA256 = "HmacSHA256"

private val AMZ_DATE_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
private val DATE_STAMP_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC)

data class S3SignedHeaders(
    val authorization: String,
    val amzDate: String,
    val contentSha256: String,
    val canonicalRequest: String,
    val stringToSign: String,
)

/**
 * Zero-dependency pure-Kotlin AWS Signature Version 4 request signer for S3-compatible APIs.
 */
object S3SigV4Signer {
    const val EMPTY_PAYLOAD_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    const val UNSIGNED_PAYLOAD = "UNSIGNED-PAYLOAD"

    @Suppress("LongParameterList")
    fun sign(
        method: String,
        canonicalPath: String,
        queryParams: List<Pair<String, String>> = emptyList(),
        headers: Map<String, String>,
        payloadSha256: String = EMPTY_PAYLOAD_SHA256,
        accessKeyId: String,
        secretAccessKey: String,
        region: String,
        timestamp: Instant = Instant.now(),
        service: String = SERVICE_S3,
    ): S3SignedHeaders {
        val amzDate = AMZ_DATE_FORMAT.format(timestamp)
        val dateStamp = DATE_STAMP_FORMAT.format(timestamp)

        val normalizedHeaders = linkedMapOf<String, String>()
        for ((k, v) in headers) {
            val key = k.trim().lowercase(Locale.US)
            if (key.isEmpty()) continue
            normalizedHeaders[key] = normalizeHeaderValue(v)
        }
        normalizedHeaders["x-amz-date"] = amzDate
        normalizedHeaders["x-amz-content-sha256"] = payloadSha256

        val sortedHeaders = normalizedHeaders.entries.sortedBy { it.key }
        val canonicalHeaders =
            buildString {
                for ((k, v) in sortedHeaders) {
                    append(k).append(':').append(v).append('\n')
                }
            }
        val signedHeaders = sortedHeaders.joinToString(";") { it.key }
        val canonicalUri = encodeCanonicalPath(canonicalPath)
        val canonicalQuery = encodeCanonicalQuery(queryParams)

        val canonicalRequest =
            buildString {
                append(method.uppercase(Locale.US)).append('\n')
                append(canonicalUri).append('\n')
                append(canonicalQuery).append('\n')
                append(canonicalHeaders).append('\n')
                append(signedHeaders).append('\n')
                append(payloadSha256)
            }

        val credentialScope = "$dateStamp/$region/$service/$TERMINATOR"
        val canonicalRequestHash = sha256Hex(canonicalRequest.toByteArray(StandardCharsets.UTF_8))
        val stringToSign = listOf(ALGORITHM, amzDate, credentialScope, canonicalRequestHash).joinToString("\n")

        val signingKey = deriveSigningKey(secretAccessKey, dateStamp, region, service)
        val signature = hmacSha256(signingKey, stringToSign.toByteArray(StandardCharsets.UTF_8)).toLowerHex()
        val authorization =
            "$ALGORITHM Credential=$accessKeyId/$credentialScope, SignedHeaders=$signedHeaders, Signature=$signature"

        return S3SignedHeaders(
            authorization = authorization,
            amzDate = amzDate,
            contentSha256 = payloadSha256,
            canonicalRequest = canonicalRequest,
            stringToSign = stringToSign,
        )
    }

    fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toLowerHex()

    fun encodeCanonicalPath(rawPath: String): String {
        val path = if (rawPath.isEmpty()) "/" else if (rawPath.startsWith('/')) rawPath else "/$rawPath"
        return uriEncode(path, encodeSlash = false)
    }

    fun encodeCanonicalQuery(params: List<Pair<String, String>>): String {
        if (params.isEmpty()) return ""
        return params
            .map { (k, v) -> uriEncode(k, encodeSlash = true) to uriEncode(v, encodeSlash = true) }
            .sortedWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
            .joinToString("&") { (k, v) -> "$k=$v" }
    }

    fun uriEncode(
        input: String,
        encodeSlash: Boolean = true,
    ): String {
        val bytes = input.toByteArray(StandardCharsets.UTF_8)
        return buildString(bytes.size) {
            for (b in bytes) {
                val c = b.toInt() and 0xFF
                val isUnreserved =
                    (c in 'A'.code..'Z'.code) ||
                        (c in 'a'.code..'z'.code) ||
                        (c in '0'.code..'9'.code) ||
                        c == '_'.code ||
                        c == '-'.code ||
                        c == '~'.code ||
                        c == '.'.code
                if (isUnreserved || (!encodeSlash && c == '/'.code)) {
                    append(c.toChar())
                } else {
                    append('%')
                    append(HEX_UPPER[c ushr 4])
                    append(HEX_UPPER[c and 0x0F])
                }
            }
        }
    }

    private fun deriveSigningKey(
        secretAccessKey: String,
        dateStamp: String,
        region: String,
        service: String,
    ): ByteArray {
        val kSecret = ("AWS4$secretAccessKey").toByteArray(StandardCharsets.UTF_8)
        val kDate = hmacSha256(kSecret, dateStamp.toByteArray(StandardCharsets.UTF_8))
        val kRegion = hmacSha256(kDate, region.toByteArray(StandardCharsets.UTF_8))
        val kService = hmacSha256(kRegion, service.toByteArray(StandardCharsets.UTF_8))
        return hmacSha256(kService, TERMINATOR.toByteArray(StandardCharsets.UTF_8))
    }

    private fun hmacSha256(
        key: ByteArray,
        data: ByteArray,
    ): ByteArray {
        val mac = Mac.getInstance(HMAC_SHA256)
        mac.init(SecretKeySpec(key, HMAC_SHA256))
        return mac.doFinal(data)
    }

    private fun normalizeHeaderValue(raw: String): String =
        raw.trim().replace(Regex("\\s+"), " ")

    private val HEX_UPPER = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'A', 'B', 'C', 'D', 'E', 'F')
    private val HEX_LOWER = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f')

    private fun ByteArray.toLowerHex(): String =
        buildString(size * 2) {
            for (b in this@toLowerHex) {
                val v = b.toInt() and 0xFF
                append(HEX_LOWER[v ushr 4])
                append(HEX_LOWER[v and 0x0F])
            }
        }
}
