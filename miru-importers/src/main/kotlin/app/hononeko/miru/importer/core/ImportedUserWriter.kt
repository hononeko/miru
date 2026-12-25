package app.hononeko.miru.importer.core

import app.hononeko.miru.auth.PasswordPolicy
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import arrow.core.raise.either

/**
 * Canonical source-neutral user attributes supplied by an importer adapter when reconciling or
 * creating a Miru media user row.
 */
data class ImportedUserProfile(
    val externalUserId: String,
    val username: String,
    /** Source-admin-chosen friendly/identity name (e.g. Tautulli `friendly_name`, Tracearr `identity_name`). */
    val friendlyName: String? = null,
    val email: String? = null,
    val thumbUrl: String? = null,
    val isAdmin: Boolean = false,
    val lastSeenAtMs: Long? = null,
)

/**
 * Outbound adapter encapsulating Miru's non-destructive media user upsert and friendly-name / alias
 * import rules across all historical importers.
 *
 * Existing server-synced fields (`username`, `displayName`, `email`, `thumbUrl`, `isAdmin`,
 * `deactivatedAtMs`) are preserved; imported data only fills missing values and advances
 * `lastSeenAtMs`. Source-chosen names (`friendly_name` / `identity_name`) go onto the linked Miru
 * account's `displayName` if unset, else onto the media user's `alias` if unset, never overwriting
 * an existing name or duplicating `username`/`displayName`.
 */
class ImportedUserWriter(
    private val userRepository: UserRepository,
    private val authAccountRepository: AuthAccountRepository? = null,
    private val idGenerator: () -> String,
    private val onAccountProfileChanged: (accountId: String) -> Unit = {},
) {
    suspend fun upsertNonDestructive(
        serverId: String,
        profile: ImportedUserProfile,
        nowMs: Long,
        existingHint: UserRecord? = null,
    ): Either<MiruError, UserRecord> =
        either {
            val existing = existingHint ?: userRepository.findByExternalId(serverId, profile.externalUserId).bind()
            val effectiveLastSeen = listOfNotNull(existing?.lastSeenAtMs, profile.lastSeenAtMs).maxOrNull()
            val saved =
                userRepository
                    .upsert(
                        UserRecord(
                            id = existing?.id ?: idGenerator(),
                            serverId = serverId,
                            externalUserId = profile.externalUserId,
                            username = existing?.username ?: profile.username,
                            displayName = existing?.displayName,
                            email = existing?.email ?: profile.email,
                            thumbUrl = existing?.thumbUrl ?: profile.thumbUrl,
                            isAdmin = existing?.isAdmin ?: profile.isAdmin,
                            lastSeenAtMs = effectiveLastSeen,
                            createdAtMs = existing?.createdAtMs ?: nowMs,
                            updatedAtMs = nowMs,
                            deactivatedAtMs = existing?.deactivatedAtMs,
                        ),
                    ).bind()
            importFriendlyName(saved = saved, profile = profile, nowMs = nowMs).bind()
            saved
        }

    private suspend fun importFriendlyName(
        saved: UserRecord,
        profile: ImportedUserProfile,
        nowMs: Long,
    ): Either<MiruError, Unit> =
        either {
            val name =
                profile.friendlyName
                    ?.filterNot { it.isISOControl() }
                    ?.trim()
                    ?.take(PasswordPolicy.MAX_DISPLAY_NAME_LENGTH)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: return@either
            val repeatsAnotherName =
                name == profile.username.trim() ||
                    name == saved.username.trim() ||
                    name == saved.displayName?.trim()
            if (repeatsAnotherName) return@either

            val accounts = authAccountRepository
            val accountId = accounts?.findAccountIdByMediaUserId(saved.id)?.bind()
            if (accounts != null && accountId != null) {
                if (accounts.setDisplayNameIfUnset(accountId, name, updatedAtMs = nowMs).bind()) {
                    onAccountProfileChanged(accountId)
                }
            } else if (saved.alias == null) {
                userRepository.setAliasIfUnset(saved.id, name, updatedAtMs = nowMs).map {}.bind()
            }
        }
}
