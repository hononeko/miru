package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.auth.AuthCacheInvalidationMessage
import app.hononeko.miru.auth.MediaUserLinkSource
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.MediaUserLinkRecord
import app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome
import app.hononeko.miru.persistence.table.AuthAccountMediaUsersTable
import app.hononeko.miru.persistence.table.AuthAccountsTable
import app.hononeko.miru.persistence.table.UsersTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update

private const val AUTO_LINK_MODE_VALUE = "AUTO"

/**
 * Encapsulates `auth_account_media_users` queries and atomic mutations for
 * [ExposedAuthAccountRepository], preserving consistent account-row-first lock ordering across
 * admin replacement, automatic email relinking, and passwordless self-service verification.
 */
internal class ExposedAuthMediaUserLinkStore(
    private val database: Database,
    private val readDatabase: Database,
    private val authInvalidationChannel: String?,
) {
    private fun JdbcTransaction.emitInvalidation(message: AuthCacheInvalidationMessage) {
        val channel = authInvalidationChannel ?: return
        SqlDialectOps.forTransaction(this).notifyAuthInvalidation(this, channel, message)
    }

    suspend fun findLinkedMediaUserIds(accountId: String): Either<MiruError.PersistenceError, Set<String>> =
        readDatabase.exposedReadQuery("auth_account_find_linked_media_users") {
            AuthAccountMediaUsersTable
                .selectAll()
                .where { AuthAccountMediaUsersTable.accountId eq accountId }
                .orderBy(AuthAccountMediaUsersTable.mediaUserId to SortOrder.ASC)
                .map { it[AuthAccountMediaUsersTable.mediaUserId] }
                .toSet()
        }

    suspend fun findLinkedMediaUserLinks(accountId: String): Either<MiruError.PersistenceError, List<MediaUserLinkRecord>> =
        readDatabase.exposedReadQuery("auth_account_find_linked_media_user_links") {
            AuthAccountMediaUsersTable
                .selectAll()
                .where { AuthAccountMediaUsersTable.accountId eq accountId }
                .orderBy(AuthAccountMediaUsersTable.mediaUserId to SortOrder.ASC)
                .map { it.toMediaUserLinkRecord() }
        }

    suspend fun findAllMediaUserLinks(): Either<MiruError.PersistenceError, Map<String, String>> =
        readDatabase.exposedReadQuery("auth_account_find_all_media_user_links") {
            AuthAccountMediaUsersTable
                .select(AuthAccountMediaUsersTable.mediaUserId, AuthAccountMediaUsersTable.accountId)
                .orderBy(AuthAccountMediaUsersTable.mediaUserId to SortOrder.ASC)
                .associate { row ->
                    row[AuthAccountMediaUsersTable.mediaUserId] to row[AuthAccountMediaUsersTable.accountId]
                }
        }

    suspend fun findAllMediaUserLinkRecords(): Either<MiruError.PersistenceError, List<MediaUserLinkRecord>> =
        readDatabase.exposedReadQuery("auth_account_find_all_media_user_link_records") {
            AuthAccountMediaUsersTable
                .selectAll()
                .orderBy(AuthAccountMediaUsersTable.mediaUserId to SortOrder.ASC)
                .map { it.toMediaUserLinkRecord() }
        }

    suspend fun findAccountIdByMediaUserId(mediaUserId: String): Either<MiruError.PersistenceError, String?> =
        readDatabase.exposedReadQuery("auth_account_find_account_by_media_user") {
            AuthAccountMediaUsersTable
                .select(AuthAccountMediaUsersTable.accountId)
                .where { AuthAccountMediaUsersTable.mediaUserId eq mediaUserId }
                .singleOrNull()
                ?.get(AuthAccountMediaUsersTable.accountId)
        }

    suspend fun findAccountIdsByMediaUserIds(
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

    suspend fun replaceLinkedMediaUserIds(
        accountId: String,
        mediaUserIds: Set<String>,
        createdAtMs: Long,
        linkMode: String?,
    ): Either<MiruError.PersistenceError, Unit> =
        database.exposedQuery("auth_account_replace_linked_media_users") {
            if (linkMode != null) {
                AuthAccountsTable.update({ AuthAccountsTable.id eq accountId }) {
                    it[AuthAccountsTable.mediaUserLinkMode] = linkMode
                    it[AuthAccountsTable.updatedAtMs] = createdAtMs
                }
            } else {
                AuthAccountsTable.update({ AuthAccountsTable.id eq accountId }) {
                    it[AuthAccountsTable.selfLinkLocked] = AuthAccountsTable.selfLinkLocked
                }
            }
            moveAliasesToAccount(accountId, mediaUserIds, createdAtMs)
            val serverIdByMediaUserId = resolveServerIdsByMediaUserIds(mediaUserIds)
            AuthAccountMediaUsersTable.deleteWhere { AuthAccountMediaUsersTable.accountId eq accountId }
            mediaUserIds.forEach { linkedId ->
                AuthAccountMediaUsersTable.insert {
                    it[AuthAccountMediaUsersTable.accountId] = accountId
                    it[mediaUserId] = linkedId
                    it[serverId] = serverIdByMediaUserId[linkedId]
                    it[linkSource] = MediaUserLinkSource.ADMIN_MANUAL.name
                    it[AuthAccountMediaUsersTable.createdAtMs] = createdAtMs
                }
            }
            emitInvalidation(AuthCacheInvalidationMessage.AccountLinksChanged(accountId))
        }

    suspend fun replaceLinkedMediaUserIdsIfAuto(
        accountId: String,
        mediaUserIds: Set<String>,
        createdAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("auth_account_replace_auto_linked_media_users") {
            val stillAuto =
                AuthAccountsTable.update({
                    (AuthAccountsTable.id eq accountId) and (AuthAccountsTable.mediaUserLinkMode eq AUTO_LINK_MODE_VALUE)
                }) {
                    it[AuthAccountsTable.mediaUserLinkMode] = AUTO_LINK_MODE_VALUE
                } > 0
            if (!stillAuto) {
                return@exposedQuery false
            }

            val existing = loadExistingLinksForAutoRelink(accountId)
            val serverIdByMediaUserId = resolveServerIdsByMediaUserIds(mediaUserIds)
            val autoToInsert =
                mediaUserIds.filterTo(LinkedHashSet()) { candidateId ->
                    val candidateServerId = serverIdByMediaUserId[candidateId]
                    candidateId !in existing.selfVerifiedIds &&
                        (candidateServerId == null || candidateServerId !in existing.selfVerifiedServerIds)
                }

            if (autoToInsert == existing.replaceableIds && !existing.hasNonAutoReplaceable) {
                return@exposedQuery false
            }

            moveAliasesToAccount(accountId, autoToInsert, createdAtMs)
            AuthAccountMediaUsersTable.deleteWhere {
                (AuthAccountMediaUsersTable.accountId eq accountId) and
                    (AuthAccountMediaUsersTable.linkSource neq MediaUserLinkSource.SELF_VERIFIED.name)
            }
            autoToInsert.forEach { linkedId ->
                AuthAccountMediaUsersTable.insert {
                    it[AuthAccountMediaUsersTable.accountId] = accountId
                    it[mediaUserId] = linkedId
                    it[serverId] = serverIdByMediaUserId[linkedId]
                    it[linkSource] = MediaUserLinkSource.AUTO_EMAIL.name
                    it[AuthAccountMediaUsersTable.createdAtMs] = createdAtMs
                }
            }
            emitInvalidation(AuthCacheInvalidationMessage.AccountLinksChanged(accountId))
            true
        }

    suspend fun addSelfVerifiedMediaUserLink(
        accountId: String,
        mediaUserId: String,
        serverId: String,
        createdAtMs: Long,
    ): Either<MiruError.PersistenceError, SelfVerifiedLinkOutcome> =
        database.exposedQuery("auth_account_add_self_verified_media_user_link") {
            val locked =
                AuthAccountsTable.update({ AuthAccountsTable.id eq accountId }) {
                    it[AuthAccountsTable.selfLinkLocked] = AuthAccountsTable.selfLinkLocked
                }
            if (locked <= 0) {
                return@exposedQuery SelfVerifiedLinkOutcome.AccountNotFound
            }
            val accountRow =
                AuthAccountsTable
                    .select(AuthAccountsTable.disabled, AuthAccountsTable.selfLinkLocked)
                    .where { AuthAccountsTable.id eq accountId }
                    .singleOrNull()
                    ?: return@exposedQuery SelfVerifiedLinkOutcome.AccountNotFound
            if (accountRow[AuthAccountsTable.disabled]) {
                return@exposedQuery SelfVerifiedLinkOutcome.AccountDisabled
            }
            if (accountRow[AuthAccountsTable.selfLinkLocked]) {
                return@exposedQuery SelfVerifiedLinkOutcome.SelfLinkLocked
            }

            val mediaUserActive =
                UsersTable
                    .select(UsersTable.id)
                    .where {
                        (UsersTable.id eq mediaUserId) and
                            (UsersTable.serverId eq serverId) and
                            UsersTable.deactivatedAtMs.isNull()
                    }.limit(1)
                    .any()
            if (!mediaUserActive) {
                return@exposedQuery SelfVerifiedLinkOutcome.MediaUserUnavailable
            }

            val existingOwner =
                AuthAccountMediaUsersTable
                    .select(AuthAccountMediaUsersTable.accountId)
                    .where { AuthAccountMediaUsersTable.mediaUserId eq mediaUserId }
                    .singleOrNull()
                    ?.get(AuthAccountMediaUsersTable.accountId)
            if (existingOwner != null) {
                return@exposedQuery if (existingOwner == accountId) {
                    SelfVerifiedLinkOutcome.AlreadyLinked
                } else {
                    SelfVerifiedLinkOutcome.AlreadyOwnedByAnotherAccount
                }
            }

            val alreadyHasServerLink =
                AuthAccountMediaUsersTable
                    .join(
                        otherTable = UsersTable,
                        joinType = JoinType.INNER,
                        additionalConstraint = { UsersTable.id eq AuthAccountMediaUsersTable.mediaUserId },
                    ).select(AuthAccountMediaUsersTable.mediaUserId)
                    .where {
                        (AuthAccountMediaUsersTable.accountId eq accountId) and
                            ((AuthAccountMediaUsersTable.serverId eq serverId) or (UsersTable.serverId eq serverId))
                    }.limit(1)
                    .any()
            if (alreadyHasServerLink) {
                return@exposedQuery SelfVerifiedLinkOutcome.AccountAlreadyLinkedOnServer
            }

            AuthAccountMediaUsersTable.insert {
                it[AuthAccountMediaUsersTable.accountId] = accountId
                it[AuthAccountMediaUsersTable.mediaUserId] = mediaUserId
                it[AuthAccountMediaUsersTable.serverId] = serverId
                it[AuthAccountMediaUsersTable.linkSource] = MediaUserLinkSource.SELF_VERIFIED.name
                it[AuthAccountMediaUsersTable.createdAtMs] = createdAtMs
            }
            emitInvalidation(AuthCacheInvalidationMessage.AccountLinksChanged(accountId))
            SelfVerifiedLinkOutcome.Linked
        }

    private data class ExistingAutoRelinkState(
        val selfVerifiedIds: Set<String>,
        val selfVerifiedServerIds: Set<String>,
        val replaceableIds: Set<String>,
        val hasNonAutoReplaceable: Boolean,
    )

    private fun loadExistingLinksForAutoRelink(accountId: String): ExistingAutoRelinkState {
        val rows =
            AuthAccountMediaUsersTable
                .join(
                    otherTable = UsersTable,
                    joinType = JoinType.LEFT,
                    additionalConstraint = { UsersTable.id eq AuthAccountMediaUsersTable.mediaUserId },
                ).select(
                    AuthAccountMediaUsersTable.mediaUserId,
                    AuthAccountMediaUsersTable.serverId,
                    AuthAccountMediaUsersTable.linkSource,
                    UsersTable.serverId,
                ).where { AuthAccountMediaUsersTable.accountId eq accountId }
                .toList()
        val selfVerifiedIds = HashSet<String>()
        val selfVerifiedServerIds = HashSet<String>()
        val replaceableIds = HashSet<String>()
        var hasNonAutoReplaceable = false
        for (row in rows) {
            val id = row[AuthAccountMediaUsersTable.mediaUserId]
            val source = MediaUserLinkSource.fromStored(row[AuthAccountMediaUsersTable.linkSource])
            if (source == MediaUserLinkSource.SELF_VERIFIED) {
                selfVerifiedIds += id
                val effectiveServerId =
                    row[AuthAccountMediaUsersTable.serverId] ?: row.getOrNull(UsersTable.serverId)
                if (effectiveServerId != null) {
                    selfVerifiedServerIds += effectiveServerId
                }
            } else {
                replaceableIds += id
                if (source != MediaUserLinkSource.AUTO_EMAIL) {
                    hasNonAutoReplaceable = true
                }
            }
        }
        return ExistingAutoRelinkState(
            selfVerifiedIds = selfVerifiedIds,
            selfVerifiedServerIds = selfVerifiedServerIds,
            replaceableIds = replaceableIds,
            hasNonAutoReplaceable = hasNonAutoReplaceable,
        )
    }

    private fun resolveServerIdsByMediaUserIds(mediaUserIds: Set<String>): Map<String, String> =
        if (mediaUserIds.isEmpty()) {
            emptyMap()
        } else {
            UsersTable
                .select(UsersTable.id, UsersTable.serverId)
                .where { UsersTable.id inList mediaUserIds }
                .associate { it[UsersTable.id] to it[UsersTable.serverId] }
        }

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
}

private fun ResultRow.toMediaUserLinkRecord(): MediaUserLinkRecord =
    MediaUserLinkRecord(
        accountId = this[AuthAccountMediaUsersTable.accountId],
        mediaUserId = this[AuthAccountMediaUsersTable.mediaUserId],
        serverId = this[AuthAccountMediaUsersTable.serverId],
        linkSource = MediaUserLinkSource.fromStored(this[AuthAccountMediaUsersTable.linkSource]),
        createdAtMs = this[AuthAccountMediaUsersTable.createdAtMs],
    )
