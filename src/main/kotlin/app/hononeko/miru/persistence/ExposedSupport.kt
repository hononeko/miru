package app.hononeko.miru.persistence

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.ExpressionWithColumnType
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.transactions.suspend.TransactionContextElement
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.sql.SQLException
import java.util.Collections
import java.util.WeakHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Weak-key registry mapping SQLite write [Database] instances to their [SqliteWritePriorityGate]
 * so top-level write transactions automatically honor [DbWritePriorityContext] without threading
 * the gate through every repository constructor.
 */
internal object SqliteWriteGateRegistry {
    private val gates = Collections.synchronizedMap(WeakHashMap<Database, SqliteWritePriorityGate>())

    fun register(
        database: Database,
        gate: SqliteWritePriorityGate,
    ) {
        gates[database] = gate
    }

    fun unregister(database: Database) {
        gates.remove(database)
    }

    fun forDatabase(database: Database): SqliteWritePriorityGate? = gates[database]
}

/**
 * Weak-key registry mapping Exposed [Database] instances to their [DatabaseTelemetry] sink so
 * top-level writes/reads emit core-write metrics, busy retries, and structured slow-query logs
 * without threading telemetry through every repository constructor.
 */
internal object DatabaseTelemetryRegistry {
    private val sinks = Collections.synchronizedMap(WeakHashMap<Database, DatabaseTelemetry>())

    fun register(
        database: Database,
        telemetry: DatabaseTelemetry,
    ) {
        sinks[database] = telemetry
    }

    fun unregister(database: Database) {
        sinks.remove(database)
    }

    fun forDatabase(database: Database): DatabaseTelemetry? = sinks[database]
}

private const val MAX_SQLITE_BUSY_RETRIES = 2
private const val SQLITE_BUSY_BASE_BACKOFF_MS = 25L
private const val SQLITE_BUSY_ERROR_CODE = 5
private const val SQLITE_LOCKED_ERROR_CODE = 6

internal fun isSqliteBusyException(cause: Throwable?): Boolean {
    var current: Throwable? = cause
    while (current != null) {
        if (current is SQLException) {
            if (current.errorCode == SQLITE_BUSY_ERROR_CODE || current.errorCode == SQLITE_LOCKED_ERROR_CODE) {
                return true
            }
            val msg = current.message.orEmpty()
            if (msg.contains("SQLITE_BUSY", ignoreCase = true) ||
                msg.contains("SQLITE_LOCKED", ignoreCase = true) ||
                msg.contains("database is locked", ignoreCase = true)
            ) {
                return true
            }
        }
        current = current.cause
    }
    return false
}

private suspend fun <T> withWriteGateIfApplicable(
    database: Database,
    isReadOnly: Boolean,
    block: suspend () -> T,
): T {
    if (isReadOnly) return block()
    val gate = SqliteWriteGateRegistry.forDatabase(database) ?: return block()
    val priority = coroutineContext[DbWritePriorityContext]?.priority ?: WritePriority.HIGH
    return gate.withPermit(priority) { block() }
}

/**
 * Lightweight coroutine-scoped transaction boundary.
 *
 * All repository calls executing within [withTransaction] or [withReadTransaction] automatically
 * join the active [JdbcTransaction] via coroutine context propagation instead of opening separate
 * transactions and HikariCP connections per repository call.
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

internal class ActiveDbTransactionContext(
    val transaction: JdbcTransaction,
    val writeDatabase: Database,
    val readDatabase: Database,
    val isReadOnly: Boolean,
    val postCommitHooks: MutableList<() -> Unit> = mutableListOf(),
    @Volatile var rollbackOnly: Boolean = false,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ActiveDbTransactionContext>

    fun addPostCommitHook(action: () -> Unit) {
        synchronized(postCommitHooks) {
            postCommitHooks.add(action)
        }
    }

    fun drainPostCommitHooks(): List<() -> Unit> =
        synchronized(postCommitHooks) {
            val drained = postCommitHooks.toList()
            postCommitHooks.clear()
            drained
        }
}

/**
 * Runs [action] immediately when outside a write transaction, or defers it until strictly after
 * the enclosing write transaction commits and closes its connection.
 *
 * Deferred hooks are skipped on clean [Either.Left] rollbacks, and run conservatively if commit
 * itself fails with an uncertain outcome so in-memory caches never stay stale.
 */
