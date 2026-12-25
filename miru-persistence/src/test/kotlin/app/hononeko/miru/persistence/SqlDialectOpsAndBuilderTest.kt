package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.port.DatabaseDialect
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.jetbrains.exposed.v1.core.BooleanColumnType
import org.jetbrains.exposed.v1.core.DoubleColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.sql.Connection

class SqlDialectOpsAndBuilderTest :
    FunSpec({
        test("SqlDialectOps renders distinct SQLite and PostgreSQL dialect fragments") {
            val sqlite = SqlDialectOps.forDialect(DatabaseDialect.SQLITE)
            val pg = SqlDialectOps.forDialect(DatabaseDialect.POSTGRES)

            assertSoftly {
                sqlite.isSqlite shouldBe true
                sqlite.isPostgres shouldBe false
                pg.isPostgres shouldBe true
                pg.isSqlite shouldBe false

                sqlite.trueLiteral shouldBe "1"
                sqlite.falseLiteral shouldBe "0"
                pg.trueLiteral shouldBe "TRUE"
                pg.falseLiteral shouldBe "FALSE"

                sqlite.greatest("a", "b") shouldBe "MAX(a, b)"
                pg.greatest("a", "b") shouldBe "GREATEST(a, b)"
                sqlite.least("a", "b") shouldBe "MIN(a, b)"
                pg.least("a", "b") shouldBe "LEAST(a, b)"

                sqlite.castBigInt("x") shouldBe "CAST(x AS INTEGER)"
                pg.castBigInt("x") shouldBe "(x)::bigint"
                sqlite.castDouble("x") shouldBe "CAST(x AS REAL)"
                pg.castDouble("x") shouldBe "(x)::double precision"
                sqlite.epochMs("ts") shouldBe "CAST(ts AS INTEGER)"
                pg.epochMs("ts") shouldBe "(ts)::bigint"

                sqlite.utcDayBucket("ts") shouldContain "86400000"
                pg.utcHourBucket("ts") shouldContain "3600000"
                sqlite.utcMonthBucket("ts") shouldContain "strftime('%Y'"
                pg.utcMonthBucket("ts") shouldContain "EXTRACT(YEAR"
                sqlite.utcYearBucket("ts") shouldContain "strftime('%Y'"
                pg.utcYearBucket("ts") shouldContain "EXTRACT(YEAR"

                sqlite.caseInsensitiveLike("title") shouldBe "LOWER(title) LIKE LOWER(?) ESCAPE '\\'"
                pg.caseInsensitiveLike("title") shouldBe "title ILIKE ? ESCAPE '\\'"

                sqlite.nullsLast("last_played_at_ms", descending = true) shouldBe
                    "CASE WHEN last_played_at_ms IS NULL THEN 1 ELSE 0 END ASC, last_played_at_ms DESC"
                pg.nullsLast("last_played_at_ms", descending = true) shouldBe "last_played_at_ms DESC NULLS LAST"

                sqlite.upsertConflict(listOf("id"), null) shouldBe "ON CONFLICT (id) DO NOTHING"
                pg.upsertConflict(listOf("a", "b"), listOf("cnt = excluded.cnt")) shouldBe
                    "ON CONFLICT (a, b) DO UPDATE SET cnt = excluded.cnt"

                sqlite.booleanOr("a", "b") shouldBe "MAX(a, b)"
                pg.booleanOr("a", "b") shouldBe "(a OR b)"

                sqlite.maxLexPairExpr("stopped_at_ms", "id") shouldContain "printf("
                pg.maxLexPairExpr("stopped_at_ms", "id") shouldContain "lpad("
            }
        }

        test("SqlBuilder compiles named and inline parameters while ignoring literals and PostgreSQL casts") {
            val query =
                buildSql(SqlDialectOps.POSTGRES) {
                    append("SELECT ':not_a_param', ''':still_literal''', \"col:name\", (val)::bigint ")
                    append("FROM items WHERE server_id = :serverId AND score >= ")
                    param(42.5)
                    append(" AND active = :active AND ")
                    inStrings("kind", listOf("movie", "show"))
                    append(" AND (owner = :serverId OR rank IN (")
                    param(1)
                    append("))")
                    bind("serverId", "srv-1")
                    bind("active", true)
                }

            assertSoftly(query) {
                sql shouldBe
                    "SELECT ':not_a_param', ''':still_literal''', \"col:name\", (val)::bigint " +
                    "FROM items WHERE server_id = ? AND score >= ? AND active = ? " +
                    "AND kind IN (?, ?) AND (owner = ? OR rank IN (?))"
                params shouldContainExactly
                    listOf(
                        SqlParam.Str("srv-1"),
                        SqlParam.DoubleVal(42.5),
                        SqlParam.BoolVal(true),
                        SqlParam.Str("movie"),
                        SqlParam.Str("show"),
                        SqlParam.Str("srv-1"),
                        SqlParam.IntVal(1),
                    )
            }
        }

        test("SqlBuilder handles empty IN collections, SqlWhereBuilder, and exposes typed Exposed args") {
            val where =
                buildWhere(SqlDialectOps.SQLITE) {
                    and {
                        append("server_id = ")
                        param("srv-1")
                    }
                    and { inStrings("section_key", emptyList()) }
                    and { inLongs("id", listOf(10L, 20L)) }
                    and { inInts("status", listOf(1, 2)) }
                    andRaw("deleted = 0")
                }

            where.sql shouldBe "WHERE server_id = ? AND 1 = 0 AND id IN (?, ?) AND status IN (?, ?) AND deleted = 0"
            where.params shouldContainExactly
                listOf(
                    SqlParam.Str("srv-1"),
                    SqlParam.LongVal(10L),
                    SqlParam.LongVal(20L),
                    SqlParam.IntVal(1),
                    SqlParam.IntVal(2),
                )

            val exposedQuery =
                buildSql {
                    append("SELECT ")
                    param("txt")
                    append(", ")
                    param(7)
                    append(", ")
                    param(99L)
                    append(", ")
                    param(1.5)
                    append(", ")
                    param(true)
                    append(", ")
                    nullableStringParam(null)
                }
            val exposedArgs = exposedQuery.toExposedArgs()
            exposedArgs.map { it.first::class } shouldContainExactly
                listOf(
                    TextColumnType::class,
                    IntegerColumnType::class,
                    LongColumnType::class,
                    DoubleColumnType::class,
                    BooleanColumnType::class,
                    TextColumnType::class,
                )
            exposedArgs.map { it.second } shouldContainExactly listOf("txt", 7, 99L, 1.5, true, null)
        }

        test("SqlBuilder rejects unbound named parameters and executes cleanly on SQLite") {
            shouldThrow<IllegalArgumentException> {
                buildSql {
                    append("SELECT * FROM t WHERE a = :missing")
                    bind("other", "x")
                }
            }

            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(":memory:")).shouldBeRight()
            try {
                val results = mutableListOf<Triple<String, Long, Boolean>>()
                transaction(handle.database) {
                    val jdbc = connection.connection as Connection
                    val dialect = SqlDialectOps.forDatabase(handle.database)
                    dialect.isSqlite shouldBe true
                    buildSql(dialect) {
                        append("SELECT :label AS lbl, ")
                        param(123L)
                        append(" AS num, :flag AS flg")
                        bind("label", "hello")
                        bind("flag", true)
                    }.forEachRow(jdbc, dialect) { rs ->
                        results += Triple(rs.getString("lbl"), rs.getLong("num"), rs.getInt("flg") == 1)
                    }
                }
                results shouldContainExactly listOf(Triple("hello", 123L, true))
            } finally {
                handle.close()
            }
        }

        test("SqlBuilder rejects unbound placeholders with empty namedParams, rejects unused bindings, and skips SQL comments") {
            // 1. Accidental unbound :foo fails fast even when no bind() calls were made
            shouldThrow<IllegalArgumentException> {
                buildSql {
                    append("SELECT * FROM t WHERE a = :accidental")
                }
            }.message shouldContain ":accidental"

            // 2. Unused dead bind() entries fail fast
            shouldThrow<IllegalArgumentException> {
                buildSql {
                    append("SELECT * FROM t WHERE a = :used")
                    bind("used", "ok")
                    bind("dead_param", 42)
                }
            }.message shouldContain ":dead_param"

            // 3. Placeholders and '?' inside line comments (-- ...) and block comments (/* ... */, including nested) are ignored
            val commented =
                buildSql(SqlDialectOps.POSTGRES) {
                    appendLine("SELECT '-- :not_comment', '/* ? */', (x)::bigint -- :ignored_line ? 'unclosed")
                    appendLine("/* outer :ignored_block ? /* nested :deep ? */ still comment :tail */")
                    append("FROM items WHERE a = :real AND b = ")
                    param(99)
                    append(" -- trailing eof comment :eof_ignored ?")
                    bind("real", "bound")
                }
            assertSoftly(commented) {
                sql shouldContain "'-- :not_comment'"
                sql shouldContain "'/* ? */'"
                sql shouldContain "-- :ignored_line ? 'unclosed"
                sql shouldContain "/* outer :ignored_block ? /* nested :deep ? */ still comment :tail */"
                sql shouldContain "WHERE a = ? AND b = ? -- trailing eof comment :eof_ignored ?"
                params shouldContainExactly listOf(SqlParam.Str("bound"), SqlParam.IntVal(99))
            }
        }
    })
