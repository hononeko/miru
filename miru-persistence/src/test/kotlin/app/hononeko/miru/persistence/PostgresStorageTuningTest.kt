package app.hononeko.miru.persistence

import app.hononeko.miru.domain.logging.LogField
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.slf4j.LoggerFactory
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import javax.sql.DataSource

private enum class FakeIndexState {
    ABSENT,
    VALID,
    INVALID,
}

private class FakeJdbcState(
    var autoCommit: Boolean = false,
    val correlation: Double? = 0.92,
    val hasCorrelationRow: Boolean = true,
    indexStates: List<FakeIndexState> = listOf(FakeIndexState.ABSENT),
    tryLockResults: List<Boolean> = listOf(true),
    val failExecuteContaining: String? = null,
    val failUnlock: Boolean = false,
    val hasTrgmRow: Boolean = true,
    val hasTrgmExtension: Boolean = true,
    val hasTrgmIndex: Boolean = true,
    val failTrgmQuery: Boolean = false,
) {
    private val remainingStates = ArrayDeque(indexStates)
    private var lastState: FakeIndexState = indexStates.lastOrNull() ?: FakeIndexState.ABSENT
    private val remainingLocks = ArrayDeque(tryLockResults)
    val executedSql = mutableListOf<String>()
    val autoCommitHistory = mutableListOf<Boolean>()
    var connectionsOpened = 0

    fun nextIndexState(): FakeIndexState {
        val next = remainingStates.removeFirstOrNull()
        if (next != null) {
            lastState = next
        }
        return lastState
    }

    fun nextTryLockResult(): Boolean = remainingLocks.removeFirstOrNull() ?: true
}

private fun fakeResultSet(
    state: FakeJdbcState,
    sql: String,
): ResultSet {
    val isStateQuery = sql.contains("indisvalid")
    val isTryLockQuery = sql.contains("pg_try_advisory_lock")
    val isUnlockQuery = sql.contains("pg_advisory_unlock")
    val isTrgmQuery = sql.contains("pg_extension")
    val indexState = if (isStateQuery) state.nextIndexState() else FakeIndexState.ABSENT
    val lockAcquired = if (isTryLockQuery) state.nextTryLockResult() else true
    return Proxy.newProxyInstance(
        ResultSet::class.java.classLoader,
        arrayOf(ResultSet::class.java),
    ) { _, method, args ->
        when (method.name) {
            "next" ->
                when {
                    isTrgmQuery -> state.hasTrgmRow
                    isStateQuery -> indexState != FakeIndexState.ABSENT
                    isTryLockQuery || isUnlockQuery -> true
                    else -> state.hasCorrelationRow
                }
            "getBoolean" ->
                when {
                    isTrgmQuery -> if ((args?.get(0) as? Int) == 1) state.hasTrgmExtension else state.hasTrgmIndex
                    isTryLockQuery -> lockAcquired
                    else -> indexState == FakeIndexState.VALID
                }
            "getDouble" -> state.correlation ?: 0.0
            "wasNull" -> state.correlation == null
            "close" -> Unit
            else -> null
        }
    } as ResultSet
}

private fun fakeStatement(state: FakeJdbcState): Statement =
    Proxy.newProxyInstance(
        Statement::class.java.classLoader,
        arrayOf(Statement::class.java),
    ) { _, method, args ->
        when (method.name) {
            "execute" -> {
                val sql = args[0] as String
                state.executedSql += sql
                if (state.failExecuteContaining != null && sql.contains(state.failExecuteContaining)) {
                    throw SQLException("simulated DDL failure: $sql")
                }
                false
            }
            "executeQuery" -> {
                val sql = args[0] as String
                state.executedSql += sql
                if (state.failTrgmQuery && sql.contains("pg_extension")) {
                    throw SQLException("simulated pg_indexes failure")
                }
                if (state.failUnlock && sql.contains("pg_advisory_unlock")) {
                    throw SQLException("simulated unlock failure")
                }
                fakeResultSet(state, sql)
            }
            "close" -> Unit
            else -> null
        }
    } as Statement

private fun fakePreparedStatement(
    state: FakeJdbcState,
    sql: String,
): PreparedStatement {
    val boundParams = mutableMapOf<Int, String>()
    return Proxy.newProxyInstance(
        PreparedStatement::class.java.classLoader,
        arrayOf(PreparedStatement::class.java),
    ) { _, method, args ->
        when (method.name) {
            "setString" -> {
                boundParams[args[0] as Int] = args[1] as String
                Unit
            }
            "executeQuery" -> {
                val rendered =
                    if (boundParams.isEmpty()) {
                        sql
                    } else {
                        "$sql [${boundParams.toSortedMap().values.joinToString(", ")}]"
                    }
                state.executedSql += rendered
                fakeResultSet(state, sql)
            }
            "close" -> Unit
            else -> null
        }
    } as PreparedStatement
}

