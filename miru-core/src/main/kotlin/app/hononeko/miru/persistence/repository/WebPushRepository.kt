package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.WebPushSubscriptionRecord
import app.hononeko.miru.persistence.model.WebPushVapidConfigRecord
import arrow.core.Either

/**
 * Persistence port for singleton Web Push VAPID keys (`web_push_config`) and per-account browser
 * push subscriptions (`web_push_subscriptions`).
 */
interface WebPushRepository {
    suspend fun getVapidConfig(): Either<MiruError.PersistenceError, WebPushVapidConfigRecord?>

    /** Inserts the singleton VAPID config row if absent; returns `true` when inserted, `false` on conflict. */
    suspend fun insertVapidConfigIfAbsent(record: WebPushVapidConfigRecord): Either<MiruError.PersistenceError, Boolean>

    suspend fun findSubscriptionByEndpointHash(
        accountId: String,
        endpointHash: String,
    ): Either<MiruError.PersistenceError, WebPushSubscriptionRecord?>

    suspend fun listSubscriptionsForAccount(
        accountId: String,
    ): Either<MiruError.PersistenceError, List<WebPushSubscriptionRecord>>

    suspend fun upsertSubscription(
        record: WebPushSubscriptionRecord,
    ): Either<MiruError.PersistenceError, WebPushSubscriptionRecord>

    suspend fun deleteSubscription(
        accountId: String,
        id: String,
    ): Either<MiruError.PersistenceError, Boolean>

    suspend fun deleteSubscriptionByEndpointHash(
        accountId: String,
        endpointHash: String,
    ): Either<MiruError.PersistenceError, Boolean>

    /** Deletes a subscription by primary key regardless of account (used when push relay returns 404/410 Gone). */
    suspend fun deleteSubscriptionById(id: String): Either<MiruError.PersistenceError, Boolean>

    /** Deletes all push subscriptions belonging to [accountId] (e.g. when an account is disabled). */
    suspend fun deleteSubscriptionsForAccount(accountId: String): Either<MiruError.PersistenceError, Int>

    suspend fun recordDeliverySuccess(
        id: String,
        atMs: Long,
    ): Either<MiruError.PersistenceError, Unit>

    /** Increments consecutive delivery failure count and returns the updated count (or `null` if row is gone). */
    suspend fun recordDeliveryFailure(
        id: String,
        atMs: Long,
    ): Either<MiruError.PersistenceError, Int?>

    /** Retains at most [maxKeep] most-recently-updated subscriptions for [accountId], deleting older overflow rows. */
    suspend fun trimAccountSubscriptions(
        accountId: String,
        maxKeep: Int,
    ): Either<MiruError.PersistenceError, Int>
}
