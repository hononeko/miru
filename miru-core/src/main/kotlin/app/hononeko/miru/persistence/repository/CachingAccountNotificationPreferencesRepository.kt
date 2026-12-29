package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.BoundedTtlCache
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.notification.NotificationDeliveryMode
import app.hononeko.miru.notification.NotificationTopic
import app.hononeko.miru.persistence.model.AccountNotificationPreferencesSnapshot
import app.hononeko.miru.persistence.port.isInActiveWriteTransaction
import app.hononeko.miru.persistence.port.runAfterTransactionCommit
import arrow.core.Either

/**
 * Single-node bounded cache for [AccountNotificationPreferencesRepository] keyed by `accountId`.
 * Bypassed when [isCacheActive] is `false` (HA multi-replica mode where followers may write
 * preferences) or inside an active write transaction.
 */
class CachingAccountNotificationPreferencesRepository(
    private val delegate: AccountNotificationPreferencesRepository,
    private val isCacheActive: () -> Boolean = { true },
    maxEntries: Int = DEFAULT_MAX_ENTRIES,
) : AccountNotificationPreferencesRepository {
    private val cache =
        BoundedTtlCache<String, AccountNotificationPreferencesSnapshot>(
            maxEntries = maxEntries,
            initialCapacity = INITIAL_CAPACITY,
        )

    fun invalidateAccount(accountId: String) {
        cache.invalidateKey(accountId)
    }

    fun invalidateCache() {
        cache.clear()
    }

    override suspend fun getPreferences(
        accountId: String,
    ): Either<MiruError.PersistenceError, AccountNotificationPreferencesSnapshot> {
        if (!isCacheActive() || isInActiveWriteTransaction()) {
            return delegate.getPreferences(accountId)
        }
        val gen = cache.currentGeneration()
        cache.getEntry(accountId)?.let { return Either.Right(it.value) }
        val fetched = delegate.getPreferences(accountId)
        fetched.onRight { snapshot ->
            if (isCacheActive()) {
                cache.putIfGeneration(gen, accountId, snapshot)
            }
        }
        return fetched
    }

    override suspend fun updatePreferences(
        accountId: String,
        topicUpdates: Map<NotificationTopic, NotificationDeliveryMode?>,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AccountNotificationPreferencesSnapshot> =
        try {
            val result = delegate.updatePreferences(accountId, topicUpdates, updatedAtMs)
            runAfterTransactionCommit { invalidateAccount(accountId) }
            result
        } catch (t: Throwable) {
            invalidateAccount(accountId)
            throw t
        }

    override suspend fun deleteAllForAccount(accountId: String): Either<MiruError.PersistenceError, Int> =
        try {
            val result = delegate.deleteAllForAccount(accountId)
            runAfterTransactionCommit { invalidateAccount(accountId) }
            result
        } catch (t: Throwable) {
            invalidateAccount(accountId)
            throw t
        }

    private companion object {
        const val DEFAULT_MAX_ENTRIES = 1_024
        const val INITIAL_CAPACITY = 32
    }
}
