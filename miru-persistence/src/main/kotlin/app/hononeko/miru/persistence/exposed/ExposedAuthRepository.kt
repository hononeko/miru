package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.auth.AuthCacheInvalidationMessage
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.ApiKeyAuthContext
import app.hononeko.miru.persistence.model.ApiKeyRecord
import app.hononeko.miru.persistence.model.AuthAccountAvatarRecord
import app.hononeko.miru.persistence.model.AuthAccountProfileRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.AuthSessionRecord
import app.hononeko.miru.persistence.model.AvatarMutation
import app.hononeko.miru.persistence.model.DisplayNameMutation
import app.hononeko.miru.persistence.model.PROVIDER_NONE
import app.hononeko.miru.persistence.model.PROVIDER_UNCLAIMED
import app.hononeko.miru.persistence.model.SessionAuthContext
import app.hononeko.miru.persistence.model.UserPreferencesRecord
import app.hononeko.miru.persistence.table.ApiKeysTable
import app.hononeko.miru.persistence.table.AuthAccountMediaUsersTable
import app.hononeko.miru.persistence.table.AuthAccountsTable
import app.hononeko.miru.persistence.table.AuthSessionsTable
import app.hononeko.miru.persistence.table.UserPreferencesTable
import app.hononeko.miru.persistence.table.UsersTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.longParam
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import app.hononeko.miru.persistence.repository.ApiKeyRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.AuthSessionRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository

/** Stored value of `auth_accounts.media_user_link_mode` for accounts linked by email (MediaUserLinkMode.AUTO). */
private const val AUTO_LINK_MODE = "AUTO"

/** Stored value of `auth_accounts.role_mode` for accounts whose role an SSO sign-in sets from their groups. */
private const val AUTO_ROLE_MODE = "AUTO"

/** Non-login `auth_provider` values excluded from login-account and admin-count queries. */
private val NON_LOGIN_PROVIDERS = listOf(PROVIDER_UNCLAIMED, PROVIDER_NONE)

