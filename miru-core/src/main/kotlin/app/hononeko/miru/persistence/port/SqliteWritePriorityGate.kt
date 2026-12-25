package app.hononeko.miru.persistence.port

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Write priority class for SQLite single-writer admission control.
 *
 * - [HIGH]: Latency-sensitive live core writes (`SessionStateEngine`, auth/admin API mutations).
 * - [BACKGROUND]: Bulk background batches (`HistoryBatchImportSink`, `stats_rollup_maintenance`,
 *   `library_deep_scan`, `library_metadata_enrich`, SQLite WAL checkpoints / planner maintenance).
 */
enum class WritePriority {
    HIGH,
    BACKGROUND,
}

/** Coroutine context element tagging SQLite write operations with an explicit [WritePriority]. */
class DbWritePriorityContext(
    val priority: WritePriority,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<DbWritePriorityContext>
}

/**
 * Marks all SQLite write transactions launched within [block] as [WritePriority.BACKGROUND] so
 * live high-priority core writes preempt queued background chunks.
 */
suspend fun <T> withBackgroundWritePriority(block: suspend () -> T): T =
    withContext(DbWritePriorityContext(WritePriority.BACKGROUND)) { block() }

/**
 * Fair, cancellation-safe coroutine admission gate for SQLite's single writer connection.
 *
 * Ensures that whenever a [WritePriority.HIGH] live write arrives while a [WritePriority.BACKGROUND]
 * batch holds the writer, the high-priority write is admitted next before any subsequent queued
 * background chunk.
 */
class SqliteWritePriorityGate(
    @Volatile var onWaitRecorded: ((WritePriority, Long) -> Unit)? = null,
) {
    private val lock = Any()
    private var writerActive = false
    private val highWaiters = ArrayDeque<CompletableDeferred<Unit>>()
    private val backgroundWaiters = ArrayDeque<CompletableDeferred<Unit>>()

    fun hasWaitingHighPriorityWrites(): Boolean = synchronized(lock) { highWaiters.isNotEmpty() }

    suspend fun yieldIfHighPriorityWaiting() {
        if (hasWaitingHighPriorityWrites()) {
            yield()
        }
    }

    suspend fun <T> withPermit(
        priority: WritePriority = WritePriority.HIGH,
        block: suspend () -> T,
    ): T {
        val waitStartNanos = System.nanoTime()
        acquire(priority)
        val waitNanos = (System.nanoTime() - waitStartNanos).coerceAtLeast(0L)
        onWaitRecorded?.invoke(priority, waitNanos)
        return try {
            block()
        } finally {
            release()
        }
    }

    private suspend fun acquire(priority: WritePriority) {
        val waiter: CompletableDeferred<Unit>? =
            synchronized(lock) {
                if (!writerActive && (priority == WritePriority.HIGH || highWaiters.isEmpty())) {
                    writerActive = true
                    null
                } else {
                    CompletableDeferred<Unit>().also { deferred ->
                        if (priority == WritePriority.HIGH) {
                            highWaiters.addLast(deferred)
                        } else {
                            backgroundWaiters.addLast(deferred)
                        }
                    }
                }
            }
        if (waiter == null) return
        try {
            waiter.await()
        } catch (ex: Throwable) {
            val transferredToUs =
                synchronized(lock) {
                    val removed =
                        if (priority == WritePriority.HIGH) {
                            highWaiters.remove(waiter)
                        } else {
                            backgroundWaiters.remove(waiter)
                        }
                    !removed && waiter.isCompleted
                }
            if (transferredToUs) {
                release()
            }
            throw ex
        }
    }

    private fun release() {
        synchronized(lock) {
            while (true) {
                val next =
                    when {
                        highWaiters.isNotEmpty() -> highWaiters.removeFirst()
                        backgroundWaiters.isNotEmpty() -> backgroundWaiters.removeFirst()
                        else -> null
                    }
                if (next == null) {
                    writerActive = false
                    return
                }
                if (next.complete(Unit)) {
                    return
                }
            }
        }
    }
}
