package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.BoundedTtlCache
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.AvatarMutation
import app.hononeko.miru.persistence.model.DisplayNameMutation
import app.hononeko.miru.persistence.model.MediaUserLinkRecord
import app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome
import app.hononeko.miru.persistence.model.UserPreferencesRecord
import app.hononeko.miru.persistence.port.isInActiveWriteTransaction
import app.hononeko.miru.persistence.port.runAfterTransactionCommit
import arrow.core.Either

/**
 * In-memory caching wrapper for `user_preferences` keyed by account ID, avoiding repeated DB reads
 * on warm stats cache hits when `?tz=` is omitted. Bypassed when [isCacheActive] returns `false`
 * (e.g., HA multi-replica deployments where non-leader pods may update preferences) or when
 * executing inside an active write transaction.
 */
class CachingUserPreferencesRepository(
    private val delegate: UserPreferencesRepository,
    private val isCacheActive: () -> Boolean = { true },
    maxEntries: Int = DEFAULT_PREFS_CACHE_MAX_ENTRIES,
) : UserPreferencesRepository {
    private val cache =
        BoundedTtlCache<String, UserPreferencesRecord?>(
            maxEntries = maxEntries,
            initialCapacity = PREFS_CACHE_INITIAL_CAPACITY,
        )

    fun invalidateAccount(accountId: String) {
        cache.invalidateKey(accountId)
    }

    fun invalidateCache() {
        cache.clear()
    }

    override suspend fun findByAccountId(accountId: String): Either<MiruError.PersistenceError, UserPreferencesRecord?> {
        if (!isCacheActive() || isInActiveWriteTransaction()) return delegate.findByAccountId(accountId)
        val gen = cache.currentGeneration()
        cache.getEntry(accountId)?.let { return Either.Right(it.value) }
        val fetched = delegate.findByAccountId(accountId)
        fetched.onRight { record ->
            if (isCacheActive()) {
                cache.putIfGeneration(gen, accountId, record)
            }
        }
        return fetched
    }

    override suspend fun upsert(
        preferences: UserPreferencesRecord,
    ): Either<MiruError.PersistenceError, UserPreferencesRecord> =
        try {
            val result = delegate.upsert(preferences)
            runAfterTransactionCommit { invalidateAccount(preferences.accountId) }
            result
        } catch (t: Throwable) {
            invalidateAccount(preferences.accountId)
            throw t
        }

    private companion object {
        const val DEFAULT_PREFS_CACHE_MAX_ENTRIES = 1_024
        const val PREFS_CACHE_INITIAL_CAPACITY = 32
    }
}

/**
 * In-memory snapshot cache for the small `auth_account_media_users` join table so history queries,
 * viewer scoping, and stats cache keys avoid repeated link scans.
 *
 * Uses [ReferenceTableSnapshot] for single-flight coalescing when [isCacheActive] is `true` and
 * outside active write transactions. When [isCacheActive] is `false` (HA multi-replica mode) or
 * inside an active write transaction, point lookups delegate directly to [delegate] so HA replicas
 * never degrade point queries into full link-table scans and rolled-back transactions can never
 * poison the cache.
 *
 * Implements [AuthAccountWriteRepository] explicitly (delegating only [AuthAccountReadRepository])
 * so any new write method added to [AuthAccountWriteRepository] fails to compile until reviewed.
 */
