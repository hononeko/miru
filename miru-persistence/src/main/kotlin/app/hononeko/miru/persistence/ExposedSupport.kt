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
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.slf4j.LoggerFactory
import java.sql.SQLException
import java.util.Collections
import java.util.WeakHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import app.hononeko.miru.persistence.port.DatabaseTelemetry
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.port.DbWritePriorityContext
import app.hononeko.miru.persistence.port.PostCommitCoroutineContext
import app.hononeko.miru.persistence.port.PostCommitHookRegistry
import app.hononeko.miru.persistence.port.SqliteWritePriorityGate
import app.hononeko.miru.persistence.port.WritePriority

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
private val transactionLogger = LoggerFactory.getLogger(ExposedTransactionRunner::class.java)

fun isSqliteBusyException(cause: Throwable?): Boolean {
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

class ActiveDbTransactionContext(
    val transaction: JdbcTransaction,
    val writeDatabase: Database,
    val readDatabase: Database,
    override val isReadOnly: Boolean,
    val postCommitHooks: MutableList<() -> Unit> = mutableListOf(),
    @Volatile var rollbackOnly: Boolean = false,
    @Volatile var rollbackCause: Throwable? = null,
) : AbstractCoroutineContextElement(Key),
    PostCommitHookRegistry {
    companion object Key : CoroutineContext.Key<ActiveDbTransactionContext>

    override fun addPostCommitHook(action: () -> Unit) {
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
 * Exposed-backed [DatabaseTransactionRunner] that propagates an active [JdbcTransaction] across
 * coroutine suspension points using [ActiveDbTransactionContext] and Exposed's
 * [TransactionContextElement].
 *
 * Nested behavior:
 * - [withTransaction] inside an active write transaction for the same [writeDatabase] reuses the
 *   outer transaction via `either { block() }`. Any [Either.Left] returned from a nested write
 *   transaction or any SQL error marks the enclosing transaction `rollbackOnly = true` so the outer
 *   transaction always rolls back even if the caller forgets to `.bind()` or swallows the error.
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
            return either { block() }.also { outcome ->
                if (outcome.isLeft()) {
                    active.rollbackOnly = true
                }
            }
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

    private data class TopLevelAttemptOutcome<T>(
        val result: Either<MiruError, T>,
        val postCommitHooks: List<() -> Unit>,
        val shouldRunHooks: Boolean,
        val retryableBusyCause: Throwable? = null,
    )

    private suspend fun <T> runTopLevelTransaction(
        targetDb: Database,
        isReadOnly: Boolean,
        operation: String,
        block: suspend Raise<MiruError>.() -> T,
    ): Either<MiruError, T> {
        val telemetry = DatabaseTelemetryRegistry.forDatabase(targetDb)
        val canRetryBusy = !isReadOnly && SqlDialectOps.forDatabase(targetDb).retriesTransientBusyErrors
        var attempt = 0
        var totalExecNanos = 0L
        var executed = false
        var finalHooks: List<() -> Unit> = emptyList()
        var shouldRunHooks = false

        try {
            while (true) {
                val canRetryThisAttempt = canRetryBusy && attempt < MAX_SQLITE_BUSY_RETRIES
                val attemptOutcome =
                    withWriteGateIfApplicable(database = targetDb, isReadOnly = isReadOnly) {
                        val attemptStartNanos = System.nanoTime()
                        executed = true
                        try {
                            executeTopLevelAttempt(
                                targetDb = targetDb,
                                isReadOnly = isReadOnly,
                                operation = operation,
                                canRetryBusy = canRetryThisAttempt,
                                block = block,
                            )
                        } finally {
                            totalExecNanos += (System.nanoTime() - attemptStartNanos).coerceAtLeast(0L)
                        }
                    }

                val isBusyFailure = canRetryBusy && isSqliteBusyException(attemptOutcome.retryableBusyCause)
                if (isBusyFailure) {
                    withContext(Dispatchers.IO) { resetPoisonedSqliteConnectionAfterBusy(targetDb) }
                    if (canRetryThisAttempt) {
                        attempt++
                        telemetry?.recordBusyRetry()
                        delay(SQLITE_BUSY_BASE_BACKOFF_MS * attempt)
                        continue
                    }
                }

                finalHooks = attemptOutcome.postCommitHooks
                shouldRunHooks = attemptOutcome.shouldRunHooks
                return attemptOutcome.result
            }
        } finally {
            if (executed) {
                telemetry?.recordDatabaseOperation(
                    operation = operation,
                    isReadOnly = isReadOnly,
                    durationNanos = totalExecNanos,
                )
            }
            if (shouldRunHooks && finalHooks.isNotEmpty()) {
                runPostCommitHooks(operation, finalHooks)
            }
        }
    }

    @OptIn(InternalApi::class)
    @Suppress("CyclomaticComplexMethod")
    private suspend fun <T> executeTopLevelAttempt(
        targetDb: Database,
        isReadOnly: Boolean,
        operation: String,
        canRetryBusy: Boolean,
        block: suspend Raise<MiruError>.() -> T,
    ): TopLevelAttemptOutcome<T> =
        withContext(Dispatchers.IO) {
            val tx =
                openTransaction(targetDb = targetDb, isReadOnly = isReadOnly, operation = operation).fold(
                    ifLeft = { err ->
                        return@withContext TopLevelAttemptOutcome(
                            result = Either.Left(err),
                            postCommitHooks = emptyList(),
                            shouldRunHooks = false,
                            retryableBusyCause = err.cause,
                        )
                    },
                    ifRight = { it },
                )

            val activeCtx =
                ActiveDbTransactionContext(
                    transaction = tx,
                    writeDatabase = writeDatabase,
                    readDatabase = readDatabase,
                    isReadOnly = isReadOnly,
                )
            var shouldRunHooks = false
            var retryableBusyCause: Throwable? = null
            var result: Either<MiruError, T>? = null

            try {
                result =
                    withContext(activeCtx + PostCommitCoroutineContext(activeCtx) + TransactionContextElement(tx)) {
                        when (val outcome = either { block() }) {
                            is Either.Right -> {
                                if (!isReadOnly && activeCtx.rollbackOnly) {
                                    rollbackSafely(tx)
                                    val rollbackCause = activeCtx.rollbackCause
                                    retryableBusyCause = rollbackCause
                                    Either.Left(
                                        MiruError.PersistenceError(
                                            operation = operation,
                                            message = "Transaction marked rollback-only after database error",
                                            cause = rollbackCause,
                                        ),
                                    )
                                } else {
                                    try {
                                        tx.commit()
                                        shouldRunHooks = true
                                        outcome
                                    } catch (ex: Throwable) {
                                        if (!(canRetryBusy && isSqliteBusyException(ex))) {
                                            // Commit outcome may be uncertain; conservatively run invalidation hooks.
                                            shouldRunHooks = true
                                        }
                                        throw ex
                                    }
                                }
                            }

                            is Either.Left -> {
                                rollbackSafely(tx)
                                val leftCause = (outcome.value as? MiruError.PersistenceError)?.cause
                                retryableBusyCause =
                                    when {
                                        isSqliteBusyException(leftCause) -> leftCause
                                        activeCtx.rollbackOnly -> activeCtx.rollbackCause
                                        else -> leftCause
                                    }
                                outcome
                            }
                        }
                    }
            } catch (ex: CancellationException) {
                rollbackSafely(tx)
                throw ex
            } catch (ex: ExposedSQLException) {
                rollbackSafely(tx)
                retryableBusyCause = ex
                result = persistenceError(operation, ex)
            } catch (ex: SQLException) {
                rollbackSafely(tx)
                retryableBusyCause = ex
                result = persistenceError(operation, ex)
            } catch (ex: IllegalStateException) {
                rollbackSafely(tx)
                retryableBusyCause = ex
                result = persistenceError(operation, ex)
            } catch (ex: Throwable) {
                rollbackSafely(tx)
                val drainedOnThrow = activeCtx.drainPostCommitHooks()
                if (shouldRunHooks && drainedOnThrow.isNotEmpty()) {
                    runPostCommitHooks(operation, drainedOnThrow)
                }
                throw ex
            } finally {
                Either.catch { tx.closeExecutedStatements() }.fold(ifLeft = {}, ifRight = {})
                Either.catch { tx.close() }.fold(ifLeft = {}, ifRight = {})
            }

            val drainedHooks = activeCtx.drainPostCommitHooks()
            TopLevelAttemptOutcome(
                result = checkNotNull(result),
                postCommitHooks = if (shouldRunHooks) drainedHooks else emptyList(),
                shouldRunHooks = shouldRunHooks,
                retryableBusyCause = retryableBusyCause,
            )
        }

    private fun rollbackSafely(tx: JdbcTransaction) {
        Either.catch { tx.rollback() }.fold(ifLeft = {}, ifRight = {})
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
            val jdbcReadOnly = isReadOnly && SqlDialectOps.forDatabase(targetDb).supportsJdbcReadOnly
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

    private fun runPostCommitHooks(
        operation: String,
        hooks: List<() -> Unit>,
    ) {
        var cancellation: CancellationException? = null
        for (hook in hooks) {
            try {
                hook()
            } catch (ex: CancellationException) {
                if (cancellation == null) {
                    cancellation = ex
                } else {
                    cancellation.addSuppressed(ex)
                }
            } catch (ex: Throwable) {
                transactionLogger.error(
                    "Post-commit hook failed after transaction '{}' committed; continuing remaining hooks",
                    operation,
                    ex,
                )
            }
        }
        if (cancellation != null) {
            throw cancellation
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
            if (active.rollbackCause == null) active.rollbackCause = ex
            persistenceError(operation, ex)
        } catch (ex: SQLException) {
            active.rollbackOnly = true
            if (active.rollbackCause == null) active.rollbackCause = ex
            persistenceError(operation, ex)
        } catch (ex: IllegalStateException) {
            active.rollbackOnly = true
            if (active.rollbackCause == null) active.rollbackCause = ex
            persistenceError(operation, ex)
        }
    }

private suspend fun <T> runStandaloneTransaction(
    database: Database,
    isReadOnly: Boolean,
    operation: String,
    block: JdbcTransaction.() -> T,
): Either<MiruError.PersistenceError, T> {
    val telemetry = DatabaseTelemetryRegistry.forDatabase(database)
    val canRetryBusy = !isReadOnly && SqlDialectOps.forDatabase(database).retriesTransientBusyErrors
    var attempt = 0
    var totalExecNanos = 0L
    var executed = false
    try {
        while (true) {
            val result =
                withWriteGateIfApplicable(database = database, isReadOnly = isReadOnly) {
                    val attemptStartNanos = System.nanoTime()
                    executed = true
                    try {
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
                    } finally {
                        totalExecNanos += (System.nanoTime() - attemptStartNanos).coerceAtLeast(0L)
                    }
                }
            val busyCause = (result as? Either.Left)?.value?.cause
            if (canRetryBusy && isSqliteBusyException(busyCause)) {
                withContext(Dispatchers.IO) { resetPoisonedSqliteConnectionAfterBusy(database) }
                if (attempt < MAX_SQLITE_BUSY_RETRIES) {
                    attempt++
                    telemetry?.recordBusyRetry()
                    delay(SQLITE_BUSY_BASE_BACKOFF_MS * attempt)
                    continue
                }
            }
            return result
        }
    } finally {
        if (executed) {
            telemetry?.recordDatabaseOperation(
                operation = operation,
                isReadOnly = isReadOnly,
                durationNanos = totalExecNanos,
            )
        }
    }
}

private fun resetPoisonedSqliteConnectionAfterBusy(database: Database) {
    // sqlite-jdbc with transaction_mode=IMMEDIATE flips connectionConfig.autoCommit=false BEFORE
    // executing BEGIN IMMEDIATE. If BEGIN IMMEDIATE throws SQLITE_BUSY, HikariProxyConnection
    // never marks autoCommit dirty, returning the connection to the pool with raw.autoCommit=false
    // and no active SQLite transaction. Flipping raw.autoCommit=true restores the flag in sync.
    Either.catch {
        val exposedConn = database.connector()
        try {
            val jdbc = exposedConn.connection as java.sql.Connection
            val raw =
                if (jdbc.isWrapperFor(java.sql.Connection::class.java)) {
                    jdbc.unwrap(java.sql.Connection::class.java)
                } else {
                    jdbc
                }
            if (!raw.autoCommit) {
                Either.catch { raw.autoCommit = true }.fold(ifLeft = {}, ifRight = {})
            }
        } finally {
            Either.catch { exposedConn.close() }.fold(ifLeft = {}, ifRight = {})
        }
    }.fold(ifLeft = {}, ifRight = {})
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
            isUniqueViolation = isUniqueConstraintViolation(cause),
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
