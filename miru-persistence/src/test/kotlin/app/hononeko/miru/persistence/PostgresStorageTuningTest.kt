package app.hononeko.miru.persistence

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Statement
import javax.sql.DataSource

private class FakeJdbcState(
    var autoCommit: Boolean = false,
    val correlation: Double? = 0.92,
    val hasCorrelationRow: Boolean = true,
    val brinIndexExists: Boolean = false,
) {
    val executedSql = mutableListOf<String>()
    val autoCommitHistory = mutableListOf<Boolean>()
    var connectionsOpened = 0
}

private fun fakeDataSource(state: FakeJdbcState): DataSource {
    fun resultSetFor(sql: String): ResultSet {
        val isExistenceQuery = sql.contains("pg_indexes")
        return Proxy.newProxyInstance(
            ResultSet::class.java.classLoader,
            arrayOf(ResultSet::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "next" -> if (isExistenceQuery) state.brinIndexExists else state.hasCorrelationRow
                "getDouble" -> state.correlation ?: 0.0
                "wasNull" -> state.correlation == null
                "close" -> Unit
                else -> null
            }
        } as ResultSet
    }

    val stmt =
        Proxy.newProxyInstance(
            Statement::class.java.classLoader,
            arrayOf(Statement::class.java),
        ) { _, method, args ->
            when (method.name) {
                "execute" -> {
                    state.executedSql += args[0] as String
                    false
                }
                "executeQuery" -> {
                    val sql = args[0] as String
                    state.executedSql += sql
                    resultSetFor(sql)
                }
                "close" -> Unit
                else -> null
            }
        } as Statement

    val conn =
        Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getAutoCommit" -> state.autoCommit
                "setAutoCommit" -> {
                    val next = args[0] as Boolean
                    state.autoCommit = next
                    state.autoCommitHistory += next
                    Unit
                }
                "createStatement" -> stmt
                "close" -> Unit
                else -> null
            }
        } as Connection

    return Proxy.newProxyInstance(
        DataSource::class.java.classLoader,
        arrayOf(DataSource::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getConnection" -> {
                state.connectionsOpened++
                conn
            }
            else -> null
        }
    } as DataSource
}

class PostgresStorageTuningTest :
    FunSpec({
        test("skips DDL when disabled and BRIN index does not exist") {
            val state = FakeJdbcState(autoCommit = false, brinIndexExists = false)
            PostgresStorageTuning.reconcileBrinIndex(fakeDataSource(state), enabled = false) shouldBe null
            state.connectionsOpened shouldBe 1
            state.autoCommit shouldBe false
            state.autoCommitHistory shouldBe emptyList()
            state.executedSql.size shouldBe 1
            state.executedSql[0].contains("pg_indexes") shouldBe true
        }

        test("drops existing BRIN index concurrently with autocommit restored when disabled") {
            val state = FakeJdbcState(autoCommit = false, brinIndexExists = true)
            PostgresStorageTuning.reconcileBrinIndex(fakeDataSource(state), enabled = false) shouldBe null
            state.connectionsOpened shouldBe 1
            state.autoCommit shouldBe false
            state.autoCommitHistory shouldContainExactly listOf(true, false)
            state.executedSql.size shouldBe 2
            state.executedSql[0].contains("pg_indexes") shouldBe true
            state.executedSql[1] shouldBe "DROP INDEX CONCURRENTLY IF EXISTS idx_playback_history_stopped_at_brin"

            val autoCommitTrueState = FakeJdbcState(autoCommit = true, brinIndexExists = true)
            PostgresStorageTuning.reconcileBrinIndex(fakeDataSource(autoCommitTrueState), enabled = false) shouldBe null
            autoCommitTrueState.autoCommit shouldBe true
            autoCommitTrueState.autoCommitHistory shouldBe emptyList()
            autoCommitTrueState.executedSql[1] shouldBe "DROP INDEX CONCURRENTLY IF EXISTS idx_playback_history_stopped_at_brin"
        }

        test("creates BRIN index concurrently with autocommit restored and reports healthy correlation") {
            val state = FakeJdbcState(autoCommit = false, correlation = 0.95)
            val correlation = PostgresStorageTuning.reconcileBrinIndex(fakeDataSource(state), enabled = true)
            correlation shouldBe 0.95
            state.autoCommit shouldBe false
            state.autoCommitHistory shouldContainExactly listOf(true, false)
            state.executedSql.size shouldBe 2
            state.executedSql[0] shouldBe
                "CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_stopped_at_brin " +
                "ON playback_history USING brin (stopped_at_ms) " +
                "WITH (pages_per_range = 32, autosummarize = on)"
        }

        test("returns low correlation and handles SQL NULL or empty pg_stats cleanly") {
            val lowState = FakeJdbcState(autoCommit = true, correlation = 0.04)
            PostgresStorageTuning.reconcileBrinIndex(fakeDataSource(lowState), enabled = true) shouldBe 0.04
            lowState.autoCommit shouldBe true

            val nullState = FakeJdbcState(autoCommit = true, correlation = null, hasCorrelationRow = true)
            PostgresStorageTuning.reconcileBrinIndex(fakeDataSource(nullState), enabled = true) shouldBe null

            val emptyState = FakeJdbcState(autoCommit = true, correlation = null, hasCorrelationRow = false)
            PostgresStorageTuning.reconcileBrinIndex(fakeDataSource(emptyState), enabled = true) shouldBe null
            emptyState.executedSql.map { it.substringBefore(" ") } shouldContainExactly listOf("CREATE", "SELECT")
        }
    })
