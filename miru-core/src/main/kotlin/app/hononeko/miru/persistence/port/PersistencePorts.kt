package app.hononeko.miru.persistence.port

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

enum class DatabaseDialect {
    SQLITE,
    POSTGRES,
}

/**
 * Lightweight coroutine-scoped transaction boundary.
 *
 * All repository calls executing within [withTransaction] or [withReadTransaction] automatically
 * join the active transaction via coroutine context propagation instead of opening separate
 * transactions and connections per repository call.
 */
interface DatabaseTransactionRunner {
    suspend fun <T> withTransaction(
        operation: String = "transaction",
        block: suspend Raise<MiruError>.() -> T,
    ): Either<MiruError, T>

    suspend fun <T> withReadTransaction(
        operation: String = "read_transaction",
        block: suspend Raise<MiruError>.() -> T,
    ): Either<MiruError, T>

    companion object {
        val Noop: DatabaseTransactionRunner =
            object : DatabaseTransactionRunner {
                override suspend fun <T> withTransaction(
                    operation: String,
                    block: suspend Raise<MiruError>.() -> T,
                ): Either<MiruError, T> = either { block() }

                override suspend fun <T> withReadTransaction(
                    operation: String,
                    block: suspend Raise<MiruError>.() -> T,
                ): Either<MiruError, T> = either { block() }
            }
    }
}

/**
 * Coroutine-context hook registry attached by write transactions so framework-agnostic callers
 * (such as cache invalidators) can defer side effects until strictly after commit.
 */
interface PostCommitHookRegistry {
    val isReadOnly: Boolean

    fun addPostCommitHook(action: () -> Unit)
}

class PostCommitCoroutineContext(
    val registry: PostCommitHookRegistry,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PostCommitCoroutineContext>
}

/**
 * Returns `true` when executing inside an active write transaction (`isReadOnly == false`).
 *
 * Caching decorators must bypass in-memory caches and single-flight coalescing inside an active
 * write transaction so callers observe their own uncommitted writes and rolled-back transactions
 * can never poison shared caches.
 */
suspend fun isInActiveWriteTransaction(): Boolean =
    coroutineContext[PostCommitCoroutineContext]?.registry?.isReadOnly == false

/**
 * Runs [action] immediately when outside a write transaction, or defers it until strictly after
 * the enclosing write transaction commits and closes its connection.
 *
 * Deferred hooks are skipped on clean [Either.Left] rollbacks, and run conservatively if commit
 * itself fails with an uncertain outcome so in-memory caches never stay stale.
 */
suspend fun runAfterTransactionCommit(action: () -> Unit) {
    val registry = coroutineContext[PostCommitCoroutineContext]?.registry
    if (registry != null && !registry.isReadOnly) {
        registry.addPostCommitHook(action)
    } else {
        action()
    }
}

/**
 * Returns `true` when [error] represents a SQLite or PostgreSQL unique-constraint violation.
 *
 * Checks [MiruError.PersistenceError.isUniqueViolation] (populated at the JDBC boundary) and falls
 * back to message inspection on the cause chain for synthetic test doubles without `java.sql`.
 */
fun isUniqueConstraintError(error: MiruError.PersistenceError): Boolean {
    if (error.isUniqueViolation) return true
    var current: Throwable? = error.cause
    while (current != null) {
        val msg = current.message.orEmpty()
        if (
            msg.contains("UNIQUE constraint failed", ignoreCase = true) ||
            msg.contains("duplicate key value violates unique constraint", ignoreCase = true)
        ) {
            return true
        }
        current = current.cause
    }
    return false
}
