package app.hononeko.miru.persistence

import app.hononeko.miru.auth.AuthCacheInvalidationCodec
import app.hononeko.miru.auth.AuthCacheInvalidationMessage
import app.hononeko.miru.persistence.port.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.Query
import java.sql.Connection
import java.sql.PreparedStatement

private const val MILLIS_PER_UTC_HOUR = 3_600_000L
private const val MILLIS_PER_UTC_DAY = 86_400_000L

/**
 * Encapsulates SQLite vs PostgreSQL SQL dialect fragments and JDBC parameter conversions so query
 * builders across `:miru-persistence` share one tested source of truth without scattering
 * `if (isPostgres)` branches.
 */
@Suppress("TooManyFunctions")
internal class SqlDialectOps private constructor(
    val dialect: DatabaseDialect,
) {
    val isPostgres: Boolean = dialect == DatabaseDialect.POSTGRES
    val isSqlite: Boolean = dialect == DatabaseDialect.SQLITE

    /**
     * `true` when the JDBC driver permits toggling `Connection.setReadOnly(true)` on an open connection
     * (PostgreSQL). `sqlite-jdbc` forbids it after open, relying on `PRAGMA query_only = ON` instead.
     */
    val supportsJdbcReadOnly: Boolean = isPostgres

    /** `true` when single-writer lock contention (`SQLITE_BUSY` / `SQLITE_LOCKED`) warrants bounded retry. */
    val retriesTransientBusyErrors: Boolean = isSqlite

    /** `true` when FTS5 trigram tables accelerate history substring searches (SQLite vs PG `pg_trgm`). */
    val supportsFts5TrigramSearch: Boolean = isSqlite

    /** `true` when array parameters (`ANY(?::text[])`, `UNNEST`, `CROSS JOIN LATERAL`) are supported natively. */
    val supportsArrayUnnest: Boolean = isPostgres

    /** Suffix appended to integer aggregate expressions (e.g. `COUNT(*)$bigintCastSuffix`) for PG bigint typing. */
    val bigintCastSuffix: String = if (isPostgres) "::bigint" else ""

    val trueLiteral: String = booleanLiteral(true)
    val falseLiteral: String = booleanLiteral(false)

    fun booleanLiteral(value: Boolean): String =
        when {
            isPostgres && value -> "TRUE"
            isPostgres -> "FALSE"
            value -> "1"
            else -> "0"
        }

    fun greatest(vararg exprs: String): String {
        require(exprs.size >= 2) { "greatest() requires at least 2 expressions" }
        val fn = if (isPostgres) "GREATEST" else "MAX"
        return "$fn(${exprs.joinToString(", ")})"
    }

    fun least(vararg exprs: String): String {
        require(exprs.size >= 2) { "least() requires at least 2 expressions" }
        val fn = if (isPostgres) "LEAST" else "MIN"
        return "$fn(${exprs.joinToString(", ")})"
    }

    fun castBigInt(expr: String): String =
        if (isPostgres) "($expr)::bigint" else "CAST($expr AS INTEGER)"

    fun castDouble(expr: String): String =
        if (isPostgres) "($expr)::double precision" else "CAST($expr AS REAL)"

    /** Rounds a non-negative `completion_percent` double to basis points, matching Kotlin `(x * 100.0).roundToLong()`. */
    fun completionPercentBpExpr(columnExpr: String): String =
        if (isPostgres) {
            "CAST(FLOOR(($columnExpr) * 100.0 + 0.5) AS BIGINT)"
        } else {
            "CAST(ROUND(($columnExpr) * 100.0) AS INTEGER)"
        }

    /** Computes clamped `[0, 10000]` watch ratio basis points per play row, matching `watchRatioToBp(...)`. */
    fun watchRatioBpExpr(
        watchedSecExpr: String,
        durationMsExpr: String,
        isWatchedExpr: String,
    ): String {
        val rawRatio =
            if (isPostgres) {
                "CAST(FLOOR(((($watchedSecExpr)::double precision * 1000.0) / " +
                    "($durationMsExpr)::double precision) * 10000.0 + 0.5) AS BIGINT)"
            } else {
                "CAST(ROUND(((($watchedSecExpr) * 1000.0) / ($durationMsExpr)) * 10000.0) AS INTEGER)"
            }
        val clamped = least("10000", greatest("0", rawRatio))
        return "CASE WHEN ($durationMsExpr) > 0 AND ($watchedSecExpr) > 0 THEN $clamped " +
            "WHEN ($isWatchedExpr) = $trueLiteral THEN 10000 ELSE 0 END"
    }

    fun epochMs(expr: String): String = castBigInt(expr)

    /** Exact 64-bit floor-divided UTC hour bucket (`Math.floorDiv(epochMs, 3_600_000)`). */
    fun utcHourBucket(epochMsExpr: String): String = floorDivSql(epochMsExpr, MILLIS_PER_UTC_HOUR)

    /** Exact 64-bit floor-divided UTC day bucket (`Math.floorDiv(epochMs, 86_400_000)`). */
    fun utcDayBucket(epochMsExpr: String): String = floorDivSql(epochMsExpr, MILLIS_PER_UTC_DAY)

    /** Zero-based UTC month index (`year * 12 + (month - 1)`), matching `StatsRollupSupport.utcMonth`. */
    fun utcMonthBucket(epochMsExpr: String): String =
        if (isPostgres) {
            "(EXTRACT(YEAR FROM to_timestamp(($epochMsExpr) / 1000.0) AT TIME ZONE 'UTC')::int * 12 + " +
                "EXTRACT(MONTH FROM to_timestamp(($epochMsExpr) / 1000.0) AT TIME ZONE 'UTC')::int - 1)"
        } else {
            "(CAST(strftime('%Y', ($epochMsExpr) / 1000, 'unixepoch') AS INTEGER) * 12 + " +
                "CAST(strftime('%m', ($epochMsExpr) / 1000, 'unixepoch') AS INTEGER) - 1)"
        }

    /** Four-digit UTC calendar year (`EXTRACT(YEAR ...)` / `strftime('%Y', ...)`). */
    fun utcYearBucket(epochMsExpr: String): String =
        if (isPostgres) {
            "EXTRACT(YEAR FROM to_timestamp(($epochMsExpr) / 1000.0) AT TIME ZONE 'UTC')::int"
        } else {
            "CAST(strftime('%Y', ($epochMsExpr) / 1000, 'unixepoch') AS INTEGER)"
        }

    fun upsertConflict(
        conflictColumns: List<String>,
        updateAssignments: List<String>? = null,
    ): String {
        val target =
            if (conflictColumns.isEmpty()) {
                ""
            } else {
                " (${conflictColumns.joinToString(", ")})"
            }
        return if (updateAssignments.isNullOrEmpty()) {
            "ON CONFLICT$target DO NOTHING"
        } else {
            "ON CONFLICT$target DO UPDATE SET ${updateAssignments.joinToString(", ")}"
        }
    }

    /**
     * Renders an idempotent insert-or-ignore statement (`INSERT INTO ... ON CONFLICT ... DO NOTHING` on
     * PostgreSQL vs `INSERT OR IGNORE INTO ...` on SQLite).
     */
    fun insertOrIgnore(
        table: String,
        columns: String,
        valuesSql: String,
        conflictColumns: List<String> = emptyList(),
    ): String =
        if (isPostgres) {
            "INSERT INTO $table ($columns) VALUES ($valuesSql) ${upsertConflict(conflictColumns, null)}"
        } else {
            "INSERT OR IGNORE INTO $table ($columns) VALUES ($valuesSql)"
        }

    /**
     * Index-friendly case-sensitive prefix predicate (`GLOB 'prefix*'` on SQLite, `LIKE 'prefix%'` on PostgreSQL)
     * for validated literal prefixes without SQL or wildcard metacharacters.
     */
    fun caseSensitivePrefixMatch(
        columnExpr: String,
        literalPrefix: String,
    ): String {
        require(literalPrefix.isNotEmpty() && literalPrefix.none { it in PREFIX_DISALLOWED_CHARS }) {
            "Invalid SQL literal prefix: '$literalPrefix'"
        }
        return if (isSqlite) {
            "$columnExpr GLOB '$literalPrefix*'"
        } else {
            "$columnExpr LIKE '$literalPrefix%'"
        }
    }

    /** Applies `FOR UPDATE` row locking on PostgreSQL; returns [query] unchanged on SQLite. */
    fun applyForUpdate(query: Query): Query =
        if (isPostgres) {
            query.forUpdate(ForUpdateOption.ForUpdate)
        } else {
            query
        }

    /** Acquires a row-level `FOR UPDATE` lock via [selectSql] on PostgreSQL; no-op on SQLite. */
    fun lockRowForUpdate(
        conn: Connection,
        selectSql: String,
    ) {
        if (!isPostgres) return
        conn.prepareStatement("$selectSql FOR UPDATE").use { stmt ->
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    // Drain row to keep JDBC statement/result lifecycle clean.
                }
            }
        }
    }

    /** Acquires a transaction-scoped exclusive advisory lock on PostgreSQL; no-op on SQLite. */
    fun acquireAdvisoryXactLock(
        conn: Connection,
        key: Long,
    ) {
        if (!isPostgres) return
        conn.prepareStatement("SELECT pg_advisory_xact_lock(?)").use { stmt ->
            stmt.setLong(1, key)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    // Drain result to keep JDBC statement/result lifecycle clean.
                }
            }
        }
    }

    /** Acquires a transaction-scoped shared advisory lock on PostgreSQL; no-op on SQLite. */
    fun acquireAdvisoryXactLockShared(
        conn: Connection,
        key: Long,
    ) {
        if (!isPostgres) return
        conn.prepareStatement("SELECT pg_advisory_xact_lock_shared(?)").use { stmt ->
            stmt.setLong(1, key)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    // Drain result to keep JDBC statement/result lifecycle clean.
                }
            }
        }
    }

    /**
     * Emits a transactional PostgreSQL `pg_notify` for [message] on [channel] so subscribers
     * receive the invalidation strictly after this transaction commits (and never on rollback).
     * No-op on SQLite or when [channel] is `null`.
     */
    fun notifyAuthInvalidation(
        tx: JdbcTransaction,
        channel: String?,
        message: AuthCacheInvalidationMessage,
    ) {
        if (!isPostgres || channel.isNullOrEmpty()) return
        val payload = AuthCacheInvalidationCodec.encode(message)
        val jdbc = tx.connection.connection as Connection
        jdbc.prepareStatement("SELECT pg_notify(?, ?)").use { stmt ->
            stmt.setString(1, channel)
            stmt.setString(2, payload)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    // Drain result to keep JDBC statement/result lifecycle clean.
                }
            }
        }
    }

    /** Null-safe equality predicate (`IS NOT DISTINCT FROM` on PostgreSQL, `IS` on SQLite). */
    fun nullSafeEquals(
        columnExpr: String,
        valuePlaceholder: String = "?",
    ): String =
        if (isPostgres) {
            "$columnExpr IS NOT DISTINCT FROM $valuePlaceholder"
        } else {
            "$columnExpr IS $valuePlaceholder"
        }

    fun caseInsensitiveLike(
        columnExpr: String,
        patternPlaceholder: String = "?",
        escapeClause: String = " ESCAPE '\\'",
    ): String =
        if (isPostgres) {
            "$columnExpr ILIKE $patternPlaceholder$escapeClause"
        } else {
            "LOWER($columnExpr) LIKE LOWER($patternPlaceholder)$escapeClause"
        }

    fun nullsLast(
        expr: String,
        descending: Boolean = false,
    ): String {
        val dir = if (descending) "DESC" else "ASC"
        return if (isPostgres) {
            "$expr $dir NULLS LAST"
        } else {
            "CASE WHEN $expr IS NULL THEN 1 ELSE 0 END ASC, $expr $dir"
        }
    }

    /** Lexicographically sortable `(stopped_at_ms, id)` composite expression for deterministic tie-breaking. */
    fun maxLexPairExpr(
        stoppedAtMsExpr: String,
        idExpr: String,
    ): String =
        if (isPostgres) {
            """(lpad($stoppedAtMsExpr::text, 19, '0') || ':' || $idExpr) COLLATE "C""""
        } else {
            "printf('%019d:%s', $stoppedAtMsExpr, $idExpr)"
        }

    /** Logical OR expression for boolean columns (`(a OR b)` on PG vs `MAX(a, b)` on SQLite). */
    fun booleanOr(
        leftExpr: String,
        rightExpr: String,
    ): String =
        if (isPostgres) {
            "($leftExpr OR $rightExpr)"
        } else {
            "MAX($leftExpr, $rightExpr)"
        }

    fun bindBoolean(
        stmt: PreparedStatement,
        index: Int,
        value: Boolean,
    ) {
        if (isPostgres) {
            stmt.setBoolean(index, value)
        } else {
            stmt.setInt(index, if (value) 1 else 0)
        }
    }

    private fun floorDivSql(
        expr: String,
        divisor: Long,
    ): String {
        val negOffset = divisor - 1L
        return "CASE WHEN ($expr) >= 0 THEN ($expr) / $divisor ELSE (($expr) - $negOffset) / $divisor END"
    }

    companion object {
        private val PREFIX_DISALLOWED_CHARS = setOf('\'', '\\', '%', '_', '*', '?', '[', ']')
        val SQLITE: SqlDialectOps = SqlDialectOps(DatabaseDialect.SQLITE)
        val POSTGRES: SqlDialectOps = SqlDialectOps(DatabaseDialect.POSTGRES)

        fun forDialect(dialect: DatabaseDialect): SqlDialectOps =
            when (dialect) {
                DatabaseDialect.SQLITE -> SQLITE
                DatabaseDialect.POSTGRES -> POSTGRES
            }

        fun forConnection(jdbc: Connection): SqlDialectOps =
            if (jdbc.metaData.databaseProductName.contains("postgresql", ignoreCase = true)) {
                POSTGRES
            } else {
                SQLITE
            }

        fun forDatabase(database: Database): SqlDialectOps =
            if (database.dialect is SQLiteDialect) SQLITE else POSTGRES

        fun forTransaction(tx: JdbcTransaction): SqlDialectOps =
            forConnection(tx.connection.connection as Connection)
    }
}
