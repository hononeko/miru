package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.notification.NotificationDeliveryMode
import app.hononeko.miru.notification.NotificationTopic
import app.hononeko.miru.persistence.model.NotificationPolicySnapshot
import arrow.core.Either

/**
 * Persistence port for singleton admin notification policy (`notification_policy_settings`)
 * and sparse per-topic overrides (`notification_topic_policies`).
 */
interface NotificationPolicyRepository {
    suspend fun getPolicySnapshot(): Either<MiruError.PersistenceError, NotificationPolicySnapshot>

    /**
     * Atomically applies [webPushEnabled] (when non-null) and [topicUpdates], deleting sparse
     * rows that match each topic's default delivery mode.
     */
    suspend fun updatePolicy(
        webPushEnabled: Boolean?,
        topicUpdates: Map<NotificationTopic, NotificationDeliveryMode>,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, NotificationPolicySnapshot>

    /** Atomically clears all admin notification policy overrides, restoring defaults. */
    suspend fun resetPolicy(): Either<MiruError.PersistenceError, NotificationPolicySnapshot>
}
