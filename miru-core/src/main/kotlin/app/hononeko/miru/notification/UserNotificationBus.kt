package app.hononeko.miru.notification

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

private const val DEFAULT_BUFFER_CAPACITY = 128
private const val DEFAULT_MAX_PER_ACCOUNT = 10
private const val DEFAULT_MAX_TRACKED_ACCOUNTS = 256
private const val DEFAULT_RETENTION_TTL_MS = 120_000L
private const val ACCESS_ORDER_LOAD_FACTOR = 0.75f
private const val BOOT_NONCE_HEX_LENGTH = 8
private val CURSOR_PATTERN = Regex("^[A-Za-z0-9]{1,32}-[0-9]{1,18}$")

/**
 * In-memory, strictly per-account fan-out bus and bounded replay ring buffer for ephemeral
 * user notifications delivered over `/api/v1/streams/events`.
 *
 * Notifications carry monotonic `<bootNonce>-<seq>` IDs so an `EventSource` reconnecting with
 * `Last-Event-ID` (or reloading with `afterNotificationId`) receives missed notifications from
 * within [retentionTtlMs] without requiring database persistence. Cleared on leadership loss.
 */
class UserNotificationBus(
    private val maxPerAccount: Int = DEFAULT_MAX_PER_ACCOUNT,
    private val maxTrackedAccounts: Int = DEFAULT_MAX_TRACKED_ACCOUNTS,
    private val retentionTtlMs: Long = DEFAULT_RETENTION_TTL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val bootNonce: String = UUID.randomUUID().toString().replace("-", "").take(BOOT_NONCE_HEX_LENGTH),
) : UserNotificationEmitter {
    private val sequence = AtomicLong(0L)
    private val lock = Any()
    private val recentByAccount =
        LinkedHashMap<String, ArrayDeque<UserNotification>>(
            maxTrackedAccounts.coerceAtLeast(1),
            ACCESS_ORDER_LOAD_FACTOR,
            true,
        )

    private val _events =
        MutableSharedFlow<UserNotification>(
            extraBufferCapacity = DEFAULT_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    val events: SharedFlow<UserNotification> = _events.asSharedFlow()

    /** Current monotonic cursor `<bootNonce>-<seq>` suitable as an SSE `id:` checkpoint. */
    fun currentCursor(): String = "$bootNonce-${sequence.get()}"

    override fun emit(notification: UserNotification) {
        val preValidated = notification.sanitized(assignedId = "") ?: return
        val nowMs = clock()
        synchronized(lock) {
            val nextId = "$bootNonce-${sequence.incrementAndGet()}"
            val stamped = preValidated.copy(id = nextId)
            // Only retain IN_APP notifications in the SSE replay ring buffer so push/external-only
            // notifications cannot evict unread in-app entries waiting for a reconnecting tab.
            if (stamped.deliversInApp) {
                pruneAccountLocked(stamped.targetAccountId, nowMs)
                val deque = recentByAccount.getOrPut(stamped.targetAccountId) { ArrayDeque() }
                deque.addLast(stamped)
                while (deque.size > maxPerAccount) {
                    deque.removeFirst()
                }
                evictExcessAccountsLocked(nowMs)
            }
            // Emit under lock (non-blocking DROP_OLDEST) so live SSE sequence ordering always matches replay order.
            _events.tryEmit(stamped)
        }
    }

    /**
     * Returns unexpired buffered notifications for [accountId] strictly newer than [afterId].
     * When [afterId] is `null` or blank (fresh tab with no prior cursor), returns an empty list
     * so opening a new tab does not replay stale history.
     */
    fun recentForAccount(
        accountId: String,
        afterId: String?,
    ): List<UserNotification> {
        val cleanAccountId = accountId.trim().takeIf { it.isNotEmpty() } ?: return emptyList()
        val cursor = afterId?.trim()?.takeIf { CURSOR_PATTERN.matches(it) } ?: return emptyList()
        val nowMs = clock()
        val entries =
            synchronized(lock) {
                pruneAccountLocked(cleanAccountId, nowMs)
                recentByAccount[cleanAccountId]?.toList().orEmpty()
            }
        if (entries.isEmpty()) return emptyList()

        val exactIdx = entries.indexOfLast { it.id == cursor }
        if (exactIdx >= 0) {
            return entries.drop(exactIdx + 1)
        }
        val parsedSeq = parseSequenceForCurrentBoot(cursor)
        return if (parsedSeq != null) {
            entries.filter { entry ->
                val entrySeq = parseSequenceForCurrentBoot(entry.id)
                entrySeq != null && entrySeq > parsedSeq
            }
        } else {
            // Different bootNonce (e.g. server restarted during reload): replay unexpired entries
            // and let the client deduplicate against its locally seen notification IDs.
            entries
        }
    }

    /** Clears all retained replay buffers (invoked on leadership loss or shutdown). */
    fun clear() {
        synchronized(lock) {
            recentByAccount.clear()
        }
    }

    private fun parseSequenceForCurrentBoot(cursor: String): Long? {
        val prefix = "$bootNonce-"
        if (!cursor.startsWith(prefix)) return null
        return cursor.substring(prefix.length).toLongOrNull()
    }

    private fun pruneAccountLocked(
        accountId: String,
        nowMs: Long,
    ) {
        val deque = recentByAccount[accountId] ?: return
        while (deque.isNotEmpty() && nowMs - deque.first().createdAtMs >= retentionTtlMs) {
            deque.removeFirst()
        }
        if (deque.isEmpty()) {
            recentByAccount.remove(accountId)
        }
    }

    private fun evictExcessAccountsLocked(nowMs: Long) {
        if (recentByAccount.size <= maxTrackedAccounts) return
        val iterator = recentByAccount.entries.iterator()
        while (iterator.hasNext() && recentByAccount.size > maxTrackedAccounts) {
            val deque = iterator.next().value
            while (deque.isNotEmpty() && nowMs - deque.first().createdAtMs >= retentionTtlMs) {
                deque.removeFirst()
            }
            if (deque.isEmpty() || recentByAccount.size > maxTrackedAccounts) {
                iterator.remove()
            }
        }
    }
}
