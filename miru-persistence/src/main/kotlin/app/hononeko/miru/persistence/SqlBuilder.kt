package app.hononeko.miru.persistence

import org.jetbrains.exposed.v1.core.BooleanColumnType
import org.jetbrains.exposed.v1.core.DoubleColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types

/**
 * Typed SQL parameter value bound via [SqlBuilder] / [PreparedQuery] to make positional `?`
 * index-drift and untyped `Any` mismatches structurally impossible.
 */
internal sealed interface SqlParam {
    data class Str(
        val value: String,
    ) : SqlParam

    data class IntVal(
        val value: Int,
    ) : SqlParam

    data class LongVal(
        val value: Long,
    ) : SqlParam

    data class DoubleVal(
        val value: Double,
    ) : SqlParam

    data class BoolVal(
        val value: Boolean,
    ) : SqlParam

    data class NullVal(
        val sqlType: Int = Types.VARCHAR,
    ) : SqlParam

    data class TextArray(
        val values: List<String>,
    ) : SqlParam

    data class BigIntArray(
        val values: List<Long>,
    ) : SqlParam

    companion object {
        fun of(value: Any?): SqlParam =
            when (value) {
                null -> NullVal()
                is SqlParam -> value
                is String -> Str(value)
                is Int -> IntVal(value)
                is Long -> LongVal(value)
                is Double -> DoubleVal(value)
                is Boolean -> BoolVal(value)
                else -> error("Unsupported SQL parameter type: ${value::class.qualifiedName}")
            }
    }
}

/**
 * Immutable SQL string paired with its ordered typed parameters ready for JDBC [PreparedStatement]
 * binding or Exposed `exec(sql, args = ...)` execution.
 */
internal data class PreparedQuery(
    val sql: String,
    val params: List<SqlParam>,
) {
    fun bindTo(
        stmt: PreparedStatement,
        dialect: SqlDialectOps,
        startIndex: Int = 1,
    ) {
        var idx = startIndex
        for (param in params) {
            when (param) {
                is SqlParam.Str -> stmt.setString(idx, param.value)
                is SqlParam.IntVal -> stmt.setInt(idx, param.value)
                is SqlParam.LongVal -> stmt.setLong(idx, param.value)
                is SqlParam.DoubleVal -> stmt.setDouble(idx, param.value)
                is SqlParam.BoolVal -> dialect.bindBoolean(stmt, idx, param.value)
                is SqlParam.NullVal -> stmt.setNull(idx, param.sqlType)
                is SqlParam.TextArray -> {
                    val arr = stmt.connection.createArrayOf("text", param.values.toTypedArray())
                    stmt.setArray(idx, arr)
                }

                is SqlParam.BigIntArray -> {
                    val arr = stmt.connection.createArrayOf("bigint", param.values.toTypedArray())
                    stmt.setArray(idx, arr)
                }
            }
            idx++
        }
    }

    fun <T> query(
        jdbc: Connection,
        dialect: SqlDialectOps = SqlDialectOps.forConnection(jdbc),
        fetchSize: Int? = null,
        read: (ResultSet) -> T,
    ): T =
        jdbc.prepareStatement(sql).use { stmt ->
            if (fetchSize != null) {
                stmt.fetchSize = fetchSize
            }
            bindTo(stmt, dialect)
            stmt.executeQuery().use(read)
        }

    fun forEachRow(
        jdbc: Connection,
        dialect: SqlDialectOps = SqlDialectOps.forConnection(jdbc),
        fetchSize: Int? = null,
        onRow: (ResultSet) -> Unit,
    ) {
        query(jdbc, dialect, fetchSize) { rs ->
            while (rs.next()) {
                onRow(rs)
            }
        }
    }

    fun executeUpdate(
        jdbc: Connection,
        dialect: SqlDialectOps = SqlDialectOps.forConnection(jdbc),
    ): Int =
        jdbc.prepareStatement(sql).use { stmt ->
            bindTo(stmt, dialect)
            stmt.executeUpdate()
        }

    /** Converts typed parameters to Exposed `exec(sql, args = ...)` column-type pairs. */
    fun toExposedArgs(): List<Pair<IColumnType<*>, Any?>> =
        params.map { param ->
            when (param) {
                is SqlParam.Str -> TextColumnType() to param.value
                is SqlParam.IntVal -> IntegerColumnType() to param.value
                is SqlParam.LongVal -> LongColumnType() to param.value
                is SqlParam.DoubleVal -> DoubleColumnType() to param.value
                is SqlParam.BoolVal -> BooleanColumnType() to param.value
                is SqlParam.NullVal -> TextColumnType() to null
                is SqlParam.TextArray, is SqlParam.BigIntArray ->
                    error("Array parameters require direct JDBC binding via PreparedQuery.bindTo()")
            }
        }
}

/**
 * Typed SQL builder supporting both inline parameter appending (`param(...)`, `inClause(...)`) and
 * named parameter templates (`:name`, compiled into positional `?` while skipping string literals
 * and PostgreSQL `::type` casts).
 */
