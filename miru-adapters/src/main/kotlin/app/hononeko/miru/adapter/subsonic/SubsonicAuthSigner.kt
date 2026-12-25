package app.hononeko.miru.adapter.subsonic

import app.hononeko.miru.adapter.ServerCredentials
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Generates Subsonic / OpenSubsonic authentication query parameters:
 * - [ServerCredentials.Token] -> OpenSubsonic `apiKeyAuthentication` (`apiKey`, strictly omitting `u`
 *   to avoid Subsonic error code `43`).
 * - [ServerCredentials.UsernamePassword] -> per-request salted MD5 (`u`, `t = md5(password + salt)`, `s`).
 *   Never emits plaintext `p=`.
 */
class SubsonicAuthSigner(
    private val saltGenerator: () -> String = ::generateRandomSalt,
) {
    fun buildAuthParams(
        credentials: ServerCredentials,
        clientName: String = DEFAULT_CLIENT_NAME,
    ): List<Pair<String, String>> {
        val effectiveClient = clientName.trim().ifEmpty { DEFAULT_CLIENT_NAME }
        return when (credentials) {
            is ServerCredentials.Token ->
                listOf(
                    "apiKey" to credentials.token,
                    "v" to SUBSONIC_API_VERSION,
                    "c" to effectiveClient,
                    "f" to RESPONSE_FORMAT,
                )

            is ServerCredentials.UsernamePassword -> {
                val salt = saltGenerator()
                val token = computeSubsonicSaltedToken(credentials.password, salt)
                listOf(
                    "u" to credentials.username,
                    "t" to token,
                    "s" to salt,
                    "v" to SUBSONIC_API_VERSION,
                    "c" to effectiveClient,
                    "f" to RESPONSE_FORMAT,
                )
            }
        }
    }

    fun buildPreSignedAuthParams(
        username: String,
        subsonicToken: String,
        subsonicSalt: String,
        clientName: String = DEFAULT_CLIENT_NAME,
    ): List<Pair<String, String>> {
        val effectiveClient = clientName.trim().ifEmpty { DEFAULT_CLIENT_NAME }
        return listOf(
            "u" to username,
            "t" to subsonicToken,
            "s" to subsonicSalt,
            "v" to SUBSONIC_API_VERSION,
            "c" to effectiveClient,
            "f" to RESPONSE_FORMAT,
        )
    }

    companion object {
        const val SUBSONIC_API_VERSION = "1.16.1"
        const val DEFAULT_CLIENT_NAME = "miru"
        const val RESPONSE_FORMAT = "json"
        private const val SALT_BYTE_LENGTH = 12
        private val SECURE_RANDOM = SecureRandom()

        fun generateRandomSalt(): String {
            val bytes = ByteArray(SALT_BYTE_LENGTH)
            SECURE_RANDOM.nextBytes(bytes)
            return bytes.toHexLower()
        }

        /**
         * Computes the Subsonic 1.16.1 wire auth token `t = md5(password + salt)` for servers
         * that do not support OpenSubsonic `apiKeyAuthentication`.
         *
         * Strictly `private` so MD5 cannot be reused as a general-purpose digest outside the
         * `UsernamePassword` Subsonic auth path (enforced by `ArchitectureBoundaryTest`).
         */
        private fun computeSubsonicSaltedToken(
            password: String,
            salt: String,
        ): String {
            require(salt.isNotEmpty()) { "Subsonic authentication salt must not be empty" }
            val digest = MessageDigest.getInstance("MD5").digest((password + salt).toByteArray(Charsets.UTF_8))
            return digest.toHexLower()
        }

        fun secretsForRedaction(credentials: ServerCredentials): List<String> =
            listOf(credentials.secretValue()).filter { it.isNotEmpty() }

        private fun ByteArray.toHexLower(): String {
            val sb = StringBuilder(size * 2)
            for (b in this) {
                val value = b.toInt() and 0xFF
                sb.append(HEX_CHARS[value ushr 4])
                sb.append(HEX_CHARS[value and 0x0F])
            }
            return sb.toString()
        }

        private val HEX_CHARS = "0123456789abcdef".toCharArray()
    }
}
