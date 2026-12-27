package app.hononeko.miru.http

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationBus
import app.hononeko.miru.notification.toWireValues
import io.ktor.sse.ServerSentEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn

private const val NOTIFICATION_FRAME_BUFFER_CAPACITY = 128

/**
 * A per-account notification encoded once as an SSE `user_notification` frame and filtered per
 * connected subscriber by exact [targetAccountId] match.
 */
class UserNotificationFrame(
    val id: String,
    val targetAccountId: String,
    val event: ServerSentEvent,
) {
    fun isVisibleTo(principal: MiruPrincipal): Boolean = targetAccountId == principal.accountId
}

/**
 * Shared SSE encoder and bounded reconnect replay adapter over [UserNotificationBus].
 */
class UserNotificationFrames(
    private val bus: UserNotificationBus,
    scope: CoroutineScope,
) {
    // Eagerly attach to bus.events for the application scope lifetime so the first SSE client
    // cannot miss an event emitted between onSubscription replayFor() and lazy upstream startup.
    val frames: SharedFlow<UserNotificationFrame> =
        bus.events
            .filter { it.deliversInApp }
            .map(::encodeFrame)
            .buffer(NOTIFICATION_FRAME_BUFFER_CAPACITY, BufferOverflow.DROP_OLDEST)
            .shareIn(scope, SharingStarted.Eagerly, replay = 0)

    fun currentCursor(): String = bus.currentCursor()

    fun replayFor(
        principal: MiruPrincipal,
        afterId: String?,
    ): List<UserNotificationFrame> =
        bus
            .recentForAccount(principal.accountId, afterId)
            .filter { it.deliversInApp }
            .map(::encodeFrame)

    private fun encodeFrame(notification: UserNotification): UserNotificationFrame =
        UserNotificationFrame(
            id = notification.id,
            targetAccountId = notification.targetAccountId,
            event =
                ServerSentEvent(
                    data = MiruJson.encodeToString(notification.toEventDto()),
                    event = "user_notification",
                    id = notification.id,
                ),
        )
}

internal fun UserNotification.toEventDto(): UserNotificationEventDto =
    UserNotificationEventDto(
        id = id,
        kind = kind.wireValue,
        severity = severity.wireValue,
        title = title,
        detail = detail,
        dedupeKey = dedupeKey,
        inlineScope = inlineScope,
        actionHref = actionHref,
        actionLabel = actionLabel,
        createdAtMs = createdAtMs,
        channels = channels.toWireValues(),
    )