@Suppress("TooManyFunctions")
internal class SqlBuilder(
    val dialect: SqlDialectOps = SqlDialectOps.SQLITE,
) {
    private val sql = StringBuilder()
    private val inlineParams = ArrayList<SqlParam>()
    private val namedParams = LinkedHashMap<String, SqlParam>()

    fun append(fragment: String): SqlBuilder =
        apply {
            sql.append(fragment)
        }

    fun appendLine(fragment: String = ""): SqlBuilder =
        apply {
            sql.append(fragment).append('\n')
        }

    fun param(value: String): SqlBuilder = appendParam(SqlParam.Str(value))

    fun param(value: Int): SqlBuilder = appendParam(SqlParam.IntVal(value))

    fun param(value: Long): SqlBuilder = appendParam(SqlParam.LongVal(value))

    fun param(value: Double): SqlBuilder = appendParam(SqlParam.DoubleVal(value))

    fun param(value: Boolean): SqlBuilder = appendParam(SqlParam.BoolVal(value))

    fun param(value: SqlParam): SqlBuilder = appendParam(value)

    fun nullableStringParam(value: String?): SqlBuilder =
        appendParam(if (value != null) SqlParam.Str(value) else SqlParam.NullVal(Types.VARCHAR))

    fun nullableLongParam(value: Long?): SqlBuilder =
        appendParam(if (value != null) SqlParam.LongVal(value) else SqlParam.NullVal(Types.BIGINT))

    fun textArrayParam(values: List<String>): SqlBuilder = appendParam(SqlParam.TextArray(values))

    fun bigIntArrayParam(values: List<Long>): SqlBuilder = appendParam(SqlParam.BigIntArray(values))

    /** Appends `columnExpr IN (?, ?, ...)` (or `1 = 0` when [values] is empty) and binds every string parameter. */
    fun inStrings(
        columnExpr: String,
        values: Collection<String>,
    ): SqlBuilder =
        apply {
            if (values.isEmpty()) {
                sql.append("1 = 0")
            } else {
                sql.append(columnExpr).append(" IN (")
                var first = true
                for (value in values) {
                    if (!first) sql.append(", ")
                    first = false
                    sql.append('?')
                    inlineParams += SqlParam.Str(value)
                }
                sql.append(')')
            }
        }

    /** Appends `columnExpr IN (?, ?, ...)` (or `1 = 0` when [values] is empty) and binds every long parameter. */
    fun inLongs(
        columnExpr: String,
        values: Collection<Long>,
    ): SqlBuilder =
        apply {
            if (values.isEmpty()) {
                sql.append("1 = 0")
            } else {
                sql.append(columnExpr).append(" IN (")
                var first = true
                for (value in values) {
                    if (!first) sql.append(", ")
                    first = false
                    sql.append('?')
                    inlineParams += SqlParam.LongVal(value)
                }
                sql.append(')')
            }
        }

    /** Appends `columnExpr IN (?, ?, ...)` (or `1 = 0` when [values] is empty) and binds every int parameter. */
    fun inInts(
        columnExpr: String,
        values: Collection<Int>,
    ): SqlBuilder =
        apply {
            if (values.isEmpty()) {
                sql.append("1 = 0")
            } else {
                sql.append(columnExpr).append(" IN (")
                var first = true
                for (value in values) {
                    if (!first) sql.append(", ")
                    first = false
                    sql.append('?')
                    inlineParams += SqlParam.IntVal(value)
                }
                sql.append(')')
            }
        }

    /** Appends a pre-built [PreparedQuery] fragment together with its parameters. */
    fun appendQuery(fragment: PreparedQuery): SqlBuilder =
        apply {
            sql.append(fragment.sql)
            inlineParams.addAll(fragment.params)
        }

    fun bind(
        name: String,
        value: String,
    ): SqlBuilder = bindParam(name, SqlParam.Str(value))

    fun bind(
        name: String,
        value: Int,
    ): SqlBuilder = bindParam(name, SqlParam.IntVal(value))

    fun bind(
        name: String,
        value: Long,
    ): SqlBuilder = bindParam(name, SqlParam.LongVal(value))

    fun bind(
        name: String,
        value: Double,
    ): SqlBuilder = bindParam(name, SqlParam.DoubleVal(value))

    fun bind(
        name: String,
        value: Boolean,
    ): SqlBuilder = bindParam(name, SqlParam.BoolVal(value))

    fun bind(
        name: String,
        value: SqlParam,
    ): SqlBuilder = bindParam(name, value)

    fun build(): PreparedQuery {
        val raw = sql.toString()
        if (namedParams.isEmpty()) {
            return PreparedQuery(sql = raw, params = inlineParams.toList())
        }
        return compileNamedAndInlineParams(raw, inlineParams, namedParams)
    }

    private fun appendParam(param: SqlParam): SqlBuilder =
        apply {
            sql.append('?')
            inlineParams += param
        }

    private fun bindParam(
        name: String,
        param: SqlParam,
    ): SqlBuilder =
        apply {
            require(name.isNotEmpty() && isValidParamName(name)) { "Invalid SQL parameter name: '$name'" }
            namedParams[name] = param
        }
}

