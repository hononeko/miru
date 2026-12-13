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
) {
    val executedSql = mutableListOf<String>()
    var connectionsOpened = 0
}

private fun fakeDataSource(state: FakeJdbcState): DataSource {
    val rs =
        Proxy.newProxyInstance(
            ResultSet::class.java.classLoader,
            arrayOf(ResultSet::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "next" -> state.hasCorrelationRow
                "getDouble" -> state.correlation ?: 0.0
                "wasNull" -> state.correlation == null
                "close" -> Unit
                else -> null
            }
        } as ResultSet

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
                    state.executedSql += args[0] as String
                    rs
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
                    state.autoCommit = args[0] as Boolean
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
        test("skips index creation and opens no connection when disabled") {
            val state = FakeJdbcState()
            PostgresStorageTuning.ensureBrinIndexIfEnabled(fakeDataSource(state), enabled = false) shouldBe null
            state.connectionsOpened shouldBe 0
            state.executedSql shouldBe emptyList()
        }

        test("creates BRIN index concurrently with autocommit restored and reports healthy correlation") {
            val state = FakeJdbcState(autoCommit = false, correlation = 0.95)
            val correlation = PostgresStorageTuning.ensureBrinIndexIfEnabled(fakeDataSource(state), enabled = true)
            correlation shouldBe 0.95
            state.autoCommit shouldBe false
            state.executedSql.size shouldBe 2
            state.executedSql[0] shouldBe
                "CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_stopped_at_brin " +
                "ON playback_history USING brin (stopped_at_ms) " +
                "WITH (pages_per_range = 32, autosummarize = on)"
        }

        test("returns low correlation and handles SQL NULL or empty pg_stats cleanly") {
            val lowState = FakeJdbcState(autoCommit = true, correlation = 0.04)
            PostgresStorageTuning.ensureBrinIndexIfEnabled(fakeDataSource(lowState), enabled = true) shouldBe 0.04
            lowState.autoCommit shouldBe true

            val nullState = FakeJdbcState(autoCommit = true, correlation = null, hasCorrelationRow = true)
            PostgresStorageTuning.ensureBrinIndexIfEnabled(fakeDataSource(nullState), enabled = true) shouldBe null

            val emptyState = FakeJdbcState(autoCommit = true, correlation = null, hasCorrelationRow = false)
            PostgresStorageTuning.ensureBrinIndexIfEnabled(fakeDataSource(emptyState), enabled = true) shouldBe null
            emptyState.executedSql.map { it.substringBefore(" ") } shouldContainExactly listOf("CREATE", "SELECT")
        }
    })
