package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.notification.NotificationDeliveryMode
import app.hononeko.miru.notification.NotificationTopic
import app.hononeko.miru.persistence.model.AccountNotificationPreferencesSnapshot
import arrow.core.Either

/**
 * Persistence port for sparse per-account notification preference overrides
 * (`account_notification_preferences`). Missing rows inherit the instance policy mode.
 */
interface AccountNotificationPreferencesRepository {
    suspend fun getPreferences(
        accountId: String,
    ): Either<MiruError.PersistenceError, AccountNotificationPreferencesSnapshot>

    /**
     * Atomically upserts non-null entries and deletes `null` entries for [accountId],
     * returning the updated sparse snapshot.
     */
    suspend fun updatePreferences(
        accountId: String,
        topicUpdates: Map<NotificationTopic, NotificationDeliveryMode?>,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AccountNotificationPreferencesSnapshot>

    /** Deletes all preference override rows belonging to [accountId]. */
    suspend fun deleteAllForAccount(accountId: String): Either<MiruError.PersistenceError, Int>
}
