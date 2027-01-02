package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ApiKeyAuthContext
import app.hononeko.miru.persistence.model.ApiKeyRecord
import app.hononeko.miru.persistence.model.AuthAccountAvatarRecord
import app.hononeko.miru.persistence.model.AuthAccountProfileRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.AuthSessionRecord
import app.hononeko.miru.persistence.model.AvatarMutation
import app.hononeko.miru.persistence.model.DisplayNameMutation
import app.hononeko.miru.persistence.model.MediaUserLinkRecord
import app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome
import app.hononeko.miru.persistence.model.SessionAuthContext
import app.hononeko.miru.persistence.model.UserPreferencesRecord
import arrow.core.Either

/** Read-only CQRS port for Miru auth accounts, profiles, counts, and media-user account links. */
interface AuthAccountReadRepository {
    suspend fun findById(id: String): Either<MiruError.PersistenceError, AuthAccountRecord?>

    suspend fun findAvatarById(id: String): Either<MiruError.PersistenceError, AuthAccountAvatarRecord?>

    suspend fun findProfilesByIds(
        ids: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, AuthAccountProfileRecord>>

    suspend fun findAllAccountProfiles(): Either<MiruError.PersistenceError, Map<String, AuthAccountProfileRecord>>

    suspend fun findByNormalizedUsername(usernameNormalized: String): Either<MiruError.PersistenceError, AuthAccountRecord?>

    suspend fun findByProviderAndSubject(
        authProvider: String,
        externalSubject: String,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?>

    suspend fun findAll(): Either<MiruError.PersistenceError, List<AuthAccountRecord>>

    suspend fun count(): Either<MiruError.PersistenceError, Long>

    /** Counts accounts that can sign in (`auth_provider NOT IN ('UNCLAIMED', 'NONE')`). */
    suspend fun countLoginAccounts(): Either<MiruError.PersistenceError, Long>

    suspend fun countAdmins(): Either<MiruError.PersistenceError, Long>

    suspend fun countActiveAdmins(): Either<MiruError.PersistenceError, Long>

    /**
     * Resolves the primary active login `ADMIN` (`LOCAL` or `OIDC`), preferring [preferredNormalizedUsername]
     * when set and matching, otherwise the earliest by `created_at_ms ASC, id ASC`.
     */
    suspend fun findPrimaryActiveLoginAdmin(
        preferredNormalizedUsername: String? = null,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?>

    suspend fun findLinkedMediaUserIds(accountId: String): Either<MiruError.PersistenceError, Set<String>>

    /** Returns all media-user link rows (including provenance and server ID) owned by [accountId]. */
    suspend fun findLinkedMediaUserLinks(accountId: String): Either<MiruError.PersistenceError, List<MediaUserLinkRecord>>

    /** Returns a map of `media_user_id -> account_id` across all linked media users. */
    suspend fun findAllMediaUserLinks(): Either<MiruError.PersistenceError, Map<String, String>>

    /** Returns all media-user link rows (including provenance and server ID) across all accounts. */
    suspend fun findAllMediaUserLinkRecords(): Either<MiruError.PersistenceError, List<MediaUserLinkRecord>>

    /** Returns the owning Miru `account_id` for [mediaUserId], or `null` if unlinked. */
    suspend fun findAccountIdByMediaUserId(mediaUserId: String): Either<MiruError.PersistenceError, String?>

    /** Returns `media_user_id -> account_id` for every linked ID in [mediaUserIds]. */
    suspend fun findAccountIdsByMediaUserIds(
        mediaUserIds: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, String>>
}

/** Write-only CQRS port for Miru auth account lifecycle, profile updates, and media-user link mutations. */
interface AuthAccountWriteRepository {
    suspend fun insert(account: AuthAccountRecord): Either<MiruError.PersistenceError, AuthAccountRecord>

    /** Race-safe insert-if-absent (`INSERT OR IGNORE` / `ON CONFLICT DO NOTHING`); returns true if inserted. */
    suspend fun insertIfAbsent(account: AuthAccountRecord): Either<MiruError.PersistenceError, Boolean>

    /**
     * Stores what an SSO sign-in says about the account. [role] is stored only while the account is in AUTO
     * role mode, checked in the same transaction, so the role an admin set is kept.
     */
    suspend fun updateOidcProfile(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        emailVerified: Boolean?,
        role: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?>

    /**
     * Atomically promotes an `UNCLAIMED` profile in-place to a `LOCAL` login account, preserving its ID,
     * display name, avatar, and linked media users. Returns `null` if the row does not exist or is no
     * longer `UNCLAIMED`.
     */
    suspend fun activateUnclaimedAccount(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        passwordHash: String,
        role: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?>

    /**
     * Atomically promotes a `NONE` system admin row in-place to a `LOCAL` admin account, preserving its ID,
     * display name, avatar, preferences, API keys, linked media users, and snapshots. Returns `null` if the
     * row does not exist or is no longer `NONE`.
     */
    suspend fun promoteNoAuthToLocal(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        passwordHash: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?>

    /**
     * Atomically promotes a `NONE` system admin row in-place to an `OIDC` admin account, preserving its ID,
     * display name, avatar, preferences, API keys, linked media users, and snapshots. Returns `null` if the
     * row does not exist or is no longer `NONE`.
     */
    suspend fun promoteNoAuthToOidc(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        emailVerified: Boolean?,
        externalSubject: String,
        mediaUserLinkMode: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?>

    suspend fun updatePasswordHash(
        id: String,
        passwordHash: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?>

    suspend fun updateAccount(
        id: String,
        role: String,
        disabled: Boolean,
        passwordHash: String? = null,
        roleMode: String? = null,
        updatedAtMs: Long,
        selfLinkLocked: Boolean? = null,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?>

    suspend fun delete(id: String): Either<MiruError.PersistenceError, Boolean>

    /**
     * Replaces the account's linked media users. When [linkMode] is given, the account's
     * media user link mode is set to it in the same transaction.
     *
     * A person has one name. Once linked, it is the account's: an account without a name takes the alias of the
     * first linked media user that has one, and the linked media users' aliases are cleared.
     */
    suspend fun replaceLinkedMediaUserIds(
        accountId: String,
        mediaUserIds: Set<String>,
        createdAtMs: Long,
        linkMode: String? = null,
    ): Either<MiruError.PersistenceError, Unit>

    /**
     * Replaces the `AUTO_EMAIL` links of an account that is still in AUTO link mode, checking the mode and
     * writing the links in one transaction while preserving any existing non-`AUTO_EMAIL` (`SELF_VERIFIED`
     * and `ADMIN_MANUAL`) links and skipping incoming candidates on servers that already have a preserved link.
     * Returns whether the effective link set changed; returns false without changes when no longer AUTO.
     * Aliases of newly auto-linked media users move to the account as in [replaceLinkedMediaUserIds].
     */
    suspend fun replaceLinkedMediaUserIdsIfAuto(
        accountId: String,
        mediaUserIds: Set<String>,
        createdAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean>

    /**
     * Atomically attaches a `SELF_VERIFIED` link for [accountId] to [mediaUserId] on [serverId], locking the
     * account row first to match [replaceLinkedMediaUserIds] / [replaceLinkedMediaUserIdsIfAuto] lock ordering.
     * Verifies the account exists, is active, and is not `self_link_locked`, that [mediaUserId] is unowned,
     * and that [accountId] has no existing link on [serverId]. Does not mutate user aliases.
     */
    suspend fun addSelfVerifiedMediaUserLink(
        accountId: String,
        mediaUserId: String,
        serverId: String,
        createdAtMs: Long,
    ): Either<MiruError.PersistenceError, SelfVerifiedLinkOutcome>

    suspend fun updateMediaUserLinkMode(
        id: String,
        linkMode: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?>

    suspend fun updateProfile(
        id: String,
        displayName: DisplayNameMutation = DisplayNameMutation.Keep,
        avatar: AvatarMutation = AvatarMutation.Keep,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?>

    /** Gives the account [displayName] only when it has no name yet, so a name someone chose stays. Returns whether it did. */
    suspend fun setDisplayNameIfUnset(
        id: String,
        displayName: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean>
}

interface AuthAccountRepository :
    AuthAccountReadRepository,
    AuthAccountWriteRepository

interface AuthSessionRepository {
    suspend fun insert(session: AuthSessionRecord): Either<MiruError.PersistenceError, AuthSessionRecord>

    suspend fun findByTokenHash(tokenHash: String): Either<MiruError.PersistenceError, AuthSessionRecord?>

    suspend fun findSessionAuthContextByTokenHash(tokenHash: String): Either<MiruError.PersistenceError, SessionAuthContext?>

    suspend fun touchLastSeen(
        id: String,
        lastSeenAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean>

    suspend fun deleteByTokenHash(tokenHash: String): Either<MiruError.PersistenceError, Boolean>

    suspend fun deleteByAccountId(accountId: String): Either<MiruError.PersistenceError, Int>

    suspend fun deleteExpired(nowMs: Long): Either<MiruError.PersistenceError, Int>
}

interface ApiKeyRepository {
    suspend fun insert(apiKey: ApiKeyRecord): Either<MiruError.PersistenceError, ApiKeyRecord>

    suspend fun findByKeyHash(keyHash: String): Either<MiruError.PersistenceError, ApiKeyRecord?>

    suspend fun findApiKeyAuthContextByKeyHash(keyHash: String): Either<MiruError.PersistenceError, ApiKeyAuthContext?>

    suspend fun findById(id: String): Either<MiruError.PersistenceError, ApiKeyRecord?>

    suspend fun findAll(accountId: String? = null): Either<MiruError.PersistenceError, List<ApiKeyRecord>>

    suspend fun updateLastUsed(
        id: String,
        lastUsedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean>

    suspend fun revoke(
        id: String,
        revokedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean>

    suspend fun delete(id: String): Either<MiruError.PersistenceError, Boolean>
}

interface UserPreferencesRepository {
    suspend fun findByAccountId(accountId: String): Either<MiruError.PersistenceError, UserPreferencesRecord?>

    suspend fun upsert(preferences: UserPreferencesRecord): Either<MiruError.PersistenceError, UserPreferencesRecord>
}