@Suppress("TooManyFunctions")
class ExposedAuthAccountRepository(
    private val database: Database,
    private val readDatabase: Database = database,
    private val authInvalidationChannel: String? = null,
) : AuthAccountRepository {
    constructor(
        handle: DatabaseHandle,
        authInvalidationChannel: String? = null,
    ) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
        authInvalidationChannel = authInvalidationChannel,
    )

    private fun org.jetbrains.exposed.v1.jdbc.JdbcTransaction.emitAuthInvalidation(
        message: AuthCacheInvalidationMessage,
    ) {
        if (authInvalidationChannel != null) {
            SqlDialectOps.forTransaction(this).notifyAuthInvalidation(this, authInvalidationChannel, message)
        }
    }

    override suspend fun insert(account: AuthAccountRecord): Either<MiruError.PersistenceError, AuthAccountRecord> =
        database.exposedQuery("auth_account_insert") {
            AuthAccountsTable.insert {
                it[id] = account.id
                it[username] = account.username
                it[usernameNormalized] = account.usernameNormalized
                it[email] = account.email
                it[passwordHash] = account.passwordHash
                it[role] = account.role
                it[disabled] = account.disabled
                it[authProvider] = account.authProvider
                it[externalSubject] = account.externalSubject
                it[mediaUserLinkMode] = account.mediaUserLinkMode
                it[roleMode] = account.roleMode
                it[emailVerified] = account.emailVerified
                it[displayName] = account.displayName
                it[avatarBytes] = account.avatarBytes
                it[avatarContentType] = account.avatarContentType
                it[avatarSourceServerId] = account.avatarSourceServerId
                it[avatarUpdatedAtMs] = account.avatarUpdatedAtMs
                it[createdAtMs] = account.createdAtMs
                it[updatedAtMs] = account.updatedAtMs
            }
            emitAuthInvalidation(AuthCacheInvalidationMessage.AccountChanged(account.id))
            account
        }

    override suspend fun insertIfAbsent(account: AuthAccountRecord): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("auth_account_insert_if_absent") {
            val inserted =
                AuthAccountsTable
                    .insertIgnore {
                        it[id] = account.id
                        it[username] = account.username
                        it[usernameNormalized] = account.usernameNormalized
                        it[email] = account.email
                        it[passwordHash] = account.passwordHash
                        it[role] = account.role
                        it[disabled] = account.disabled
                        it[authProvider] = account.authProvider
                        it[externalSubject] = account.externalSubject
                        it[mediaUserLinkMode] = account.mediaUserLinkMode
                        it[roleMode] = account.roleMode
                        it[emailVerified] = account.emailVerified
                        it[displayName] = account.displayName
                        it[avatarBytes] = account.avatarBytes
                        it[avatarContentType] = account.avatarContentType
                        it[avatarSourceServerId] = account.avatarSourceServerId
                        it[avatarUpdatedAtMs] = account.avatarUpdatedAtMs
                        it[createdAtMs] = account.createdAtMs
                        it[updatedAtMs] = account.updatedAtMs
                    }.insertedCount > 0
            if (inserted) {
                emitAuthInvalidation(AuthCacheInvalidationMessage.AccountChanged(account.id))
            }
            inserted
        }

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        readDatabase.exposedReadQuery("auth_account_find_by_id") {
            AuthAccountsTable
                .select(lightweightAccountColumns)
                .where { AuthAccountsTable.id eq id }
                .singleOrNull()
                ?.toAuthAccountRecord()
        }

    override suspend fun findAvatarById(id: String): Either<MiruError.PersistenceError, AuthAccountAvatarRecord?> =
        readDatabase.exposedReadQuery("auth_account_find_avatar_by_id") {
            val row =
                AuthAccountsTable
                    .select(
                        AuthAccountsTable.id,
                        AuthAccountsTable.avatarBytes,
                        AuthAccountsTable.avatarContentType,
                        AuthAccountsTable.avatarSourceServerId,
                        AuthAccountsTable.avatarUpdatedAtMs,
                    ).where { AuthAccountsTable.id eq id }
                    .singleOrNull()
                    ?: return@exposedReadQuery null
            val bytes = row[AuthAccountsTable.avatarBytes] ?: return@exposedReadQuery null
            val contentType = row[AuthAccountsTable.avatarContentType] ?: return@exposedReadQuery null
            val updatedAtMs = row[AuthAccountsTable.avatarUpdatedAtMs] ?: return@exposedReadQuery null
            AuthAccountAvatarRecord(
                accountId = row[AuthAccountsTable.id],
                bytes = bytes,
                contentType = contentType,
                sourceServerId = row[AuthAccountsTable.avatarSourceServerId],
                updatedAtMs = updatedAtMs,
            )
        }

    override suspend fun findProfilesByIds(
        ids: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, AuthAccountProfileRecord>> {
        val uniqueIds = ids.distinct()
        if (uniqueIds.isEmpty()) return Either.Right(emptyMap())
        return readDatabase.exposedReadQuery("auth_account_find_profiles_by_ids") {
            AuthAccountsTable
                .select(accountProfileColumns)
                .where { AuthAccountsTable.id inList uniqueIds }
                .associate { row ->
                    val profile = row.toAuthAccountProfileRecord()
                    profile.id to profile
                }
        }
    }

    override suspend fun findAllAccountProfiles(): Either<MiruError.PersistenceError, Map<String, AuthAccountProfileRecord>> =
        readDatabase.exposedReadQuery("auth_account_find_all_profiles") {
            AuthAccountsTable
                .select(accountProfileColumns)
                .associate { row ->
                    val profile = row.toAuthAccountProfileRecord()
                    profile.id to profile
                }
        }

    override suspend fun findByNormalizedUsername(
        usernameNormalized: String,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        readDatabase.exposedReadQuery("auth_account_find_by_username") {
            AuthAccountsTable
                .select(lightweightAccountColumns)
                .where { AuthAccountsTable.usernameNormalized eq usernameNormalized }
                .singleOrNull()
                ?.toAuthAccountRecord()
        }

    override suspend fun findByProviderAndSubject(
        authProvider: String,
        externalSubject: String,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        readDatabase.exposedReadQuery("auth_account_find_by_provider_subject") {
            AuthAccountsTable
                .select(lightweightAccountColumns)
                .where {
                    (AuthAccountsTable.authProvider eq authProvider) and
                        (AuthAccountsTable.externalSubject eq externalSubject)
                }.singleOrNull()
                ?.toAuthAccountRecord()
        }

    override suspend fun updateOidcProfile(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        emailVerified: Boolean?,
        role: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        database.exposedQuery("auth_account_update_oidc_profile") {
            val updated =
                AuthAccountsTable.update({ AuthAccountsTable.id eq id }) {
                    it[AuthAccountsTable.username] = username
                    it[AuthAccountsTable.usernameNormalized] = usernameNormalized
                    it[AuthAccountsTable.email] = email
                    it[AuthAccountsTable.emailVerified] = emailVerified
                    it[AuthAccountsTable.updatedAtMs] = updatedAtMs
                }
            if (updated <= 0) {
                null
            } else {
                // The update above holds the account row, so this sees a role an admin set meanwhile.
                AuthAccountsTable.update({
                    (AuthAccountsTable.id eq id) and (AuthAccountsTable.roleMode eq AUTO_ROLE_MODE)
                }) {
                    it[AuthAccountsTable.role] = role
                }
                emitAuthInvalidation(AuthCacheInvalidationMessage.AccountChanged(id))
                findAccountByIdInTx(id)
            }
        }

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<AuthAccountRecord>> =
        readDatabase.exposedReadQuery("auth_account_find_all") {
            AuthAccountsTable
                .select(lightweightAccountColumns)
                .orderBy(AuthAccountsTable.createdAtMs to SortOrder.ASC, AuthAccountsTable.id to SortOrder.ASC)
                .map { it.toAuthAccountRecord() }
        }

    override suspend fun count(): Either<MiruError.PersistenceError, Long> =
        readDatabase.exposedReadQuery("auth_account_count") {
            AuthAccountsTable.selectAll().count()
        }

    override suspend fun countLoginAccounts(): Either<MiruError.PersistenceError, Long> =
        readDatabase.exposedReadQuery("auth_account_count_login_accounts") {
            AuthAccountsTable
                .selectAll()
                .where { AuthAccountsTable.authProvider notInList NON_LOGIN_PROVIDERS }
                .count()
        }

    override suspend fun countAdmins(): Either<MiruError.PersistenceError, Long> =
        readDatabase.exposedReadQuery("auth_account_count_admins") {
            AuthAccountsTable
                .selectAll()
                .where { (AuthAccountsTable.role eq "ADMIN") and (AuthAccountsTable.authProvider notInList NON_LOGIN_PROVIDERS) }
                .count()
        }

    override suspend fun countActiveAdmins(): Either<MiruError.PersistenceError, Long> =
        readDatabase.exposedReadQuery("auth_account_count_active_admins") {
            AuthAccountsTable
                .selectAll()
                .where {
                    (AuthAccountsTable.role eq "ADMIN") and
                        (AuthAccountsTable.disabled eq false) and
                        (AuthAccountsTable.authProvider notInList NON_LOGIN_PROVIDERS)
                }.count()
        }

    override suspend fun findPrimaryActiveLoginAdmin(
        preferredNormalizedUsername: String?,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        readDatabase.exposedReadQuery("auth_account_find_primary_active_login_admin") {
            val normalizedPreferred = preferredNormalizedUsername?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (normalizedPreferred != null) {
                val preferred =
                    AuthAccountsTable
                        .select(lightweightAccountColumns)
                        .where {
                            (AuthAccountsTable.usernameNormalized eq normalizedPreferred) and
                                (AuthAccountsTable.role eq "ADMIN") and
                                (AuthAccountsTable.disabled eq false) and
                                (AuthAccountsTable.authProvider notInList NON_LOGIN_PROVIDERS)
                        }.singleOrNull()
                        ?.toAuthAccountRecord()
                if (preferred != null) {
                    return@exposedReadQuery preferred
                }
            }
            AuthAccountsTable
                .select(lightweightAccountColumns)
                .where {
                    (AuthAccountsTable.role eq "ADMIN") and
                        (AuthAccountsTable.disabled eq false) and
                        (AuthAccountsTable.authProvider notInList NON_LOGIN_PROVIDERS)
                }.orderBy(AuthAccountsTable.createdAtMs to SortOrder.ASC, AuthAccountsTable.id to SortOrder.ASC)
                .limit(1)
                .singleOrNull()
                ?.toAuthAccountRecord()
        }

    override suspend fun activateUnclaimedAccount(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        passwordHash: String,
        role: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        database.exposedQuery("auth_account_activate_unclaimed") {
            val updated =
                AuthAccountsTable.update({
                    (AuthAccountsTable.id eq id) and (AuthAccountsTable.authProvider eq PROVIDER_UNCLAIMED)
                }) {
                    it[AuthAccountsTable.username] = username
                    it[AuthAccountsTable.usernameNormalized] = usernameNormalized
                    it[AuthAccountsTable.email] = email
                    it[AuthAccountsTable.passwordHash] = passwordHash
                    it[AuthAccountsTable.role] = role
                    it[AuthAccountsTable.disabled] = false
                    it[AuthAccountsTable.authProvider] = "LOCAL"
                    it[AuthAccountsTable.updatedAtMs] = updatedAtMs
                }
            if (updated <= 0) {
                null
            } else {
                emitAuthInvalidation(AuthCacheInvalidationMessage.AccountChanged(id))
                findAccountByIdInTx(id)
            }
        }

    override suspend fun promoteNoAuthToLocal(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        passwordHash: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        database.exposedQuery("auth_account_promote_noauth_to_local") {
            val updated =
                AuthAccountsTable.update({
                    (AuthAccountsTable.id eq id) and (AuthAccountsTable.authProvider eq PROVIDER_NONE)
                }) {
                    it[AuthAccountsTable.username] = username
                    it[AuthAccountsTable.usernameNormalized] = usernameNormalized
                    it[AuthAccountsTable.email] = email
                    it[AuthAccountsTable.passwordHash] = passwordHash
                    it[AuthAccountsTable.role] = "ADMIN"
                    it[AuthAccountsTable.disabled] = false
                    it[AuthAccountsTable.authProvider] = "LOCAL"
                    it[AuthAccountsTable.roleMode] = "MANUAL"
                    it[AuthAccountsTable.updatedAtMs] = updatedAtMs
                }
            if (updated <= 0) {
                null
            } else {
                emitAuthInvalidation(AuthCacheInvalidationMessage.AccountChanged(id))
                findAccountByIdInTx(id)
            }
        }

    override suspend fun promoteNoAuthToOidc(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        emailVerified: Boolean?,
        externalSubject: String,
        mediaUserLinkMode: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        database.exposedQuery("auth_account_promote_noauth_to_oidc") {
            val updated =
                AuthAccountsTable.update({
                    (AuthAccountsTable.id eq id) and (AuthAccountsTable.authProvider eq PROVIDER_NONE)
                }) {
                    it[AuthAccountsTable.username] = username
                    it[AuthAccountsTable.usernameNormalized] = usernameNormalized
                    it[AuthAccountsTable.email] = email
                    it[AuthAccountsTable.emailVerified] = emailVerified
                    it[AuthAccountsTable.externalSubject] = externalSubject
                    it[AuthAccountsTable.passwordHash] = ""
                    it[AuthAccountsTable.role] = "ADMIN"
                    it[AuthAccountsTable.disabled] = false
                    it[AuthAccountsTable.authProvider] = "OIDC"
                    it[AuthAccountsTable.roleMode] = AUTO_ROLE_MODE
                    it[AuthAccountsTable.mediaUserLinkMode] = mediaUserLinkMode
                    it[AuthAccountsTable.updatedAtMs] = updatedAtMs
                }
            if (updated <= 0) {
                null
            } else {
                emitAuthInvalidation(AuthCacheInvalidationMessage.AccountChanged(id))
                findAccountByIdInTx(id)
            }
        }

    override suspend fun updatePasswordHash(
        id: String,
        passwordHash: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        database.exposedQuery("auth_account_update_password_hash") {
            val updated =
                AuthAccountsTable.update({ AuthAccountsTable.id eq id }) {
                    it[AuthAccountsTable.passwordHash] = passwordHash
                    it[AuthAccountsTable.updatedAtMs] = updatedAtMs
                }
            if (updated <= 0) null else findAccountByIdInTx(id)
        }

    override suspend fun updateAccount(
        id: String,
        role: String,
        disabled: Boolean,
        passwordHash: String?,
        roleMode: String?,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        database.exposedQuery("auth_account_update") {
            val updated =
                AuthAccountsTable.update({ AuthAccountsTable.id eq id }) {
                    it[AuthAccountsTable.role] = role
                    it[AuthAccountsTable.disabled] = disabled
                    if (passwordHash != null) {
                        it[AuthAccountsTable.passwordHash] = passwordHash
                    }
                    if (roleMode != null) {
                        it[AuthAccountsTable.roleMode] = roleMode
                    }
                    it[AuthAccountsTable.updatedAtMs] = updatedAtMs
                }
            if (updated <= 0) {
                null
            } else {
                emitAuthInvalidation(AuthCacheInvalidationMessage.AccountChanged(id))
                findAccountByIdInTx(id)
            }
        }

    override suspend fun delete(id: String): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("auth_account_delete") {
            val deleted = AuthAccountsTable.deleteWhere { AuthAccountsTable.id eq id } > 0
            if (deleted) {
                emitAuthInvalidation(AuthCacheInvalidationMessage.AccountLinksChanged(id))
            }
            deleted
        }

    override suspend fun findLinkedMediaUserIds(accountId: String): Either<MiruError.PersistenceError, Set<String>> =
        readDatabase.exposedReadQuery("auth_account_find_linked_media_users") {
            AuthAccountMediaUsersTable
                .selectAll()
                .where { AuthAccountMediaUsersTable.accountId eq accountId }
                .orderBy(AuthAccountMediaUsersTable.mediaUserId to SortOrder.ASC)
                .map { it[AuthAccountMediaUsersTable.mediaUserId] }
                .toSet()
        }

    override suspend fun findAllMediaUserLinks(): Either<MiruError.PersistenceError, Map<String, String>> =
        readDatabase.exposedReadQuery("auth_account_find_all_media_user_links") {
            AuthAccountMediaUsersTable
                .select(AuthAccountMediaUsersTable.mediaUserId, AuthAccountMediaUsersTable.accountId)
                .orderBy(AuthAccountMediaUsersTable.mediaUserId to SortOrder.ASC)
                .associate { row ->
                    row[AuthAccountMediaUsersTable.mediaUserId] to row[AuthAccountMediaUsersTable.accountId]
                }
        }

    override suspend fun findAccountIdByMediaUserId(mediaUserId: String): Either<MiruError.PersistenceError, String?> =
        readDatabase.exposedReadQuery("auth_account_find_account_by_media_user") {
            AuthAccountMediaUsersTable
                .select(AuthAccountMediaUsersTable.accountId)
                .where { AuthAccountMediaUsersTable.mediaUserId eq mediaUserId }
                .singleOrNull()
                ?.get(AuthAccountMediaUsersTable.accountId)
        }

    override suspend fun findAccountIdsByMediaUserIds(
        mediaUserIds: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, String>> {
        val uniqueIds = mediaUserIds.distinct()
        if (uniqueIds.isEmpty()) return Either.Right(emptyMap())
        return readDatabase.exposedReadQuery("auth_account_find_accounts_by_media_users") {
            AuthAccountMediaUsersTable
                .select(AuthAccountMediaUsersTable.mediaUserId, AuthAccountMediaUsersTable.accountId)
                .where { AuthAccountMediaUsersTable.mediaUserId inList uniqueIds }
                .associate { row ->
                    row[AuthAccountMediaUsersTable.mediaUserId] to row[AuthAccountMediaUsersTable.accountId]
                }
        }
    }

    override suspend fun replaceLinkedMediaUserIds(
        accountId: String,
        mediaUserIds: Set<String>,
        createdAtMs: Long,
        linkMode: String?,
    ): Either<MiruError.PersistenceError, Unit> =
        database.exposedQuery("auth_account_replace_linked_media_users") {
            // Update the account row before the links, in the same order as replaceLinkedMediaUserIdsIfAuto,
            // so concurrent writers wait on the account row lock instead of deadlocking.
            if (linkMode != null) {
                AuthAccountsTable.update({ AuthAccountsTable.id eq accountId }) {
                    it[AuthAccountsTable.mediaUserLinkMode] = linkMode
                    it[AuthAccountsTable.updatedAtMs] = createdAtMs
                }
            }
            writeLinkedMediaUserIds(accountId, mediaUserIds, createdAtMs)
            emitAuthInvalidation(AuthCacheInvalidationMessage.AccountLinksChanged(accountId))
        }

    override suspend fun replaceLinkedMediaUserIdsIfAuto(
        accountId: String,
        mediaUserIds: Set<String>,
        createdAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("auth_account_replace_auto_linked_media_users") {
            // A no-op update that matches only while the account is AUTO. It locks the account row, so an admin
            // switching it to MANUAL either waits for this write or turns it into a no-op.
            val stillAuto =
                AuthAccountsTable.update({
                    (AuthAccountsTable.id eq accountId) and (AuthAccountsTable.mediaUserLinkMode eq AUTO_LINK_MODE)
                }) {
                    it[AuthAccountsTable.mediaUserLinkMode] = AUTO_LINK_MODE
                } > 0
            if (stillAuto) {
                writeLinkedMediaUserIds(accountId, mediaUserIds, createdAtMs)
                emitAuthInvalidation(AuthCacheInvalidationMessage.AccountLinksChanged(accountId))
            }
            stillAuto
        }

    private fun writeLinkedMediaUserIds(
        accountId: String,
        mediaUserIds: Set<String>,
        createdAtMs: Long,
    ) {
        moveAliasesToAccount(accountId, mediaUserIds, createdAtMs)
        AuthAccountMediaUsersTable.deleteWhere { AuthAccountMediaUsersTable.accountId eq accountId }
        mediaUserIds.forEach { linkedId ->
            AuthAccountMediaUsersTable.insert {
                it[AuthAccountMediaUsersTable.accountId] = accountId
                it[mediaUserId] = linkedId
                it[AuthAccountMediaUsersTable.createdAtMs] = createdAtMs
            }
        }
    }

    /**
     * A linked person goes by their account's name, so the aliases of [mediaUserIds] move to the account: the first
     * one (by when the media user was first seen) becomes its name if it has none, and all of them are cleared, so
     * none can come back unseen. Runs after the account row is locked, like the rest of a link change.
     */
    private fun moveAliasesToAccount(
        accountId: String,
        mediaUserIds: Set<String>,
        updatedAtMs: Long,
    ) {
        if (mediaUserIds.isEmpty()) return
        val aliased =
            UsersTable
                .select(UsersTable.alias)
                .where { (UsersTable.id inList mediaUserIds) and UsersTable.alias.isNotNull() }
                .orderBy(UsersTable.createdAtMs to SortOrder.ASC, UsersTable.id to SortOrder.ASC)
                .mapNotNull { row -> row[UsersTable.alias]?.trim()?.takeIf { it.isNotEmpty() } }
        if (aliased.isEmpty()) return
        AuthAccountsTable.update({ (AuthAccountsTable.id eq accountId) and AuthAccountsTable.displayName.isNull() }) {
            it[AuthAccountsTable.displayName] = aliased.first()
            it[AuthAccountsTable.updatedAtMs] = updatedAtMs
        }
        UsersTable.update({ (UsersTable.id inList mediaUserIds) and UsersTable.alias.isNotNull() }) {
            it[UsersTable.alias] = null
            it[UsersTable.updatedAtMs] = updatedAtMs
        }
    }

    override suspend fun updateMediaUserLinkMode(
        id: String,
        linkMode: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        database.exposedQuery("auth_account_update_media_user_link_mode") {
            val updated =
                AuthAccountsTable.update({ AuthAccountsTable.id eq id }) {
                    it[AuthAccountsTable.mediaUserLinkMode] = linkMode
                    it[AuthAccountsTable.updatedAtMs] = updatedAtMs
                }
            if (updated <= 0) {
                null
            } else {
                emitAuthInvalidation(AuthCacheInvalidationMessage.AccountChanged(id))
                findAccountByIdInTx(id)
            }
        }

    override suspend fun updateProfile(
        id: String,
        displayName: DisplayNameMutation,
        avatar: AvatarMutation,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        database.exposedQuery("auth_account_update_profile") {
            val updated =
                AuthAccountsTable.update({ AuthAccountsTable.id eq id }) {
                    if (displayName is DisplayNameMutation.Set) {
                        it[AuthAccountsTable.displayName] = displayName.displayName
                    }
                    when (avatar) {
                        AvatarMutation.Keep -> Unit
                        AvatarMutation.Clear -> {
                            it[AuthAccountsTable.avatarBytes] = null
                            it[AuthAccountsTable.avatarContentType] = null
                            it[AuthAccountsTable.avatarSourceServerId] = null
                            it[AuthAccountsTable.avatarUpdatedAtMs] = null
                        }
                        is AvatarMutation.Set -> {
                            it[AuthAccountsTable.avatarBytes] = avatar.bytes
                            it[AuthAccountsTable.avatarContentType] = avatar.contentType
                            it[AuthAccountsTable.avatarSourceServerId] = avatar.sourceServerId
                            it[AuthAccountsTable.avatarUpdatedAtMs] = avatar.avatarUpdatedAtMs
                        }
                    }
                    it[AuthAccountsTable.updatedAtMs] = updatedAtMs
                }
            if (updated > 0 && displayName is DisplayNameMutation.Set) {
                val linkedMediaIds =
                    AuthAccountMediaUsersTable
                        .select(AuthAccountMediaUsersTable.mediaUserId)
                        .where { AuthAccountMediaUsersTable.accountId eq id }
                        .map { it[AuthAccountMediaUsersTable.mediaUserId] }
                if (linkedMediaIds.isNotEmpty()) {
                    UsersTable.update({ (UsersTable.id inList linkedMediaIds) and UsersTable.alias.isNotNull() }) {
                        it[UsersTable.alias] = null
                        it[UsersTable.updatedAtMs] = updatedAtMs
                    }
                }
            }
            if (updated <= 0) {
                null
            } else {
                emitAuthInvalidation(AuthCacheInvalidationMessage.AccountChanged(id))
                findAccountByIdInTx(id)
            }
        }

    override suspend fun setDisplayNameIfUnset(
        id: String,
        displayName: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("auth_account_set_display_name_if_unset") {
            val updated =
                AuthAccountsTable.update({ (AuthAccountsTable.id eq id) and AuthAccountsTable.displayName.isNull() }) {
                    it[AuthAccountsTable.displayName] = displayName
                    it[AuthAccountsTable.updatedAtMs] = updatedAtMs
                } > 0
            if (updated) {
                emitAuthInvalidation(AuthCacheInvalidationMessage.AccountChanged(id))
            }
            updated
        }

    private fun findAccountByIdInTx(id: String): AuthAccountRecord? =
        AuthAccountsTable
            .select(lightweightAccountColumns)
            .where { AuthAccountsTable.id eq id }
            .singleOrNull()
            ?.toAuthAccountRecord()
}

class ExposedAuthSessionRepository(
    private val database: Database,
    private val readDatabase: Database = database,
    private val authInvalidationChannel: String? = null,
) : AuthSessionRepository {
    constructor(
        handle: DatabaseHandle,
        authInvalidationChannel: String? = null,
    ) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
        authInvalidationChannel = authInvalidationChannel,
    )

    override suspend fun insert(session: AuthSessionRecord): Either<MiruError.PersistenceError, AuthSessionRecord> =
        database.exposedQuery("auth_session_insert") {
            AuthSessionsTable.insert {
                it[id] = session.id
                it[accountId] = session.accountId
                it[tokenHash] = session.tokenHash
                it[createdAtMs] = session.createdAtMs
                it[expiresAtMs] = session.expiresAtMs
                it[lastSeenAtMs] = session.lastSeenAtMs
            }
            session
        }

    override suspend fun findByTokenHash(tokenHash: String): Either<MiruError.PersistenceError, AuthSessionRecord?> =
        readDatabase.exposedReadQuery("auth_session_find_by_token_hash") {
            AuthSessionsTable
                .selectAll()
                .where { AuthSessionsTable.tokenHash eq tokenHash }
                .singleOrNull()
                ?.toAuthSessionRecord()
        }

    override suspend fun findSessionAuthContextByTokenHash(
        tokenHash: String,
    ): Either<MiruError.PersistenceError, SessionAuthContext?> =
        readDatabase.exposedReadQuery("auth_session_find_context_by_token_hash") {
            val rows =
                AuthSessionsTable
                    .join(
                        otherTable = AuthAccountsTable,
                        joinType = JoinType.INNER,
                        additionalConstraint = { AuthAccountsTable.id eq AuthSessionsTable.accountId },
                    ).join(
                        otherTable = AuthAccountMediaUsersTable,
                        joinType = JoinType.LEFT,
                        additionalConstraint = { AuthAccountMediaUsersTable.accountId eq AuthAccountsTable.id },
                    ).select(AuthSessionsTable.columns + lightweightAccountColumns + AuthAccountMediaUsersTable.mediaUserId)
                    .where { AuthSessionsTable.tokenHash eq tokenHash }
                    .orderBy(AuthAccountMediaUsersTable.mediaUserId to SortOrder.ASC)
                    .toList()
            val first = rows.firstOrNull() ?: return@exposedReadQuery null
            val linkedIds =
                rows
                    .mapNotNull { it.getOrNull(AuthAccountMediaUsersTable.mediaUserId) }
                    .toSet()
            SessionAuthContext(
                session = first.toAuthSessionRecord(),
                account = first.toAuthAccountRecord(),
                linkedMediaUserIds = linkedIds,
            )
        }

    override suspend fun touchLastSeen(
        id: String,
        lastSeenAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("auth_session_touch_last_seen") {
            AuthSessionsTable.update({
                (AuthSessionsTable.id eq id) and (AuthSessionsTable.expiresAtMs greater lastSeenAtMs)
            }) {
                it[AuthSessionsTable.lastSeenAtMs] = lastSeenAtMs
            } > 0
        }

    override suspend fun deleteByTokenHash(tokenHash: String): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("auth_session_delete_by_token_hash") {
            val deleted = AuthSessionsTable.deleteWhere { AuthSessionsTable.tokenHash eq tokenHash } > 0
            if (deleted && authInvalidationChannel != null) {
                SqlDialectOps.forTransaction(this).notifyAuthInvalidation(
                    this,
                    authInvalidationChannel,
                    AuthCacheInvalidationMessage.CredentialRevoked("SESSION", tokenHash),
                )
            }
            deleted
        }

    override suspend fun deleteByAccountId(accountId: String): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("auth_session_delete_by_account_id") {
            val deleted = AuthSessionsTable.deleteWhere { AuthSessionsTable.accountId eq accountId }
            if (deleted > 0 && authInvalidationChannel != null) {
                SqlDialectOps.forTransaction(this).notifyAuthInvalidation(
                    this,
                    authInvalidationChannel,
                    AuthCacheInvalidationMessage.AccountSessionsRevoked(accountId),
                )
            }
            deleted
        }

    override suspend fun deleteExpired(nowMs: Long): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("auth_session_delete_expired") {
            AuthSessionsTable.deleteWhere { AuthSessionsTable.expiresAtMs lessEq nowMs }
        }
}

class ExposedApiKeyRepository(
    private val database: Database,
    private val readDatabase: Database = database,
    private val authInvalidationChannel: String? = null,
) : ApiKeyRepository {
    constructor(
        handle: DatabaseHandle,
        authInvalidationChannel: String? = null,
    ) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
        authInvalidationChannel = authInvalidationChannel,
    )

    override suspend fun insert(apiKey: ApiKeyRecord): Either<MiruError.PersistenceError, ApiKeyRecord> =
        database.exposedQuery("api_key_insert") {
            ApiKeysTable.insert {
                it[id] = apiKey.id
                it[accountId] = apiKey.accountId
                it[name] = apiKey.name
                it[keyPrefix] = apiKey.keyPrefix
                it[keyHash] = apiKey.keyHash
                it[role] = apiKey.role
                it[lastUsedAtMs] = apiKey.lastUsedAtMs
                it[expiresAtMs] = apiKey.expiresAtMs
                it[revokedAtMs] = apiKey.revokedAtMs
                it[createdAtMs] = apiKey.createdAtMs
            }
            apiKey
        }

    override suspend fun findByKeyHash(keyHash: String): Either<MiruError.PersistenceError, ApiKeyRecord?> =
        readDatabase.exposedReadQuery("api_key_find_by_key_hash") {
            ApiKeysTable
                .selectAll()
                .where { ApiKeysTable.keyHash eq keyHash }
                .singleOrNull()
                ?.toApiKeyRecord()
        }

    override suspend fun findApiKeyAuthContextByKeyHash(
        keyHash: String,
    ): Either<MiruError.PersistenceError, ApiKeyAuthContext?> =
        readDatabase.exposedReadQuery("api_key_find_context_by_key_hash") {
            val rows =
                ApiKeysTable
                    .join(
                        otherTable = AuthAccountsTable,
                        joinType = JoinType.INNER,
                        additionalConstraint = { AuthAccountsTable.id eq ApiKeysTable.accountId },
                    ).join(
                        otherTable = AuthAccountMediaUsersTable,
                        joinType = JoinType.LEFT,
                        additionalConstraint = { AuthAccountMediaUsersTable.accountId eq AuthAccountsTable.id },
                    ).select(ApiKeysTable.columns + lightweightAccountColumns + AuthAccountMediaUsersTable.mediaUserId)
                    .where { ApiKeysTable.keyHash eq keyHash }
                    .orderBy(AuthAccountMediaUsersTable.mediaUserId to SortOrder.ASC)
                    .toList()
            val first = rows.firstOrNull() ?: return@exposedReadQuery null
            val linkedIds =
                rows
                    .mapNotNull { it.getOrNull(AuthAccountMediaUsersTable.mediaUserId) }
                    .toSet()
            ApiKeyAuthContext(
                apiKey = first.toApiKeyRecord(),
                account = first.toAuthAccountRecord(),
                linkedMediaUserIds = linkedIds,
            )
        }

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, ApiKeyRecord?> =
        readDatabase.exposedReadQuery("api_key_find_by_id") {
            ApiKeysTable
                .selectAll()
                .where { ApiKeysTable.id eq id }
                .singleOrNull()
                ?.toApiKeyRecord()
        }

    override suspend fun findAll(accountId: String?): Either<MiruError.PersistenceError, List<ApiKeyRecord>> =
        readDatabase.exposedReadQuery("api_key_find_all") {
            val query =
                if (accountId != null) {
                    ApiKeysTable.selectAll().where { ApiKeysTable.accountId eq accountId }
                } else {
                    ApiKeysTable.selectAll()
                }
            query
                .orderBy(ApiKeysTable.createdAtMs to SortOrder.DESC, ApiKeysTable.id to SortOrder.DESC)
                .map { it.toApiKeyRecord() }
                .sortedBy { it.revokedAtMs != null }
        }

    override suspend fun updateLastUsed(
        id: String,
        lastUsedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("api_key_update_last_used") {
            ApiKeysTable.update({
                (ApiKeysTable.id eq id) and
                    ApiKeysTable.revokedAtMs.isNull() and
                    (ApiKeysTable.expiresAtMs.isNull() or (ApiKeysTable.expiresAtMs greater longParam(lastUsedAtMs)))
            }) {
                it[ApiKeysTable.lastUsedAtMs] = longParam(lastUsedAtMs)
            } > 0
        }

    override suspend fun revoke(
        id: String,
        revokedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("api_key_revoke") {
            val updated =
                ApiKeysTable.update({ ApiKeysTable.id eq id }) {
                    it[ApiKeysTable.revokedAtMs] = longParam(revokedAtMs)
                } > 0
            if (updated && authInvalidationChannel != null) {
                val dialectOps = SqlDialectOps.forTransaction(this)
                if (dialectOps.isPostgres) {
                    val keyHash =
                        ApiKeysTable
                            .select(ApiKeysTable.keyHash)
                            .where { ApiKeysTable.id eq id }
                            .singleOrNull()
                            ?.get(ApiKeysTable.keyHash)
                    val message =
                        if (keyHash != null) {
                            AuthCacheInvalidationMessage.CredentialRevoked("API_KEY", keyHash)
                        } else {
                            AuthCacheInvalidationMessage.AllInvalidated
                        }
                    dialectOps.notifyAuthInvalidation(this, authInvalidationChannel, message)
                }
            }
            updated
        }

    override suspend fun delete(id: String): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("api_key_delete") {
            val dialectOps = authInvalidationChannel?.let { SqlDialectOps.forTransaction(this) }
            val pgChannel = authInvalidationChannel?.takeIf { dialectOps?.isPostgres == true }
            val keyHash =
                if (pgChannel != null) {
                    ApiKeysTable
                        .select(ApiKeysTable.keyHash)
                        .where { ApiKeysTable.id eq id }
                        .singleOrNull()
                        ?.get(ApiKeysTable.keyHash)
                } else {
                    null
                }
            val deleted = ApiKeysTable.deleteWhere { ApiKeysTable.id eq id } > 0
            if (deleted && pgChannel != null) {
                val message =
                    if (keyHash != null) {
                        AuthCacheInvalidationMessage.CredentialRevoked("API_KEY", keyHash)
                    } else {
                        AuthCacheInvalidationMessage.AllInvalidated
                    }
                dialectOps?.notifyAuthInvalidation(this, pgChannel, message)
            }
            deleted
        }
}

class ExposedUserPreferencesRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : UserPreferencesRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun findByAccountId(
        accountId: String,
    ): Either<MiruError.PersistenceError, UserPreferencesRecord?> =
        readDatabase.exposedReadQuery("user_preferences_find_by_account_id") {
            UserPreferencesTable
                .selectAll()
                .where { UserPreferencesTable.accountId eq accountId }
                .singleOrNull()
                ?.toUserPreferencesRecord()
        }

    override suspend fun upsert(
        preferences: UserPreferencesRecord,
    ): Either<MiruError.PersistenceError, UserPreferencesRecord> =
        database.exposedQuery("user_preferences_upsert") {
            UserPreferencesTable.upsert(UserPreferencesTable.accountId) {
                it[accountId] = preferences.accountId
                it[theme] = preferences.theme
                it[palette] = preferences.palette
                it[timeFormat] = preferences.timeFormat
                it[dateFormat] = preferences.dateFormat
                it[defaultStatsRange] = preferences.defaultStatsRange
                it[relativeTimestamps] = preferences.relativeTimestamps
                it[analyticsMetric] = preferences.analyticsMetric
                it[motionPreference] = preferences.motionPreference
                it[smoothLiveProgress] = preferences.smoothLiveProgress
                it[showDashboardHighlights] = preferences.showDashboardHighlights
                it[timeZone] = preferences.timeZone
                it[updatedAtMs] = preferences.updatedAtMs
            }
            preferences
        }
}

private val lightweightAccountColumns =
    listOf(
        AuthAccountsTable.id,
        AuthAccountsTable.username,
        AuthAccountsTable.usernameNormalized,
        AuthAccountsTable.email,
        AuthAccountsTable.passwordHash,
        AuthAccountsTable.role,
        AuthAccountsTable.disabled,
        AuthAccountsTable.authProvider,
        AuthAccountsTable.externalSubject,
        AuthAccountsTable.mediaUserLinkMode,
        AuthAccountsTable.roleMode,
        AuthAccountsTable.emailVerified,
        AuthAccountsTable.displayName,
        AuthAccountsTable.avatarContentType,
        AuthAccountsTable.avatarSourceServerId,
        AuthAccountsTable.avatarUpdatedAtMs,
        AuthAccountsTable.createdAtMs,
        AuthAccountsTable.updatedAtMs,
    )

private val accountProfileColumns =
    listOf(
        AuthAccountsTable.id,
        AuthAccountsTable.username,
        AuthAccountsTable.displayName,
        AuthAccountsTable.avatarContentType,
        AuthAccountsTable.avatarSourceServerId,
        AuthAccountsTable.avatarUpdatedAtMs,
    )

private fun ResultRow.toAuthAccountRecord(): AuthAccountRecord =
    AuthAccountRecord(
        id = this[AuthAccountsTable.id],
        username = this[AuthAccountsTable.username],
        usernameNormalized = this[AuthAccountsTable.usernameNormalized],
        email = this[AuthAccountsTable.email],
        passwordHash = this[AuthAccountsTable.passwordHash],
        role = this[AuthAccountsTable.role],
        disabled = this[AuthAccountsTable.disabled],
        authProvider = this[AuthAccountsTable.authProvider],
        externalSubject = this[AuthAccountsTable.externalSubject],
        mediaUserLinkMode = this[AuthAccountsTable.mediaUserLinkMode],
        roleMode = this[AuthAccountsTable.roleMode],
        emailVerified = this[AuthAccountsTable.emailVerified],
        displayName = this[AuthAccountsTable.displayName],
        avatarBytes = null,
        avatarContentType = this[AuthAccountsTable.avatarContentType],
        avatarSourceServerId = this[AuthAccountsTable.avatarSourceServerId],
        avatarUpdatedAtMs = this[AuthAccountsTable.avatarUpdatedAtMs],
        createdAtMs = this[AuthAccountsTable.createdAtMs],
        updatedAtMs = this[AuthAccountsTable.updatedAtMs],
    )

private fun ResultRow.toAuthAccountProfileRecord(): AuthAccountProfileRecord =
    AuthAccountProfileRecord(
        id = this[AuthAccountsTable.id],
        username = this[AuthAccountsTable.username],
        displayName = this[AuthAccountsTable.displayName],
        avatarContentType = this[AuthAccountsTable.avatarContentType],
        avatarSourceServerId = this[AuthAccountsTable.avatarSourceServerId],
        avatarUpdatedAtMs = this[AuthAccountsTable.avatarUpdatedAtMs],
    )

private fun ResultRow.toAuthSessionRecord(): AuthSessionRecord =
    AuthSessionRecord(
        id = this[AuthSessionsTable.id],
        accountId = this[AuthSessionsTable.accountId],
        tokenHash = this[AuthSessionsTable.tokenHash],
        createdAtMs = this[AuthSessionsTable.createdAtMs],
        expiresAtMs = this[AuthSessionsTable.expiresAtMs],
        lastSeenAtMs = this[AuthSessionsTable.lastSeenAtMs],
    )

private fun ResultRow.toApiKeyRecord(): ApiKeyRecord =
    ApiKeyRecord(
        id = this[ApiKeysTable.id],
        accountId = this[ApiKeysTable.accountId],
        name = this[ApiKeysTable.name],
        keyPrefix = this[ApiKeysTable.keyPrefix],
        keyHash = this[ApiKeysTable.keyHash],
        role = this[ApiKeysTable.role],
        lastUsedAtMs = this[ApiKeysTable.lastUsedAtMs],
        expiresAtMs = this[ApiKeysTable.expiresAtMs],
        revokedAtMs = this[ApiKeysTable.revokedAtMs],
        createdAtMs = this[ApiKeysTable.createdAtMs],
    )

private fun ResultRow.toUserPreferencesRecord(): UserPreferencesRecord =
    UserPreferencesRecord(
        accountId = this[UserPreferencesTable.accountId],
        theme = this[UserPreferencesTable.theme],
        palette = this[UserPreferencesTable.palette],
        timeFormat = this[UserPreferencesTable.timeFormat],
        dateFormat = this[UserPreferencesTable.dateFormat],
        defaultStatsRange = this[UserPreferencesTable.defaultStatsRange],
        relativeTimestamps = this[UserPreferencesTable.relativeTimestamps],
        analyticsMetric = this[UserPreferencesTable.analyticsMetric],
        motionPreference = this[UserPreferencesTable.motionPreference],
        smoothLiveProgress = this[UserPreferencesTable.smoothLiveProgress],
        showDashboardHighlights = this[UserPreferencesTable.showDashboardHighlights],
        timeZone = this[UserPreferencesTable.timeZone],
        updatedAtMs = this[UserPreferencesTable.updatedAtMs],
    )