class CachingAuthAccountLinksRepository(
    private val delegate: AuthAccountRepository,
    private val isCacheActive: () -> Boolean = { true },
    ttlMs: Long? = null,
    clock: () -> Long = System::currentTimeMillis,
) : AuthAccountRepository,
    AuthAccountReadRepository by delegate {
    private data class LinksSnapshot(
        val records: List<MediaUserLinkRecord>,
        val accountByMediaUserId: Map<String, String>,
        val mediaUsersByAccountId: Map<String, Set<String>>,
        val linksByAccountId: Map<String, List<MediaUserLinkRecord>>,
    )

    private val snapshot =
        ReferenceTableSnapshot(isCacheActive = isCacheActive, ttlMs = ttlMs, clock = clock) {
            delegate.findAllMediaUserLinkRecords().map { records ->
                val accountByMedia = LinkedHashMap<String, String>(records.size)
                val byAccount = HashMap<String, LinkedHashSet<String>>()
                val linksByAccount = HashMap<String, MutableList<MediaUserLinkRecord>>()
                for (record in records) {
                    accountByMedia[record.mediaUserId] = record.accountId
                    byAccount.getOrPut(record.accountId) { LinkedHashSet() }.add(record.mediaUserId)
                    linksByAccount.getOrPut(record.accountId) { mutableListOf() }.add(record)
                }
                listOf(
                    LinksSnapshot(
                        records = records,
                        accountByMediaUserId = accountByMedia,
                        mediaUsersByAccountId = byAccount,
                        linksByAccountId = linksByAccount,
                    ),
                )
            }
        }

    fun invalidateCache() {
        snapshot.invalidate()
    }

    private suspend fun loadSnapshotOrNull(): Either<MiruError.PersistenceError, LinksSnapshot>? {
        if (!isCacheActive() || isInActiveWriteTransaction()) return null
        return snapshot.rows().map { it.single() }
    }

    override suspend fun findAllMediaUserLinkRecords(): Either<MiruError.PersistenceError, List<MediaUserLinkRecord>> =
        loadSnapshotOrNull()?.map { it.records } ?: delegate.findAllMediaUserLinkRecords()

    override suspend fun findLinkedMediaUserLinks(accountId: String): Either<MiruError.PersistenceError, List<MediaUserLinkRecord>> =
        loadSnapshotOrNull()?.map { it.linksByAccountId[accountId].orEmpty() } ?: delegate.findLinkedMediaUserLinks(accountId)

    override suspend fun findAllMediaUserLinks(): Either<MiruError.PersistenceError, Map<String, String>> =
        loadSnapshotOrNull()?.map { it.accountByMediaUserId } ?: delegate.findAllMediaUserLinks()

    override suspend fun findAccountIdByMediaUserId(mediaUserId: String): Either<MiruError.PersistenceError, String?> =
        loadSnapshotOrNull()?.map { it.accountByMediaUserId[mediaUserId] } ?: delegate.findAccountIdByMediaUserId(mediaUserId)

    override suspend fun findAccountIdsByMediaUserIds(
        mediaUserIds: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, String>> {
        if (mediaUserIds.isEmpty()) return Either.Right(emptyMap())
        val cached = loadSnapshotOrNull() ?: return delegate.findAccountIdsByMediaUserIds(mediaUserIds)
        return cached.map { snap ->
            val out = HashMap<String, String>()
            for (id in mediaUserIds) {
                snap.accountByMediaUserId[id]?.let { out[id] = it }
            }
            out
        }
    }

    override suspend fun findLinkedMediaUserIds(accountId: String): Either<MiruError.PersistenceError, Set<String>> =
        loadSnapshotOrNull()?.map { it.mediaUsersByAccountId[accountId].orEmpty() } ?: delegate.findLinkedMediaUserIds(accountId)

    override suspend fun replaceLinkedMediaUserIds(
        accountId: String,
        mediaUserIds: Set<String>,
        createdAtMs: Long,
        linkMode: String?,
    ): Either<MiruError.PersistenceError, Unit> =
        snapshot.invalidatingAfter {
            delegate.replaceLinkedMediaUserIds(accountId, mediaUserIds, createdAtMs, linkMode)
        }

    override suspend fun replaceLinkedMediaUserIdsIfAuto(
        accountId: String,
        mediaUserIds: Set<String>,
        createdAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        snapshot.invalidatingAfter(shouldInvalidate = { it.fold(ifLeft = { true }, ifRight = { changed -> changed }) }) {
            delegate.replaceLinkedMediaUserIdsIfAuto(accountId, mediaUserIds, createdAtMs)
        }

    override suspend fun addSelfVerifiedMediaUserLink(
        accountId: String,
        mediaUserId: String,
        serverId: String,
        createdAtMs: Long,
    ): Either<MiruError.PersistenceError, SelfVerifiedLinkOutcome> =
        snapshot.invalidatingAfter(
            shouldInvalidate = { it.fold(ifLeft = { true }, ifRight = { outcome -> outcome is SelfVerifiedLinkOutcome.Linked }) },
        ) {
            delegate.addSelfVerifiedMediaUserLink(accountId, mediaUserId, serverId, createdAtMs)
        }

    override suspend fun delete(id: String): Either<MiruError.PersistenceError, Boolean> =
        snapshot.invalidatingAfter(shouldInvalidate = { it.fold(ifLeft = { true }, ifRight = { deleted -> deleted }) }) {
            delegate.delete(id)
        }

    // Account mutations that do not touch `auth_account_media_users` pass straight through.
    override suspend fun insert(account: AuthAccountRecord): Either<MiruError.PersistenceError, AuthAccountRecord> =
        delegate.insert(account)

    override suspend fun insertIfAbsent(account: AuthAccountRecord): Either<MiruError.PersistenceError, Boolean> =
        delegate.insertIfAbsent(account)

    override suspend fun updateOidcProfile(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        emailVerified: Boolean?,
        role: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        delegate.updateOidcProfile(id, username, usernameNormalized, email, emailVerified, role, updatedAtMs)

    override suspend fun activateUnclaimedAccount(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        passwordHash: String,
        role: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        delegate.activateUnclaimedAccount(id, username, usernameNormalized, email, passwordHash, role, updatedAtMs)

    override suspend fun promoteNoAuthToLocal(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        passwordHash: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        delegate.promoteNoAuthToLocal(id, username, usernameNormalized, email, passwordHash, updatedAtMs)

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
        delegate.promoteNoAuthToOidc(
            id,
            username,
            usernameNormalized,
            email,
            emailVerified,
            externalSubject,
            mediaUserLinkMode,
            updatedAtMs,
        )

    override suspend fun updatePasswordHash(
        id: String,
        passwordHash: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        delegate.updatePasswordHash(id, passwordHash, updatedAtMs)

    override suspend fun updateAccount(
        id: String,
        role: String,
        disabled: Boolean,
        passwordHash: String?,
        roleMode: String?,
        updatedAtMs: Long,
        selfLinkLocked: Boolean?,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        delegate.updateAccount(id, role, disabled, passwordHash, roleMode, updatedAtMs, selfLinkLocked)

    override suspend fun updateMediaUserLinkMode(
        id: String,
        linkMode: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        delegate.updateMediaUserLinkMode(id, linkMode, updatedAtMs)

    override suspend fun updateProfile(
        id: String,
        displayName: DisplayNameMutation,
        avatar: AvatarMutation,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        delegate.updateProfile(id, displayName, avatar, updatedAtMs)

    override suspend fun setDisplayNameIfUnset(
        id: String,
        displayName: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        delegate.setDisplayNameIfUnset(id, displayName, updatedAtMs)
}
