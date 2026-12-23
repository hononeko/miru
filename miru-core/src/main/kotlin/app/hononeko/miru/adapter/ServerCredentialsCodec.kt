package app.hononeko.miru.adapter

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Locale

/**
 * Serializes typed [ServerCredentials] into the plaintext payload stored encrypted inside
 * `media_servers.encrypted_token`.
 *
 * Rolling-update compatibility:
 * - [ServerCredentials.Token] values that do not collide with [ENVELOPE_V1_PREFIX] are encoded as
 *   their raw token string, keeping existing Plex/Jellyfin/Silo rows 100% readable by older pods.
 * - Non-token credentials (such as [ServerCredentials.UsernamePassword]) and tokens starting with
 *   [ENVELOPE_V1_PREFIX] are encoded as a tagged JSON envelope (`miru-cred:v1:{...}`) inside the
 *   existing AES-GCM ciphertext so usernames and future auth fields remain atomic and encrypted at rest.
 */
object ServerCredentialsCodec {
    const val ENVELOPE_V1_PREFIX = "miru-cred:v1:"

    private const val TYPE_TOKEN = "token"
    private const val TYPE_USERNAME_PASSWORD = "username_password"

    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

    @Serializable
    private data class EnvelopeV1(
        val type: String,
        val token: String? = null,
        val username: String? = null,
        val password: String? = null,
    ) {
        override fun toString(): String = "EnvelopeV1(type=$type, secret=***)"
    }

    fun encode(credentials: ServerCredentials): String =
        when (credentials) {
            is ServerCredentials.Token ->
                if (!credentials.token.startsWith(ENVELOPE_V1_PREFIX)) {
                    credentials.token
                } else {
                    ENVELOPE_V1_PREFIX +
                        json.encodeToString(
                            EnvelopeV1(
                                type = TYPE_TOKEN,
                                token = credentials.token,
                            ),
                        )
                }

            is ServerCredentials.UsernamePassword ->
                ENVELOPE_V1_PREFIX +
                    json.encodeToString(
                        EnvelopeV1(
                            type = TYPE_USERNAME_PASSWORD,
                            username = credentials.username,
                            password = credentials.password,
                        ),
                    )
        }

    fun decode(plaintext: String): Either<MiruError.ValidationError, ServerCredentials> {
        if (!plaintext.startsWith(ENVELOPE_V1_PREFIX)) {
            return ServerCredentials.Token(plaintext).right()
        }

        val rawJson = plaintext.removePrefix(ENVELOPE_V1_PREFIX)
        val envelope =
            Either
                .catch { json.decodeFromString<EnvelopeV1>(rawJson) }
                .fold(
                    ifLeft = {
                        return MiruError.ValidationError("Stored server credentials envelope is malformed").left()
                    },
                    ifRight = { it },
                )

        return when (val normalizedType = envelope.type.trim().lowercase(Locale.ROOT)) {
            TYPE_TOKEN -> {
                val token = envelope.token
                if (token.isNullOrEmpty()) {
                    MiruError.ValidationError("Stored TOKEN credentials are missing token").left()
                } else {
                    ServerCredentials.Token(token).right()
                }
            }

            TYPE_USERNAME_PASSWORD -> {
                val username = envelope.username?.trim()?.takeIf { it.isNotEmpty() }
                val password = envelope.password
                when {
                    username == null ->
                        MiruError.ValidationError("Stored USERNAME_PASSWORD credentials are missing username").left()
                    password.isNullOrEmpty() ->
                        MiruError.ValidationError("Stored USERNAME_PASSWORD credentials are missing password").left()
                    else ->
                        ServerCredentials.UsernamePassword(username = username, password = password).right()
                }
            }

            else ->
                MiruError
                    .ValidationError("Stored server credentials use unsupported auth type '$normalizedType'")
                    .left()
        }
    }
}