internal inline fun buildSql(
    dialect: SqlDialectOps = SqlDialectOps.SQLITE,
    block: SqlBuilder.() -> Unit,
): PreparedQuery = SqlBuilder(dialect).apply(block).build()

/**
 * Builds a `WHERE c1 AND c2 ...` clause (or empty [PreparedQuery] if no clauses are added)
 * while preserving exact typed parameter ordering.
 */
internal class SqlWhereBuilder(
    val dialect: SqlDialectOps = SqlDialectOps.SQLITE,
) {
    private val clauses = ArrayList<PreparedQuery>()

    fun and(block: SqlBuilder.() -> Unit) {
        val q = SqlBuilder(dialect).apply(block).build()
        if (q.sql.isNotBlank()) {
            clauses += q
        }
    }

    fun andRaw(clauseSql: String) {
        if (clauseSql.isNotBlank()) {
            clauses += PreparedQuery(clauseSql, emptyList())
        }
    }

    fun build(prefix: String = "WHERE "): PreparedQuery {
        if (clauses.isEmpty()) return PreparedQuery("", emptyList())
        val out = StringBuilder(prefix)
        val params = ArrayList<SqlParam>()
        for ((index, clause) in clauses.withIndex()) {
            if (index > 0) out.append(" AND ")
            out.append(clause.sql)
            params.addAll(clause.params)
        }
        return PreparedQuery(out.toString(), params)
    }
}

internal inline fun buildWhere(
    dialect: SqlDialectOps = SqlDialectOps.SQLITE,
    prefix: String = "WHERE ",
    block: SqlWhereBuilder.() -> Unit,
): PreparedQuery = SqlWhereBuilder(dialect).apply(block).build(prefix)

private fun isValidParamName(name: String): Boolean =
    name.first().let { it.isLetter() || it == '_' } && name.all { it.isLetterOrDigit() || it == '_' }

/**
 * Resolves `:name` placeholders into positional `?` while interleaving any existing inline `?`
 * parameters in exact source order. Safely ignores single-quoted SQL literals (`'...'`),
 * double-quoted identifiers (`"..."`), and PostgreSQL type casts (`::type`).
 */
@Suppress("CyclomaticComplexMethod")
private fun compileNamedAndInlineParams(
    rawSql: String,
    inlineParams: List<SqlParam>,
    namedParams: Map<String, SqlParam>,
): PreparedQuery {
    val out = StringBuilder(rawSql.length)
    val resolved = ArrayList<SqlParam>(inlineParams.size + namedParams.size)
    var inlineIdx = 0
    var i = 0
    val len = rawSql.length
    var inSingleQuote = false
    var inDoubleQuote = false

    while (i < len) {
        val ch = rawSql[i]
        when {
            inSingleQuote -> {
                out.append(ch)
                if (ch == '\'' && i + 1 < len && rawSql[i + 1] == '\'') {
                    out.append(rawSql[i + 1])
                    i += 2
                    continue
                }
                if (ch == '\'') inSingleQuote = false
                i++
            }

            inDoubleQuote -> {
                out.append(ch)
                if (ch == '"' && i + 1 < len && rawSql[i + 1] == '"') {
                    out.append(rawSql[i + 1])
                    i += 2
                    continue
                }
                if (ch == '"') inDoubleQuote = false
                i++
            }

            ch == '\'' -> {
                inSingleQuote = true
                out.append(ch)
                i++
            }

            ch == '"' -> {
                inDoubleQuote = true
                out.append(ch)
                i++
            }

            ch == '?' -> {
                require(inlineIdx < inlineParams.size) { "Unbound positional '?' at SQL offset $i" }
                out.append('?')
                resolved += inlineParams[inlineIdx++]
                i++
            }

            ch == ':' -> {
                val prevIsColon = i > 0 && rawSql[i - 1] == ':'
                val nextIsColon = i + 1 < len && rawSql[i + 1] == ':'
                if (prevIsColon || nextIsColon) {
                    // PostgreSQL type cast (::bigint, ::text[], etc.)
                    out.append(ch)
                    i++
                } else if (i + 1 < len && (rawSql[i + 1].isLetter() || rawSql[i + 1] == '_')) {
                    var end = i + 2
                    while (end < len && (rawSql[end].isLetterOrDigit() || rawSql[end] == '_')) {
                        end++
                    }
                    val name = rawSql.substring(i + 1, end)
                    val value =
                        namedParams[name]
                            ?: throw IllegalArgumentException("Unbound named SQL parameter ':$name'")
                    out.append('?')
                    resolved += value
                    i = end
                } else {
                    out.append(ch)
                    i++
                }
            }

            else -> {
                out.append(ch)
                i++
            }
        }
    }

    require(inlineIdx == inlineParams.size) {
        "Unused inline SQL parameters: consumed $inlineIdx of ${inlineParams.size}"
    }
    return PreparedQuery(sql = out.toString(), params = resolved)
}
