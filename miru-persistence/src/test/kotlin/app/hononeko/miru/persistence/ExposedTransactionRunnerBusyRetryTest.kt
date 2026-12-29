package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.port.DatabaseTelemetry
import app.hononeko.miru.persistence.port.DatabaseTelemetryListener
import app.hononeko.miru.persistence.port.runAfterTransactionCommit
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import java.nio.file.Files
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private fun busyServer(id: String): MediaServerRecord =
    MediaServerRecord(
        id = id,
        name = "Busy Server $id",
        serverType = "PLEX",
        machineId = "mach-busy-$id",
        baseUrl = "http://$id.local:32400",
        createdAtMs = 1_000L,
        updatedAtMs = 1_000L,
    )

class ExposedTransactionRunnerBusyRetryTest :
    FunSpec({
        test(
            "runTopLevelTransaction retries SQLITE_BUSY, rolls back failed attempt, " +
                "discards stale post-commit hooks, and records telemetry",
        ) {
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(":memory:")).shouldBeRight()
            val busyRetries = AtomicInteger(0)
            val telemetry =
                DatabaseTelemetry(
                    listener =
                        object : DatabaseTelemetryListener {
                            override fun onBusyRetry() {
                                busyRetries.incrementAndGet()
                            }
                        },
                )
            DatabaseTelemetryRegistry.register(handle.database, telemetry)
            try {
                val runner = ExposedTransactionRunner(handle)
                val servers = ExposedMediaServerRepository(handle)
                val attempts = AtomicInteger(0)
                val executedHooks = mutableListOf<String>()

                // 1. Retries SQLITE_BUSY returned via exposedQuery().bind(), rolling back attempt 1 writes & hooks
                val result =
                    runner
                        .withTransaction("busy_retry_bound") {
                            val attempt = attempts.incrementAndGet()
                            runAfterTransactionCommit { executedHooks += "attempt-$attempt" }
                            if (attempt == 1) {
                                servers.upsert(busyServer("srv-attempt-1")).map {}.bind()
                                handle.database
                                    .exposedQuery("inject_busy") {
                                        throw SQLException("[SQLITE_BUSY] The database file is locked", null, 5)
                                    }.bind()
                            } else {
                                // Attempt 1 must have rolled back cleanly before attempt 2 runs
                                servers.findById("srv-attempt-1").bind().shouldBeNull()
                                servers.upsert(busyServer("srv-attempt-2")).map {}.bind()
                            }
                            "ok-on-attempt-$attempt"
                        }.shouldBeRight()

                result shouldBe "ok-on-attempt-2"
                attempts.get() shouldBe 2
                busyRetries.get() shouldBe 1
                executedHooks shouldContainExactly listOf("attempt-2")
                servers.findById("srv-attempt-1").shouldBeRight().shouldBeNull()
                servers.findById("srv-attempt-2").shouldBeRight().shouldNotBeNull()

                // 2. Retries direct SQLException with SQLITE_LOCKED thrown inside block
                attempts.set(0)
                executedHooks.clear()
                runner
                    .withTransaction("busy_retry_thrown") {
                        val attempt = attempts.incrementAndGet()
                        runAfterTransactionCommit { executedHooks += "thrown-attempt-$attempt" }
                        if (attempt == 1) {
                            servers.upsert(busyServer("srv-thrown-1")).map {}.bind()
                            throw SQLException("database is locked", null, 6)
                        }
                        servers.upsert(busyServer("srv-thrown-2")).map {}.bind()
                        "recovered"
                    }.shouldBeRight() shouldBe "recovered"

                attempts.get() shouldBe 2
                busyRetries.get() shouldBe 2
                executedHooks shouldContainExactly listOf("thrown-attempt-2")
                servers.findById("srv-thrown-1").shouldBeRight().shouldBeNull()
                servers.findById("srv-thrown-2").shouldBeRight().shouldNotBeNull()

                // 3. Retries swallowed SQLITE_BUSY that marked active transaction rollbackOnly
                attempts.set(0)
                executedHooks.clear()
                runner
                    .withTransaction("busy_retry_swallowed") {
                        val attempt = attempts.incrementAndGet()
                        runAfterTransactionCommit { executedHooks += "swallowed-$attempt" }
                        if (attempt == 1) {
                            servers.upsert(busyServer("srv-swallowed-1")).map {}.bind()
                            val ignored =
                                handle.database.exposedQuery("inject_busy_swallowed") {
                                    throw SQLException("SQLITE_BUSY", null, 5)
                                }
                            ignored.shouldBeLeft()
                        } else {
                            servers.upsert(busyServer("srv-swallowed-2")).map {}.bind()
                        }
                        "swallowed-recovered"
                    }.shouldBeRight() shouldBe "swallowed-recovered"

                attempts.get() shouldBe 2
                busyRetries.get() shouldBe 3
                executedHooks shouldContainExactly listOf("swallowed-2")
                servers.findById("srv-swallowed-1").shouldBeRight().shouldBeNull()
                servers.findById("srv-swallowed-2").shouldBeRight().shouldNotBeNull()

                // 3b. Retries SQLITE_BUSY even when block() maps the error to a different MiruError and raises it
                attempts.set(0)
                executedHooks.clear()
                runner
                    .withTransaction("busy_retry_mapped_left") {
                        val attempt = attempts.incrementAndGet()
                        runAfterTransactionCommit { executedHooks += "mapped-$attempt" }
                        if (attempt == 1) {
                            servers.upsert(busyServer("srv-mapped-1")).map {}.bind()
                            val err =
                                handle.database.exposedQuery("inject_busy_mapped") {
                                    throw SQLException("SQLITE_BUSY", null, 5)
                                }
                            err.shouldBeLeft()
                            raise(MiruError.Conflict("mapped conflict without cause"))
                        }
                        servers.upsert(busyServer("srv-mapped-2")).map {}.bind()
                        "mapped-recovered"
                    }.shouldBeRight() shouldBe "mapped-recovered"

                attempts.get() shouldBe 2
                busyRetries.get() shouldBe 4
                executedHooks shouldContainExactly listOf("mapped-2")
                servers.findById("srv-mapped-1").shouldBeRight().shouldBeNull()
                servers.findById("srv-mapped-2").shouldBeRight().shouldNotBeNull()

                // 4. Exhausts bounded retries (1 initial + 2 retries = 3 attempts), runs zero hooks, rolls back all writes
                attempts.set(0)
                executedHooks.clear()
                val exhausted =
                    runner
                        .withTransaction("busy_retry_exhausted") {
                            val attempt = attempts.incrementAndGet()
                            runAfterTransactionCommit { executedHooks += "exhausted-$attempt" }
                            servers.upsert(busyServer("srv-exhausted-$attempt")).map {}.bind()
                            throw SQLException("[SQLITE_BUSY] persistent lock", null, 5)
                        }.shouldBeLeft()

                exhausted.shouldBeInstanceOf<MiruError.PersistenceError>()
                attempts.get() shouldBe 3
                busyRetries.get() shouldBe 6
                executedHooks.shouldBeEmpty()
                servers.findById("srv-exhausted-1").shouldBeRight().shouldBeNull()
                servers.findById("srv-exhausted-2").shouldBeRight().shouldBeNull()
                servers.findById("srv-exhausted-3").shouldBeRight().shouldBeNull()

                // 5. Does NOT retry non-busy SQLException or read-only transactions
                attempts.set(0)
                runner
                    .withTransaction("non_busy_error") {
                        attempts.incrementAndGet()
                        throw SQLException("constraint failed", null, 19)
                    }.shouldBeLeft()
                attempts.get() shouldBe 1
                busyRetries.get() shouldBe 6

                attempts.set(0)
                runner
                    .withReadTransaction("readonly_no_retry") {
                        attempts.incrementAndGet()
                        throw SQLException("[SQLITE_BUSY] read busy", null, 5)
                    }.shouldBeLeft()
                attempts.get() shouldBe 1
                busyRetries.get() shouldBe 6
            } finally {
                DatabaseTelemetryRegistry.unregister(handle.database)
                handle.close()
            }
        }

        test("runTopLevelTransaction recovers from real file-backed SQLITE_BUSY writer lock contention") {
            val dir = Files.createTempDirectory("miru-tx-busy-retry-")
            val dbPath = dir.resolve("busy.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            val busyRetries = AtomicInteger(0)
            DatabaseTelemetryRegistry.register(
                handle.database,
                DatabaseTelemetry(
                    listener =
                        object : DatabaseTelemetryListener {
                            override fun onBusyRetry() {
                                busyRetries.incrementAndGet()
                            }
                        },
                ),
            )
            try {
                // Lower busy_timeout on the pooled connection so external writer contention raises real SQLITE_BUSY immediately
                handle.database
                    .exposedQuery("lower_busy_timeout") {
                        exec("PRAGMA busy_timeout = 1")
                    }.shouldBeRight()

                val runner = ExposedTransactionRunner(handle)
                val servers = ExposedMediaServerRepository(handle)
                val lockAcquired = CountDownLatch(1)
                val hooks = mutableListOf<String>()

                coroutineScope {
                    val externalBlocker =
                        async(Dispatchers.IO) {
                            DriverManager.getConnection("jdbc:sqlite:$dbPath").use { extConn ->
                                extConn.createStatement().use { st ->
                                    st.execute("BEGIN IMMEDIATE")
                                    lockAcquired.countDown()
                                    delay(20)
                                    st.execute("ROLLBACK")
                                }
                            }
                        }

                    lockAcquired.await(5, TimeUnit.SECONDS) shouldBe true
                    runner
                        .withTransaction("real_sqlite_busy_write") {
                            runAfterTransactionCommit { hooks += "committed" }
                            servers.upsert(busyServer("srv-real-busy")).map {}.bind()
                        }.shouldBeRight()
                    externalBlocker.await()
                }

                hooks shouldContainExactly listOf("committed")
                busyRetries.get() shouldBeGreaterThan 0
                servers.findById("srv-real-busy").shouldBeRight().shouldNotBeNull()
            } finally {
                DatabaseTelemetryRegistry.unregister(handle.database)
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
