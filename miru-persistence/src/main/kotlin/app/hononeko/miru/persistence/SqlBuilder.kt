package app.hononeko.miru.persistence

import app.hononeko.miru.adapter.ViewerIdentity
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
 * Appends a dialect-safe predicate matching either anonymous proxy/client profiles (`client:*`) or
 * plays from servers in [sortedAnonymousServerIds].
 */
internal fun SqlBuilder.appendAnonymousViewerCondition(sortedAnonymousServerIds: List<String>) {
    val prefix = ViewerIdentity.ANONYMOUS_EXTERNAL_ID_PREFIX
    append("(SUBSTR(COALESCE(u.external_user_id, ''), 1, ${prefix.length}) = ")
    param(prefix)
    if (sortedAnonymousServerIds.isNotEmpty()) {
        append(" OR ")
        inStrings("ph.server_id", sortedAnonymousServerIds)
    }
    append(")")
}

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

    data class IntArray(
        val values: List<Int>,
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
        bindToInternal(stmt, dialect, startIndex, allocatedArrays = null)
    }

    private fun bindToInternal(
        stmt: PreparedStatement,
        dialect: SqlDialectOps,
        startIndex: Int,
        allocatedArrays: MutableList<java.sql.Array>?,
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
                    allocatedArrays?.let { it += arr }
                    stmt.setArray(idx, arr)
                }

                is SqlParam.BigIntArray -> {
                    val arr = stmt.connection.createArrayOf("bigint", param.values.toTypedArray())
                    allocatedArrays?.let { it += arr }
                    stmt.setArray(idx, arr)
                }

                is SqlParam.IntArray -> {
                    val arr = stmt.connection.createArrayOf("int4", param.values.toTypedArray())
                    allocatedArrays?.let { it += arr }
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
    ): T {
        val arrays = ArrayList<java.sql.Array>(0)
        return try {
            jdbc.prepareStatement(sql).use { stmt ->
                if (fetchSize != null) {
                    stmt.fetchSize = fetchSize
                }
                bindToInternal(stmt, dialect, startIndex = 1, allocatedArrays = arrays)
                stmt.executeQuery().use(read)
            }
        } finally {
            arrays.forEach { it.free() }
        }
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
    ): Int {
        val arrays = ArrayList<java.sql.Array>(0)
        return try {
            jdbc.prepareStatement(sql).use { stmt ->
                bindToInternal(stmt, dialect, startIndex = 1, allocatedArrays = arrays)
                stmt.executeUpdate()
            }
        } finally {
            arrays.forEach { it.free() }
        }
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
                is SqlParam.TextArray, is SqlParam.BigIntArray, is SqlParam.IntArray ->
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

    fun intArrayParam(values: List<Int>): SqlBuilder = appendParam(SqlParam.IntArray(values))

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

    fun build(): PreparedQuery = compileNamedAndInlineParams(sql.toString(), inlineParams, namedParams)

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

    fun andQuery(fragment: PreparedQuery) {
        if (fragment.sql.isNotBlank()) {
            clauses += fragment
        }
    }

    fun isEmpty(): Boolean = clauses.isEmpty()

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
 * double-quoted identifiers (`"..."`), SQL line/block comments (`-- ...`, `/* ... */`), and
 * PostgreSQL type casts (`::type`).
 */
@Suppress("CyclomaticComplexMethod")
private fun compileNamedAndInlineParams(
    rawSql: String,
    inlineParams: List<SqlParam>,
    namedParams: Map<String, SqlParam>,
): PreparedQuery {
    val out = StringBuilder(rawSql.length)
    val resolved = ArrayList<SqlParam>(inlineParams.size + namedParams.size)
    val usedNamedParams = HashSet<String>(namedParams.size)
    var inlineIdx = 0
    var i = 0
    val len = rawSql.length
    var inSingleQuote = false
    var inDoubleQuote = false
    var inLineComment = false
    var blockCommentDepth = 0

    while (i < len) {
        val ch = rawSql[i]
        when {
            inLineComment -> {
                out.append(ch)
                if (ch == '\n') inLineComment = false
                i++
            }

            blockCommentDepth > 0 -> {
                i = consumeBlockCommentChar(rawSql, i, out) { delta -> blockCommentDepth += delta }
            }

            inSingleQuote -> {
                out.append(ch)
                if (ch == '\'' && i + 1 < len && rawSql[i + 1] == '\'') {
                    out.append(rawSql[i + 1])
                    i += 2
                } else {
                    if (ch == '\'') inSingleQuote = false
                    i++
                }
            }

            inDoubleQuote -> {
                out.append(ch)
                if (ch == '"' && i + 1 < len && rawSql[i + 1] == '"') {
                    out.append(rawSql[i + 1])
                    i += 2
                } else {
                    if (ch == '"') inDoubleQuote = false
                    i++
                }
            }

            ch == '-' && i + 1 < len && rawSql[i + 1] == '-' -> {
                inLineComment = true
                out.append("--")
                i += 2
            }

            ch == '/' && i + 1 < len && rawSql[i + 1] == '*' -> {
                blockCommentDepth = 1
                out.append("/*")
                i += 2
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
                i = compileColonToken(rawSql, i, out, namedParams, resolved, usedNamedParams)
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
    if (usedNamedParams.size != namedParams.size) {
        val unused = namedParams.keys.filterNot { it in usedNamedParams }
        throw IllegalArgumentException("Unused named SQL parameters: ${unused.joinToString(", ") { ":$it" }}")
    }
    return PreparedQuery(sql = out.toString(), params = resolved)
}

private inline fun consumeBlockCommentChar(
    rawSql: String,
    index: Int,
    out: StringBuilder,
    adjustDepth: (Int) -> Unit,
): Int {
    val ch = rawSql[index]
    val next = if (index + 1 < rawSql.length) rawSql[index + 1] else '\u0000'
    return when {
        ch == '/' && next == '*' -> {
            out.append("/*")
            adjustDepth(1)
            index + 2
        }
        ch == '*' && next == '/' -> {
            out.append("*/")
            adjustDepth(-1)
            index + 2
        }
        else -> {
            out.append(ch)
            index + 1
        }
    }
}

private fun compileColonToken(
    rawSql: String,
    index: Int,
    out: StringBuilder,
    namedParams: Map<String, SqlParam>,
    resolved: MutableList<SqlParam>,
    usedNamedParams: MutableSet<String>,
): Int {
    val len = rawSql.length
    val prevIsColon = index > 0 && rawSql[index - 1] == ':'
    val nextIsColon = index + 1 < len && rawSql[index + 1] == ':'
    if (prevIsColon || nextIsColon) {
        // PostgreSQL type cast (::bigint, ::text[], etc.)
        out.append(':')
        return index + 1
    }
    if (index + 1 < len && (rawSql[index + 1].isLetter() || rawSql[index + 1] == '_')) {
        var end = index + 2
        while (end < len && (rawSql[end].isLetterOrDigit() || rawSql[end] == '_')) {
            end++
        }
        val name = rawSql.substring(index + 1, end)
        val value =
            namedParams[name]
                ?: throw IllegalArgumentException("Unbound named SQL parameter ':$name'")
        usedNamedParams += name
        out.append('?')
        resolved += value
        return end
    }
    out.append(':')
    return index + 1
}