suspend fun runAfterTransactionCommit(action: () -> Unit) {
    val active = coroutineContext[ActiveDbTransactionContext]
    if (active != null && !active.isReadOnly) {
        active.addPostCommitHook(action)
    } else {
        action()
    }
}

/**
 * Exposed-backed [DatabaseTransactionRunner] that propagates an active [JdbcTransaction] across
 * coroutine suspension points using [ActiveDbTransactionContext] and Exposed's
 * [TransactionContextElement].
 *
 * Nested behavior:
 * - [withTransaction] inside an active write transaction for the same [writeDatabase] reuses the
 *   outer transaction via `either { block() }`. Returning [Either.Left] and propagating via `.bind()`
 *   rolls back the outer transaction cleanly; any SQL error inside the transaction marks it
 *   rollback-only so the outer transaction will always roll back even if the error is caught.
 * - [withReadTransaction] inside an active write or read transaction for the same handle reuses the
 *   outer transaction (reads inside a write transaction observe uncommitted writes without checking
 *   out a second connection).
 * - [withTransaction] inside an active read-only transaction returns [MiruError.PersistenceError].
 */
class ExposedTransactionRunner(
    private val writeDatabase: Database,
    private val readDatabase: Database = writeDatabase,
) : DatabaseTransactionRunner {
    constructor(handle: DatabaseHandle) : this(
        writeDatabase = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun <T> withTransaction(
        operation: String,
        block: suspend Raise<MiruError>.() -> T,
    ): Either<MiruError, T> {
        val active = coroutineContext[ActiveDbTransactionContext]
        if (active != null && active.writeDatabase === writeDatabase) {
            if (active.isReadOnly) {
                return Either.Left(
                    MiruError.PersistenceError(
                        operation = operation,
                        message = "Cannot start write transaction inside a read-only transaction",
                    ),
                )
            }
            return either { block() }
        }
        return runTopLevelTransaction(
            targetDb = writeDatabase,
            isReadOnly = false,
            operation = operation,
            block = block,
        )
    }

    override suspend fun <T> withReadTransaction(
        operation: String,
        block: suspend Raise<MiruError>.() -> T,
    ): Either<MiruError, T> {
        val active = coroutineContext[ActiveDbTransactionContext]
        if (active != null && (active.readDatabase === readDatabase || active.writeDatabase === writeDatabase)) {
            return either { block() }
        }
        return runTopLevelTransaction(
            targetDb = readDatabase,
            isReadOnly = true,
            operation = operation,
            block = block,
        )
    }

    @OptIn(InternalApi::class)
    @Suppress("CyclomaticComplexMethod")
    private suspend fun <T> runTopLevelTransaction(
        targetDb: Database,
        isReadOnly: Boolean,
        operation: String,
        block: suspend Raise<MiruError>.() -> T,
    ): Either<MiruError, T> {
        var postCommitHooks: List<() -> Unit> = emptyList()
        var shouldRunHooks = false
        val startNanos = System.nanoTime()

        try {
            return withWriteGateIfApplicable(database = targetDb, isReadOnly = isReadOnly) {
                withContext(Dispatchers.IO) {
                    val tx =
                        openTransaction(targetDb = targetDb, isReadOnly = isReadOnly, operation = operation).fold(
                            ifLeft = { return@withContext Either.Left(it) },
                            ifRight = { it },
                        )

                    val activeCtx =
                        ActiveDbTransactionContext(
                            transaction = tx,
                            writeDatabase = writeDatabase,
                            readDatabase = readDatabase,
                            isReadOnly = isReadOnly,
                        )

                    try {
                        withContext(activeCtx + TransactionContextElement(tx)) {
                            when (val outcome = either { block() }) {
                                is Either.Right -> {
                                    if (!isReadOnly && activeCtx.rollbackOnly) {
                                        tx.rollback()
                                        Either.Left(
                                            MiruError.PersistenceError(
                                                operation = operation,
                                                message = "Transaction marked rollback-only after database error",
                                            ),
                                        )
                                    } else {
                                        try {
                                            tx.commit()
                                            shouldRunHooks = true
                                            outcome
                                        } catch (ex: Throwable) {
                                            // Commit outcome may be uncertain; conservatively run invalidation hooks.
                                            shouldRunHooks = true
                                            throw ex
                                        }
                                    }
                                }

                                is Either.Left -> {
                                    tx.rollback()
                                    outcome
                                }
                            }
                        }
                    } catch (ex: CancellationException) {
                        runCatching { tx.rollback() }
                        throw ex
                    } catch (ex: ExposedSQLException) {
                        runCatching { tx.rollback() }
                        persistenceError(operation, ex)
                    } catch (ex: SQLException) {
                        runCatching { tx.rollback() }
                        persistenceError(operation, ex)
                    } catch (ex: IllegalStateException) {
                        runCatching { tx.rollback() }
                        persistenceError(operation, ex)
                    } catch (ex: Throwable) {
                        runCatching { tx.rollback() }
                        throw ex
                    } finally {
                        postCommitHooks = activeCtx.drainPostCommitHooks()
                        runCatching { tx.closeExecutedStatements() }
                        runCatching { tx.close() }
                    }
                }
            }
        } finally {
            val elapsedNanos = (System.nanoTime() - startNanos).coerceAtLeast(0L)
            DatabaseTelemetryRegistry.forDatabase(targetDb)?.recordDatabaseOperation(
                operation = operation,
                isReadOnly = isReadOnly,
                durationNanos = elapsedNanos,
            )
            if (shouldRunHooks && postCommitHooks.isNotEmpty()) {
                runPostCommitHooks(postCommitHooks)
            }
        }
    }

    private fun openTransaction(
        targetDb: Database,
        isReadOnly: Boolean,
        operation: String,
    ): Either<MiruError.PersistenceError, JdbcTransaction> =
        try {
            val tm = TransactionManager.managerFor(targetDb)
            // sqlite-jdbc forbids Connection.setReadOnly(true) after a connection is opened; SQLite read-only
            // enforcement comes from ActiveDbTransactionContext.isReadOnly plus PRAGMA query_only=ON on the WAL reader pool.
            val jdbcReadOnly = isReadOnly && targetDb.dialect !is SQLiteDialect
            Either.Right(
                tm.newTransaction(
                    isolation = tm.defaultIsolationLevel,
                    readOnly = jdbcReadOnly,
                ),
            )
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: ExposedSQLException) {
            persistenceError(operation, ex)
        } catch (ex: SQLException) {
            persistenceError(operation, ex)
        } catch (ex: IllegalStateException) {
            persistenceError(operation, ex)
        }

    private fun runPostCommitHooks(hooks: List<() -> Unit>) {
        var firstError: Throwable? = null
        for (hook in hooks) {
            try {
                hook()
            } catch (ex: Throwable) {
                if (firstError == null) {
                    firstError = ex
                } else {
                    firstError.addSuppressed(ex)
                }
            }
        }
        if (firstError != null) {
            throw firstError
        }
    }
}

suspend fun <T> Database.exposedReadQuery(
    operation: String,
    block: JdbcTransaction.() -> T,
): Either<MiruError.PersistenceError, T> {
    val active = coroutineContext[ActiveDbTransactionContext]
    if (active != null && (this === active.readDatabase || this === active.writeDatabase)) {
        return runInActiveTransaction(active = active, operation = operation, block = block)
    }
    return runStandaloneTransaction(database = this, isReadOnly = true, operation = operation, block = block)
}

suspend fun <T> Database.exposedQuery(
    operation: String,
    block: JdbcTransaction.() -> T,
): Either<MiruError.PersistenceError, T> {
    val active = coroutineContext[ActiveDbTransactionContext]
    if (active != null && this === active.writeDatabase) {
        if (active.isReadOnly) {
            return Either.Left(
                MiruError.PersistenceError(
                    operation = operation,
                    message = "Cannot execute write operation '$operation' inside a read-only transaction",
                ),
            )
        }
        return runInActiveTransaction(active = active, operation = operation, block = block)
    }
    return runStandaloneTransaction(database = this, isReadOnly = false, operation = operation, block = block)
}

private suspend fun <T> runInActiveTransaction(
    active: ActiveDbTransactionContext,
    operation: String,
    block: JdbcTransaction.() -> T,
): Either<MiruError.PersistenceError, T> =
    withContext(Dispatchers.IO) {
        try {
            Either.Right(active.transaction.block())
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: ExposedSQLException) {
            active.rollbackOnly = true
            persistenceError(operation, ex)
        } catch (ex: SQLException) {
            active.rollbackOnly = true
            persistenceError(operation, ex)
        } catch (ex: IllegalStateException) {
            active.rollbackOnly = true
            persistenceError(operation, ex)
        }
    }

private suspend fun <T> runStandaloneTransaction(
    database: Database,
    isReadOnly: Boolean,
    operation: String,
    block: JdbcTransaction.() -> T,
): Either<MiruError.PersistenceError, T> {
    val startNanos = System.nanoTime()
    val telemetry = DatabaseTelemetryRegistry.forDatabase(database)
    val canRetryBusy = !isReadOnly && database.dialect is SQLiteDialect
    var attempt = 0
    try {
        while (true) {
            val result =
                withWriteGateIfApplicable(database = database, isReadOnly = isReadOnly) {
                    withContext(Dispatchers.IO) {
                        try {
                            Either.Right(transaction(db = database) { block() })
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: ExposedSQLException) {
                            persistenceError(operation, ex)
                        } catch (ex: SQLException) {
                            persistenceError(operation, ex)
                        } catch (ex: IllegalStateException) {
                            persistenceError(operation, ex)
                        }
                    }
                }
            val busyCause = (result as? Either.Left)?.value?.cause
            val shouldRetryBusy = canRetryBusy && attempt < MAX_SQLITE_BUSY_RETRIES && isSqliteBusyException(busyCause)
            if (shouldRetryBusy) {
                attempt++
                telemetry?.recordBusyRetry()
                delay(SQLITE_BUSY_BASE_BACKOFF_MS * attempt)
                continue
            }
            return result
        }
    } finally {
        val elapsedNanos = (System.nanoTime() - startNanos).coerceAtLeast(0L)
        telemetry?.recordDatabaseOperation(
            operation = operation,
            isReadOnly = isReadOnly,
            durationNanos = elapsedNanos,
        )
    }
}

private fun persistenceError(
    operation: String,
    cause: Throwable,
): Either.Left<MiruError.PersistenceError> =
    Either.Left(
        MiruError.PersistenceError(
            operation = operation,
            message = sanitizeDatabaseErrorMessage(cause.message, operation),
            cause = cause,
        ),
    )

fun escapeLikePattern(raw: String): String =
    buildString(raw.length) {
        for (ch in raw) {
            if (ch == '\\' || ch == '%' || ch == '_') {
                append('\\')
            }
            append(ch)
        }
    }

/** SQL `COUNT(*)` expression so SQLite and PostgreSQL can satisfy grouped counts from covering indexes. */
internal object SqlCountAll : ExpressionWithColumnType<Long>() {
    override val columnType: org.jetbrains.exposed.v1.core.IColumnType<Long> = LongColumnType()

    override fun toQueryBuilder(queryBuilder: QueryBuilder) {
        queryBuilder.append("COUNT(*)")
    }
}

private const val POSTGRES_UNIQUE_VIOLATION_SQLSTATE = "23505"
private const val SQLITE_CONSTRAINT_SQLSTATE = "19"

/**
 * Returns `true` when [cause] (or any exception in its cause chain) represents a SQLite or
 * PostgreSQL unique-constraint violation.
 */
fun isUniqueConstraintViolation(cause: Throwable?): Boolean {
    var current: Throwable? = cause
    while (current != null) {
        if (current is SQLException) {
            if (current.sqlState == POSTGRES_UNIQUE_VIOLATION_SQLSTATE) return true
            val msg = current.message.orEmpty()
            val sqliteUnique = current.sqlState == SQLITE_CONSTRAINT_SQLSTATE && msg.contains("UNIQUE", ignoreCase = true)
            if (sqliteUnique || msg.contains("UNIQUE constraint failed", ignoreCase = true)) {
                return true
            }
        }
        current = current.cause
    }
    return false
}

private fun sanitizeDatabaseErrorMessage(
    message: String?,
    operation: String,
): String {
    val raw = message ?: "Database operation '$operation' failed"
    return raw.replace(Regex("""(?i)(password=)[^&\s;]+"""), "$1***")
}
