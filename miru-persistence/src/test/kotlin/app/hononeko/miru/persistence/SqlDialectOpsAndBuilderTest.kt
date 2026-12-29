package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.port.DatabaseDialect
import app.hononeko.miru.persistence.table.StatsRollupStateTable
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet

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

                sqlite.supportsJdbcReadOnly shouldBe false
                pg.supportsJdbcReadOnly shouldBe true
                sqlite.retriesTransientBusyErrors shouldBe true
                pg.retriesTransientBusyErrors shouldBe false
                sqlite.supportsFts5TrigramSearch shouldBe true
                pg.supportsFts5TrigramSearch shouldBe false
                sqlite.supportsArrayUnnest shouldBe false
                pg.supportsArrayUnnest shouldBe true
                sqlite.bigintCastSuffix shouldBe ""
                pg.bigintCastSuffix shouldBe "::bigint"

                sqlite.insertOrIgnore("t", "a, b", "?, ?", listOf("a")) shouldBe "INSERT OR IGNORE INTO t (a, b) VALUES (?, ?)"
                pg.insertOrIgnore("t", "a, b", "?, ?", listOf("a")) shouldBe
                    "INSERT INTO t (a, b) VALUES (?, ?) ON CONFLICT (a) DO NOTHING"
                pg.insertOrIgnore("t", "a, b", "?, ?") shouldBe
                    "INSERT INTO t (a, b) VALUES (?, ?) ON CONFLICT DO NOTHING"

                sqlite.caseSensitivePrefixMatch("ph.external_import_key", "plex-native:") shouldBe
                    "ph.external_import_key GLOB 'plex-native:*'"
                pg.caseSensitivePrefixMatch("ph.external_import_key", "plex-native:") shouldBe
                    "ph.external_import_key LIKE 'plex-native:%'"

                sqlite.nullSafeEquals("external_import_key") shouldBe "external_import_key IS ?"
                pg.nullSafeEquals("external_import_key") shouldBe "external_import_key IS NOT DISTINCT FROM ?"
            }

            shouldThrow<IllegalArgumentException> {
                sqlite.caseSensitivePrefixMatch("col", "")
            }
            shouldThrow<IllegalArgumentException> {
                pg.caseSensitivePrefixMatch("col", "bad'prefix")
            }
            shouldThrow<IllegalArgumentException> {
                sqlite.caseSensitivePrefixMatch("col", "bad%prefix")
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

        test("SqlBuilder handles empty IN collections, SqlWhereBuilder, and preserves typed SqlParams") {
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

            val typedQuery =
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
            typedQuery.params shouldContainExactly
                listOf(
                    SqlParam.Str("txt"),
                    SqlParam.IntVal(7),
                    SqlParam.LongVal(99L),
                    SqlParam.DoubleVal(1.5),
                    SqlParam.BoolVal(true),
                    SqlParam.NullVal(java.sql.Types.VARCHAR),
                )
        }

        test("SqlBuilder rejects unbound named parameters and executes via PreparedQuery transaction helpers on SQLite") {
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
                    val dialect = SqlDialectOps.forTransaction(this)
                    dialect.isSqlite shouldBe true
                    buildSql(dialect) {
                        append("SELECT :label AS lbl, ")
                        param(123L)
                        append(" AS num, :flag AS flg")
                        bind("label", "hello")
                        bind("flag", true)
                    }.forEachRow(this, dialect) { rs ->
                        results += Triple(rs.getString("lbl"), rs.getLong("num"), rs.getInt("flg") == 1)
                    }
                    val scalar =
                        buildSql(dialect) {
                            append("SELECT :val")
                            bind("val", 42L)
                        }.query(this) { rs ->
                            rs.next() shouldBe true
                            rs.getLong(1)
                        }
                    scalar shouldBe 42L
                    buildSql(dialect) {
                        append("UPDATE stats_rollup_state SET enrichment_version = enrichment_version WHERE id = :id")
                        bind("id", -1)
                    }.executeUpdate(this) shouldBe 0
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

        test("SqlBuilder supports SqlWhereBuilder.andQuery/isEmpty, IntArray params, and applyForUpdate/lockRowForUpdate no-op on SQLite") {
            val emptyWhere = SqlWhereBuilder(SqlDialectOps.SQLITE)
            emptyWhere.isEmpty() shouldBe true
            emptyWhere.build().sql shouldBe ""

            val nested =
                buildWhere(SqlDialectOps.POSTGRES, prefix = "") {
                    and {
                        append("id = ANY(")
                        intArrayParam(listOf(1, 2, 3))
                        append("::int4[])")
                    }
                }
            val outer =
                SqlWhereBuilder(SqlDialectOps.POSTGRES).apply {
                    andQuery(nested)
                    andRaw("active = TRUE")
                }
            outer.isEmpty() shouldBe false
            val built = outer.build()
            built.sql shouldBe "WHERE id = ANY(?::int4[]) AND active = TRUE"
            built.params shouldContainExactly listOf(SqlParam.IntArray(listOf(1, 2, 3)))

            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(":memory:")).shouldBeRight()
            try {
                transaction(handle.database) {
                    val dialect = SqlDialectOps.forTransaction(this)
                    val jdbc = connection.connection as Connection
                    dialect.lockRowForUpdate(jdbc, "SELECT id FROM stats_rollup_state WHERE id = 1")
                    dialect.acquireAdvisoryXactLock(jdbc, 0x4D495255524C5550L)
                    dialect.acquireAdvisoryXactLockShared(jdbc, 0x4D495255524C5550L)
                    val q = StatsRollupStateTable.selectAll()
                    dialect.applyForUpdate(q) shouldBe q
                }
            } finally {
                handle.close()
            }

            // PostgreSQL advisory xact lock helpers issue parameterized pg_advisory_xact_lock[_shared](?) calls and drain ResultSet
            val executedSql = mutableListOf<String>()
            val boundLongs = mutableListOf<Pair<Int, Long>>()
            val pgConn =
                Proxy.newProxyInstance(
                    Connection::class.java.classLoader,
                    arrayOf(Connection::class.java),
                ) { _, method, args ->
                    if (method.name == "prepareStatement") {
                        executedSql += args[0] as String
                        var nextCalls = 0
                        val rs =
                            Proxy.newProxyInstance(
                                ResultSet::class.java.classLoader,
                                arrayOf(ResultSet::class.java),
                            ) { _, rsMethod, _ ->
                                when (rsMethod.name) {
                                    "next" -> nextCalls++ == 0
                                    "close" -> Unit
                                    else -> null
                                }
                            } as ResultSet
                        Proxy.newProxyInstance(
                            PreparedStatement::class.java.classLoader,
                            arrayOf(PreparedStatement::class.java),
                        ) { _, psMethod, psArgs ->
                            when (psMethod.name) {
                                "setLong" -> {
                                    boundLongs += (psArgs[0] as Int) to (psArgs[1] as Long)
                                    Unit
                                }
                                "executeQuery" -> rs
                                "close" -> Unit
                                else -> null
                            }
                        } as PreparedStatement
                    } else {
                        null
                    }
                } as Connection

            SqlDialectOps.POSTGRES.acquireAdvisoryXactLock(pgConn, 1234L)
            SqlDialectOps.POSTGRES.acquireAdvisoryXactLockShared(pgConn, 5678L)
            executedSql shouldContainExactly
                listOf(
                    "SELECT pg_advisory_xact_lock(?)",
                    "SELECT pg_advisory_xact_lock_shared(?)",
                )
            boundLongs shouldContainExactly listOf(1 to 1234L, 1 to 5678L)
        }

        test(
            "utcDayBucket SQL matches Math.floorDiv across positive, epoch-zero, and negative timestamps " +
                "and powers library growth/compaction",
        ) {
            val dayMs = 86_400_000L
            val timestamps =
                listOf(
                    -2L * dayMs - 1L,
                    -dayMs - 1L,
                    -dayMs,
                    -1L,
                    0L,
                    1L,
                    dayMs - 1L,
                    dayMs,
                    1_750_000_000_000L,
                )
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(":memory:")).shouldBeRight()
            try {
                transaction(handle.database) {
                    val jdbc = connection.connection as Connection
                    val dialect = SqlDialectOps.forConnection(jdbc)
                    val bucketSql = dialect.utcDayBucket(":ts")
                    for (ts in timestamps) {
                        val actual =
                            buildSql(dialect) {
                                append("SELECT $bucketSql")
                                bind("ts", ts)
                            }.query(jdbc, dialect) { rs ->
                                rs.next() shouldBe true
                                rs.getLong(1)
                            }
                        actual shouldBe Math.floorDiv(ts, dayMs)
                    }
                }

                // Verify ExposedLibraryAnalyticsRepository.findDailyGrowth and ExposedLibraryCatalogRepository.compactSnapshots
                // floor-divide negative pre-1970 timestamps into distinct UTC day buckets rather than collapsing to day 0.
                val serverRepo = ExposedMediaServerRepository(handle)
                val libraryRepo = ExposedLibraryRepository(handle)
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-growth",
                            name = "Plex",
                            serverType = "PLEX",
                            machineId = "mach-growth",
                            baseUrl = "http://plex.local",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-growth",
                            sectionKey = "sec-1",
                            title = "Movies",
                            sectionType = "movie",
                            itemCount = 10,
                            childCount = 0,
                            leafCount = 10,
                            totalSizeBytes = 1_000L,
                            totalDurationMs = 1_000L,
                            lastSyncedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val snapshots =
                    listOf(
                        // Day -1 (two snapshots on day -1 -> compaction keeps latest, growth baseline = 10)
                        LibrarySnapshotRecord("s1", "srv-growth", "sec-1", -dayMs + 1_000L, 8, 0, 8, 800L, 800L, "{}"),
                        LibrarySnapshotRecord("s2", "srv-growth", "sec-1", -1_000L, 10, 0, 10, 1_000L, 1_000L, "{}"),
                        // Day 0 (+3 delta from day -1 -> must NOT collapse with -1_000L!)
                        LibrarySnapshotRecord("s3", "srv-growth", "sec-1", 1_000L, 13, 0, 13, 1_300L, 1_300L, "{}"),
                        // Day +1 (+2 delta)
                        LibrarySnapshotRecord("s4", "srv-growth", "sec-1", dayMs + 5_000L, 15, 0, 15, 1_500L, 1_500L, "{}"),
                    )
                for (snap in snapshots) {
                    libraryRepo.insertSnapshot(snap).shouldBeRight()
                }

                val growth = libraryRepo.findDailyGrowth("srv-growth", "sec-1", limit = 10).shouldBeRight()
                growth.map { Triple(it.epochDay, it.added, it.removed) } shouldContainExactly
                    listOf(Triple(1L, 2L, 0L), Triple(0L, 3L, 0L), Triple(-1L, 2L, 0L))

                // Compacting snapshots older than day 1 deletes only the earlier day -1 snapshot (s1),
                // keeping s2 (day -1) and s3 (day 0).
                libraryRepo.compactSnapshots(olderThanMs = dayMs).shouldBeRight() shouldBe 1
                val remaining = libraryRepo.findSnapshots("srv-growth", "sec-1", limit = 10).shouldBeRight()
                remaining.map { it.id } shouldContainExactly listOf("s4", "s3", "s2")
            } finally {
                handle.close()
            }
        }
    })
