package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.notification.NotificationDeliveryMode
import app.hononeko.miru.notification.NotificationTopic
import app.hononeko.miru.persistence.model.NotificationPolicySnapshot
import app.hononeko.miru.persistence.port.isInActiveWriteTransaction
import arrow.core.Either

/**
 * Single-node snapshot cache for [NotificationPolicyRepository] backed by a 1-element
 * [ReferenceTableSnapshot]. Bypassed when [isCacheActive] is `false` (HA multi-replica mode)
 * or inside an active write transaction.
 */
class CachingNotificationPolicyRepository(
    private val delegate: NotificationPolicyRepository,
    private val isCacheActive: () -> Boolean = { true },
    ttlMs: Long? = null,
    clock: () -> Long = System::currentTimeMillis,
) : NotificationPolicyRepository {
    private val snapshot =
        ReferenceTableSnapshot(
            isCacheActive = isCacheActive,
            ttlMs = ttlMs,
            clock = clock,
        ) {
            delegate.getPolicySnapshot().map { listOf(it) }
        }

    fun invalidateCache() {
        snapshot.invalidate()
    }

    override suspend fun getPolicySnapshot(): Either<MiruError.PersistenceError, NotificationPolicySnapshot> {
        if (!isCacheActive() || isInActiveWriteTransaction()) {
            return delegate.getPolicySnapshot()
        }
        return snapshot.rows().map { it.single() }
    }

    override suspend fun updatePolicy(
        webPushEnabled: Boolean?,
        topicUpdates: Map<NotificationTopic, NotificationDeliveryMode>,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, NotificationPolicySnapshot> =
        snapshot.invalidatingAfter {
            delegate.updatePolicy(
                webPushEnabled = webPushEnabled,
                topicUpdates = topicUpdates,
                updatedAtMs = updatedAtMs,
            )
        }

    override suspend fun resetPolicy(): Either<MiruError.PersistenceError, NotificationPolicySnapshot> =
        snapshot.invalidatingAfter {
            delegate.resetPolicy()
        }
}
