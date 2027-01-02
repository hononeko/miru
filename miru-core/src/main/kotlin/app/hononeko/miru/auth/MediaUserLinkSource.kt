package app.hononeko.miru.auth

import kotlinx.serialization.Serializable

/**
 * Provenance of a link between a Miru auth account and a media-server user profile.
 *
 * - [AUTO_EMAIL]: maintained automatically by verified-email matching for SSO accounts in `AUTO` mode.
 * - [SELF_VERIFIED]: added by the account owner after proving control via a passwordless verification flow;
 *   preserved across automatic email relinks without switching the account to `MANUAL`.
 * - [ADMIN_MANUAL]: assigned explicitly by a Miru administrator.
 */
@Serializable
enum class MediaUserLinkSource {
    AUTO_EMAIL,
    SELF_VERIFIED,
    ADMIN_MANUAL,
    ;

    companion object {
        fun fromStored(raw: String): MediaUserLinkSource =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: ADMIN_MANUAL
    }
}
