package app.hononeko.miru.adapter

import kotlinx.serialization.Serializable

/** Source of active upstream credentials for a media server. */
@Serializable
enum class CredentialSource {
    ENV_OVERRIDE,
    STORED_ENCRYPTED,
    NOT_CONFIGURED,
}