private fun fakeDataSource(state: FakeJdbcState): DataSource {
    val stmt = fakeStatement(state)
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
                "prepareStatement" -> fakePreparedStatement(state, args[0] as String)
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
        test("skips advisory lock and DDL when disabled and BRIN index is already absent") {
            val state = FakeJdbcState(autoCommit = false, indexStates = listOf(FakeIndexState.ABSENT))
            PostgresStorageTuning.reconcileBrinIndex(fakeDataSource(state), enabled = false, statementTimeoutMs = 30_000) shouldBe null
            state.connectionsOpened shouldBe 1
            state.autoCommit shouldBe false
            state.autoCommitHistory shouldBe emptyList()
            state.executedSql.size shouldBe 1
            state.executedSql[0].contains("pg_table_is_visible") shouldBe true
        }

        test("skips advisory lock and DDL when enabled and BRIN index is already valid") {
            val state = FakeJdbcState(autoCommit = true, correlation = 0.91, indexStates = listOf(FakeIndexState.VALID))
            PostgresStorageTuning.reconcileBrinIndex(fakeDataSource(state), enabled = true, statementTimeoutMs = 30_000) shouldBe 0.91
            state.autoCommitHistory shouldBe emptyList()
            state.executedSql.size shouldBe 2
            state.executedSql[0].contains("indisvalid") shouldBe true
            state.executedSql[1].contains("pg_stats") shouldBe true
        }

        test("acquires advisory lock, lifts statement_timeout, creates BRIN index, and restores session state") {
            val state = FakeJdbcState(autoCommit = false, correlation = 0.95, indexStates = listOf(FakeIndexState.ABSENT))
            val correlation =
                PostgresStorageTuning.reconcileBrinIndex(
                    dataSource = fakeDataSource(state),
                    enabled = true,
                    statementTimeoutMs = 30_000,
                )
            correlation shouldBe 0.95
            state.autoCommit shouldBe false
            state.autoCommitHistory shouldContainExactly listOf(true, false)
            state.executedSql shouldContainExactly
                listOf(
                    state.executedSql[0],
                    "SELECT set_config('statement_timeout', ?, false) [0]",
                    "SELECT pg_try_advisory_lock(${PostgresStorageTuning.BRIN_TUNING_LOCK_KEY})",
                    state.executedSql[3],
                    "CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_stopped_at_brin " +
                        "ON playback_history USING brin (stopped_at_ms) " +
                        "WITH (pages_per_range = 32, autosummarize = on)",
                    "SELECT pg_advisory_unlock(${PostgresStorageTuning.BRIN_TUNING_LOCK_KEY})",
                    "SELECT set_config('statement_timeout', ?, false) [30000]",
                    state.executedSql[7],
                )
        }

        test("retries non-blocking pg_try_advisory_lock without holding an active query until lock is granted") {
            val state =
                FakeJdbcState(
                    autoCommit = true,
                    correlation = 0.9,
                    indexStates = listOf(FakeIndexState.ABSENT, FakeIndexState.VALID),
                    tryLockResults = listOf(false, false, true),
                )
            PostgresStorageTuning.reconcileBrinIndex(
                dataSource = fakeDataSource(state),
                enabled = true,
                lockPollIntervalMs = 1L,
            ) shouldBe 0.9
            state.executedSql.count { it == "SELECT pg_try_advisory_lock(${PostgresStorageTuning.BRIN_TUNING_LOCK_KEY})" } shouldBe 3
            state.executedSql.none { it.startsWith("CREATE INDEX") } shouldBe true
        }

        test("drops and recreates an INVALID BRIN index when enabled") {
            val state = FakeJdbcState(autoCommit = true, correlation = 0.88, indexStates = listOf(FakeIndexState.INVALID))
            PostgresStorageTuning.reconcileBrinIndex(fakeDataSource(state), enabled = true) shouldBe 0.88
            state.executedSql.any { it == "DROP INDEX CONCURRENTLY IF EXISTS idx_playback_history_stopped_at_brin" } shouldBe true
            state.executedSql.any { it.startsWith("CREATE INDEX CONCURRENTLY IF NOT EXISTS") } shouldBe true
            state.executedSql.indexOf("DROP INDEX CONCURRENTLY IF EXISTS idx_playback_history_stopped_at_brin") shouldBe 3
        }

        test("skips redundant CREATE or DROP when another replica wins the advisory lock race") {
            val enableRace =
                FakeJdbcState(
                    autoCommit = true,
                    correlation = 0.9,
                    indexStates = listOf(FakeIndexState.ABSENT, FakeIndexState.VALID),
                )
            PostgresStorageTuning.reconcileBrinIndex(fakeDataSource(enableRace), enabled = true) shouldBe 0.9
            enableRace.executedSql.none { it.startsWith("CREATE INDEX") } shouldBe true

            val disableRace =
                FakeJdbcState(
                    autoCommit = true,
                    indexStates = listOf(FakeIndexState.VALID, FakeIndexState.ABSENT),
                )
            PostgresStorageTuning.reconcileBrinIndex(fakeDataSource(disableRace), enabled = false) shouldBe null
            disableRace.executedSql.none { it.startsWith("DROP INDEX") } shouldBe true
        }

        test("drops existing BRIN index concurrently with advisory lock and timeout restored when disabled") {
            val state = FakeJdbcState(autoCommit = false, indexStates = listOf(FakeIndexState.VALID))
            PostgresStorageTuning.reconcileBrinIndex(fakeDataSource(state), enabled = false, statementTimeoutMs = 15_000) shouldBe null
            state.autoCommit shouldBe false
            state.autoCommitHistory shouldContainExactly listOf(true, false)
            state.executedSql shouldContainExactly
                listOf(
                    state.executedSql[0],
                    "SELECT set_config('statement_timeout', ?, false) [0]",
                    "SELECT pg_try_advisory_lock(${PostgresStorageTuning.BRIN_TUNING_LOCK_KEY})",
                    state.executedSql[3],
                    "DROP INDEX CONCURRENTLY IF EXISTS idx_playback_history_stopped_at_brin",
                    "SELECT pg_advisory_unlock(${PostgresStorageTuning.BRIN_TUNING_LOCK_KEY})",
                    "SELECT set_config('statement_timeout', ?, false) [15000]",
                )
        }

        test("releases advisory lock, restores session settings, and preserves primary error on DDL failure") {
            val state =
                FakeJdbcState(
                    autoCommit = false,
                    indexStates = listOf(FakeIndexState.ABSENT),
                    failExecuteContaining = "CREATE INDEX",
                    failUnlock = true,
                )
            val err =
                shouldThrow<SQLException> {
                    PostgresStorageTuning.reconcileBrinIndex(fakeDataSource(state), enabled = true, statementTimeoutMs = 30_000)
                }
            err.message shouldBe
                "simulated DDL failure: CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_stopped_at_brin " +
                "ON playback_history USING brin (stopped_at_ms) WITH (pages_per_range = 32, autosummarize = on)"
            err.suppressed.size shouldBe 1
            state.autoCommit shouldBe false
            state.executedSql.any { it == "SELECT set_config('statement_timeout', ?, false) [30000]" } shouldBe true
        }

        test("propagates cleanup failure when DDL itself succeeded") {
            val state =
                FakeJdbcState(
                    autoCommit = true,
                    indexStates = listOf(FakeIndexState.ABSENT),
                    failUnlock = true,
                )
            val err =
                shouldThrow<SQLException> {
                    PostgresStorageTuning.reconcileBrinIndex(fakeDataSource(state), enabled = true)
                }
            err.message shouldBe "simulated unlock failure"
        }

        test("returns low correlation and handles SQL NULL or empty pg_stats cleanly") {
            val lowState = FakeJdbcState(autoCommit = true, correlation = 0.04, indexStates = listOf(FakeIndexState.VALID))
            PostgresStorageTuning.reconcileBrinIndex(fakeDataSource(lowState), enabled = true) shouldBe 0.04
            lowState.autoCommit shouldBe true

            val nullState =
                FakeJdbcState(autoCommit = true, correlation = null, hasCorrelationRow = true, indexStates = listOf(FakeIndexState.VALID))
            PostgresStorageTuning.reconcileBrinIndex(fakeDataSource(nullState), enabled = true) shouldBe null

            val emptyState =
                FakeJdbcState(autoCommit = true, correlation = null, hasCorrelationRow = false, indexStates = listOf(FakeIndexState.VALID))
            PostgresStorageTuning.reconcileBrinIndex(fakeDataSource(emptyState), enabled = true) shouldBe null
        }

        test("checkHistorySearchTrgmIndex reports index presence, missing extension, missing index, and query failures") {
            val logger = LoggerFactory.getLogger(PostgresStorageTuning::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                val presentState = FakeJdbcState(hasTrgmExtension = true, hasTrgmIndex = true)
                PostgresStorageTuning.checkHistorySearchTrgmIndex(fakeDataSource(presentState)) shouldBe
                    HistorySearchTrgmStatus.INDEX_PRESENT
                appender.list.last().level shouldBe Level.INFO

                val missingExtState = FakeJdbcState(hasTrgmExtension = false, hasTrgmIndex = false)
                PostgresStorageTuning.checkHistorySearchTrgmIndex(fakeDataSource(missingExtState)) shouldBe
                    HistorySearchTrgmStatus.EXTENSION_MISSING
                missingExtState.executedSql.single().let { sql ->
                    sql shouldContain "JOIN pg_index"
                    sql shouldContain "pg_table_is_visible(t.oid)"
                    sql shouldContain "i.indisvalid = true"
                }
                appender.list.last().let { event ->
                    event.level shouldBe Level.WARN
                    event.formattedMessage shouldContain "CREATE EXTENSION IF NOT EXISTS pg_trgm"
                    event.formattedMessage shouldContain "<schema>.gin_trgm_ops"
                    event.formattedMessage shouldContain PostgresStorageTuning.SEARCH_TRGM_INDEX_NAME
                    event.argumentArray.filterIsInstance<LogField>() shouldContain LogField("pg_trgm_index_present", false)
                    event.argumentArray.filterIsInstance<LogField>() shouldContain LogField("pg_trgm_extension", false)
                }

                // Invalid (indisvalid = false) index is excluded by the SQL query and surfaced as INDEX_MISSING
                val missingOrInvalidIdxState = FakeJdbcState(hasTrgmExtension = true, hasTrgmIndex = false)
                PostgresStorageTuning.checkHistorySearchTrgmIndex(fakeDataSource(missingOrInvalidIdxState)) shouldBe
                    HistorySearchTrgmStatus.INDEX_MISSING
                appender.list.last().let { event ->
                    event.level shouldBe Level.WARN
                    event.formattedMessage shouldContain "DROP INDEX CONCURRENTLY IF EXISTS ${PostgresStorageTuning.SEARCH_TRGM_INDEX_NAME}"
                    event.formattedMessage shouldContain "CREATE INDEX CONCURRENTLY IF NOT EXISTS"
                    event.formattedMessage shouldContain "<schema>.gin_trgm_ops"
                    event.formattedMessage shouldContain PostgresStorageTuning.SEARCH_TRGM_INDEX_NAME
                    event.argumentArray.filterIsInstance<LogField>() shouldContain LogField("pg_trgm_index_present", false)
                    event.argumentArray.filterIsInstance<LogField>() shouldContain LogField("pg_trgm_extension", true)
                }

                val emptyRsState = FakeJdbcState(hasTrgmRow = false)
                PostgresStorageTuning.checkHistorySearchTrgmIndex(fakeDataSource(emptyRsState)) shouldBe
                    HistorySearchTrgmStatus.CHECK_FAILED

                val failingState = FakeJdbcState(failTrgmQuery = true)
                PostgresStorageTuning.checkHistorySearchTrgmIndex(fakeDataSource(failingState)) shouldBe
                    HistorySearchTrgmStatus.CHECK_FAILED
                appender.list.last().level shouldBe Level.WARN
            } finally {
                logger.detachAppender(appender)
            }
        }

        test("DatabaseReadinessCheck surfaces healthyDetail only when pg_trgm search index is degraded or unchecked") {
            val ds = fakeDataSource(FakeJdbcState())
            DatabaseReadinessCheck(ds, ds, HistorySearchTrgmStatus.INDEX_PRESENT).healthyDetail() shouldBe null
            DatabaseReadinessCheck(ds, ds, null).healthyDetail() shouldBe null
            DatabaseReadinessCheck(ds, ds, HistorySearchTrgmStatus.EXTENSION_MISSING).healthyDetail()!! shouldContain
                "pg_trgm extension missing"
            DatabaseReadinessCheck(ds, ds, HistorySearchTrgmStatus.INDEX_MISSING).healthyDetail()!! shouldContain
                PostgresStorageTuning.SEARCH_TRGM_INDEX_NAME
            DatabaseReadinessCheck(ds, ds, HistorySearchTrgmStatus.CHECK_FAILED).healthyDetail()!! shouldContain
                "check failed"
        }
    })
