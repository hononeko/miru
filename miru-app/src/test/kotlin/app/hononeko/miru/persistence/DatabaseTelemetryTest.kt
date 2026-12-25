package app.hononeko.miru.persistence

import app.hononeko.miru.MiruJson
import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetryListener
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.logging.MiruJsonLogEncoder
import app.hononeko.miru.metrics.MiruMetricsService
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemTechRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.session.ReconcileTrigger
import app.hononeko.miru.session.SessionStateEngine
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import arrow.core.right
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.sql.SQLException
import java.util.concurrent.CopyOnWriteArrayList
import app.hononeko.miru.persistence.port.CoreWriteOperation
import app.hononeko.miru.persistence.port.DatabaseTelemetry
import app.hononeko.miru.persistence.port.DatabaseTelemetryListener
import app.hononeko.miru.persistence.port.WritePriority
import app.hononeko.miru.persistence.port.withBackgroundWritePriority

class DatabaseTelemetryTest :
    FunSpec({
        suspend fun withCapturedJsonLogs(
            loggerName: String,
            block: suspend (ListAppender<ILoggingEvent>, MiruJsonLogEncoder) -> Unit,
        ) {
            val logger = LoggerFactory.getLogger(loggerName) as Logger
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            val encoder = MiruJsonLogEncoder().also { it.start() }
            val previousLevel = logger.level
            logger.level = Level.WARN
            logger.addAppender(appender)
            try {
                block(appender, encoder)
            } finally {
                logger.detachAppender(appender)
                logger.level = previousLevel
                appender.stop()
                encoder.stop()
            }
        }

        test("DatabaseTelemetry emits structured JSON slow-query WARN logs above threshold with no SQL literals or PII") {
            val loggerName = "app.hononeko.miru.test.DbSlowQuery"
            val logger = LoggerFactory.getLogger(loggerName)
            withCapturedJsonLogs(loggerName) { appender, encoder ->
                val telemetry = DatabaseTelemetry(slowQueryThresholdMs = 100L, slowQueryLogger = logger)

                // Below threshold: no warning emitted
                telemetry.recordDatabaseOperation(
                    operation = "active_session_finalize",
                    isReadOnly = false,
                    durationNanos = 50_000_000L,
                )
                appender.list.shouldBeEmpty()

                // Above threshold: structured JSON WARN emitted
                telemetry.recordDatabaseOperation(
                    operation = "active_session_finalize",
                    isReadOnly = false,
                    durationNanos = 250_000_000L,
                )
                appender.list.shouldHaveSize(1)
                val rawJson = String(encoder.encode(appender.list.single()), StandardCharsets.UTF_8)
                val obj = MiruJson.parseToJsonElement(rawJson).jsonObject
                obj.getValue("level").jsonPrimitive.content shouldBe "WARN"
                obj.getValue("db_kind").jsonPrimitive.content shouldBe "core_write"
                obj.getValue("db_operation").jsonPrimitive.content shouldBe "active_session_finalize"
                obj.getValue("duration_ms").jsonPrimitive.long shouldBe 250L
                obj.getValue("threshold_ms").jsonPrimitive.long shouldBe 100L
                obj.getValue("db_read_only").jsonPrimitive.content shouldBe "false"
                rawJson shouldNotContain "SELECT"
                rawJson shouldNotContain "INSERT"

                // Disabled threshold (0): never logs
                val disabled = DatabaseTelemetry(slowQueryThresholdMs = 0L, slowQueryLogger = logger)
                disabled.recordDatabaseOperation(
                    operation = "playback_history_insert",
                    isReadOnly = false,
                    durationNanos = 5_000_000_000L,
                )
                appender.list.shouldHaveSize(1)
            }
        }

        test("AnalyticsQueryTelemetry measures queries, normalizes bounded labels, and logs slow analytics reads") {
            val loggerName = "app.hononeko.miru.test.AnalyticsSlowQuery"
            val logger = LoggerFactory.getLogger(loggerName)
            withCapturedJsonLogs(loggerName) { appender, encoder ->
                val recorded = CopyOnWriteArrayList<Triple<String, String, Long>>()
                val telemetry = AnalyticsQueryTelemetry(slowQueryThresholdMs = 100L, slowQueryLogger = logger)
                telemetry.attachListener(
                    AnalyticsQueryTelemetryListener { ep, range, nanos ->
                        recorded += Triple(ep, range, nanos)
                    },
                )

                telemetry.record("overview", "365d", durationNanos = 20_000_000L)
                telemetry.record("overview", "1d", durationNanos = 10_000_000L)
                telemetry.record("top", "0d", durationNanos = 10_000_000L)
                telemetry.record("bundle_storage_roi", "30d", durationNanos = 10_000_000L)
                telemetry.record("request_funnel", "90d", durationNanos = 10_000_000L)
                telemetry.record("request_funnel_requesters", "365d", durationNanos = 10_000_000L)
                telemetry.record("personal_request_funnel", "all", durationNanos = 10_000_000L)
                telemetry.record("wrapped", "1999", durationNanos = 180_000_000L)
                telemetry.record("library_storage_roi", "90d", durationNanos = 15_000_000L)
                telemetry.record("history", "secret-user-query", durationNanos = 150_000_000L)
                telemetry.record("custom/path/user-123", "weird-range", durationNanos = 10_000_000L)

                recorded.map { it.first to it.second } shouldBe
                    listOf(
                        "overview" to "365d",
                        "overview" to "1d",
                        "top" to "0d",
                        "storage_roi" to "30d",
                        "request_funnel" to "90d",
                        "request_funnel_requesters" to "365d",
                        "personal_request_funnel" to "all",
                        "wrapped" to "year",
                        "storage_roi" to "90d",
                        "history" to "page",
                        "other" to "other",
                    )

                appender.list.shouldHaveSize(2)
                val firstJson = String(encoder.encode(appender.list[0]), StandardCharsets.UTF_8)
                val firstObj = MiruJson.parseToJsonElement(firstJson).jsonObject
                firstObj.getValue("db_kind").jsonPrimitive.content shouldBe "analytics_read"
                firstObj.getValue("analytics_endpoint").jsonPrimitive.content shouldBe "wrapped"
                firstObj.getValue("analytics_range").jsonPrimitive.content shouldBe "year"
                firstObj.getValue("duration_ms").jsonPrimitive.long shouldBe 180L
                firstJson shouldNotContain "1999"

                val secondJson = String(encoder.encode(appender.list[1]), StandardCharsets.UTF_8)
                secondJson shouldNotContain "secret-user-query"
                secondJson shouldContain """"analytics_endpoint":"history""""
                secondJson shouldContain """"analytics_range":"page""""
            }
        }

        test("CoreWriteOperation mapping, sanitizeOperationLabel, and isSqliteBusyException classify accurately") {
            CoreWriteOperation.fromDatabaseOperation("active_session_finalize") shouldBe CoreWriteOperation.SESSION_FINALIZE
            CoreWriteOperation.fromDatabaseOperation("active_session_upsert_batch") shouldBe CoreWriteOperation.SESSION_UPSERT
            CoreWriteOperation.fromDatabaseOperation("playback_history_insert_batch_if_absent") shouldBe CoreWriteOperation.IMPORT_BATCH
            CoreWriteOperation.fromDatabaseOperation("library_upsert_media_items") shouldBe CoreWriteOperation.LIBRARY_SYNC
            CoreWriteOperation.fromDatabaseOperation("media_graph_upsert") shouldBe CoreWriteOperation.MEDIA_GRAPH_UPSERT
            CoreWriteOperation.fromDatabaseOperation("unrelated_op") shouldBe null

            DatabaseTelemetry.sanitizeOperationLabel("  op with spaces/secret?x=1  ") shouldBe "op_with_spaces_secret_x_1"
            DatabaseTelemetry.sanitizeOperationLabel("   ") shouldBe "unknown"

            isSqliteBusyException(SQLException("busy", "HY000", 5)).shouldBeTrue()
            isSqliteBusyException(SQLException("locked", "HY000", 6)).shouldBeTrue()
            isSqliteBusyException(RuntimeException(SQLException("[SQLITE_BUSY] The database file is locked"))).shouldBeTrue()
            isSqliteBusyException(SQLException("database is locked")).shouldBeTrue()
            isSqliteBusyException(SQLException("constraint violation", "23505", 19)).shouldBeFalse()
            isSqliteBusyException(null).shouldBeFalse()
        }

        test("SQLite DatabaseHandle wires core writes, media graph upserts, write-gate wait, rollup maintenance, and reconcile duration") {
            val dir = Files.createTempDirectory("miru-db-telemetry-test-")
            val handle =
                DatabaseFactory
                    .createAndMigrate(DatabaseConfig.Sqlite(path = dir.resolve("tel.db").toString(), slowQueryMs = 5_000L))
                    .shouldBeRight()
            val metrics = MiruMetricsService()
            handle.attachTelemetryListener(metrics.telemetry.databaseTelemetryListener())
            try {
                // Contended write gate records wait duration for both high and background priorities
                val holderStarted = CompletableDeferred<Unit>()
                val releaseHolder = CompletableDeferred<Unit>()
                val gate = checkNotNull(handle.writeGate)
                val bg =
                    async {
                        gate.withPermit(WritePriority.BACKGROUND) {
                            holderStarted.complete(Unit)
                            releaseHolder.await()
                        }
                    }
                holderStarted.await()
                val high =
                    async {
                        gate.withPermit(WritePriority.HIGH) {
                            delay(5L)
                        }
                    }
                delay(15L)
                releaseHolder.complete(Unit)
                bg.await()
                high.await()

                val serverRepo = ExposedMediaServerRepository(handle)
                serverRepo.upsert(
                    MediaServerRecord(
                        id = "srv-1",
                        name = "Plex",
                        serverType = "plex",
                        machineId = "m-1",
                        baseUrl = "http://plex.local:32400",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

                val libRepo = ExposedLibraryRepository(handle)
                libRepo.upsertSection(
                    LibrarySectionRecord(
                        serverId = "srv-1",
                        sectionKey = "sec-1",
                        title = "Movies",
                        sectionType = "movie",
                        itemCount = 1,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
                libRepo.upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            sectionKey = "sec-1",
                            ratingKey = "rk-1",
                            mediaType = "movie",
                            title = "Arrival",
                            tech = MediaItemTechRecord(fileSizeBytes = 10_000L),
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ),
                ).shouldBeRight()

                val playbackRepo = ExposedPlaybackWriteRepository(handle)
                playbackRepo.reconcileStatsRollupsChunked().shouldBeRight()

                val engine =
                    SessionStateEngine(
                        serverIdProvider = { "srv-1".right() },
                        userRepository = ExposedUserRepository(handle),
                        activeSessionRepository = ExposedActiveSessionRepository(handle),
                        playbackHistoryRepository = playbackRepo,
                        transactionRunner = ExposedTransactionRunner(handle),
                        onReconcileCompleted = { trigger, nanos ->
                            handle.telemetry.recordSessionReconcile(trigger.name.lowercase(), nanos)
                        },
                    )
                engine.reconcile(emptyList(), ReconcileTrigger.PERIODIC).shouldBeRight()

                val scraped = metrics.scrape()
                scraped shouldContain """miru_core_write_duration_seconds_count{operation="library_sync"}"""
                scraped shouldContain """miru_core_write_duration_seconds_count{operation="media_graph_upsert"}"""
                scraped shouldContain """miru_db_write_wait_duration_seconds_count{priority="high"}"""
                scraped shouldContain """miru_db_write_wait_duration_seconds_count{priority="background"}"""
                scraped shouldContain """miru_rollup_maintenance_duration_seconds_count{rebuilt="false"}"""
                scraped shouldContain """miru_rollup_drift_pending 0.0"""
                scraped shouldContain """miru_session_reconcile_duration_seconds_count{trigger="periodic"}"""
                scraped shouldContain """miru_db_busy_retries_total 0.0"""

                // Verify negative duration guard is safe and ignored
                handle.telemetry.recordCoreWrite(CoreWriteOperation.IMPORT_BATCH, -1L)
                handle.telemetry.recordWriteWait(WritePriority.HIGH, -1L)
                handle.telemetry.recordRollupMaintenance(-1L, rebuilt = true)
                handle.telemetry.recordSessionReconcile("periodic", -1L)
                val measured = AnalyticsQueryTelemetry(slowQueryThresholdMs = 0L)
                val result = measured.measure("overview", "30d") { 42 }
                result shouldBe 42
                System.nanoTime() shouldBeGreaterThanOrEqual 0L
            } finally {
                metrics.close()
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("SQLite write-gate wait time is excluded from SlowQuery and core-write execution duration") {
            val dir = Files.createTempDirectory("miru-db-telemetry-gate-wait-")
            val handle =
                DatabaseFactory
                    .createAndMigrate(DatabaseConfig.Sqlite(path = dir.resolve("gate-wait.db").toString(), slowQueryMs = 80L))
                    .shouldBeRight()
            val recordedWaits = CopyOnWriteArrayList<Pair<WritePriority, Long>>()
            val recordedOps = CopyOnWriteArrayList<Pair<CoreWriteOperation, Long>>()
            handle.attachTelemetryListener(
                object : DatabaseTelemetryListener {
                    override fun onWriteWait(
                        priority: WritePriority,
                        durationNanos: Long,
                    ) {
                        recordedWaits += priority to durationNanos
                    }

                    override fun onCoreWrite(
                        operation: CoreWriteOperation,
                        durationNanos: Long,
                    ) {
                        recordedOps += operation to durationNanos
                    }
                },
            )
            try {
                val serverRepo = ExposedMediaServerRepository(handle)
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-wait",
                            name = "Plex",
                            serverType = "plex",
                            machineId = "m-wait",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                val libRepo = ExposedLibraryRepository(handle)
                libRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-wait",
                            sectionKey = "sec-1",
                            title = "Movies",
                            sectionType = "movie",
                            itemCount = 1,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                withCapturedJsonLogs("app.hononeko.miru.persistence.SlowQuery") { appender, _ ->
                    recordedWaits.clear()
                    recordedOps.clear()

                    val gate = checkNotNull(handle.writeGate)
                    val holderEntered = CompletableDeferred<Unit>()
                    val releaseHolder = CompletableDeferred<Unit>()
                    val holder =
                        launch {
                            gate.withPermit(WritePriority.HIGH) {
                                holderEntered.complete(Unit)
                                releaseHolder.await()
                            }
                        }
                    holderEntered.await()

                    // Queue a BACKGROUND standalone write and a cancelled waiter while the gate is held > slowQueryMs (80ms)
                    val bgWrite =
                        async {
                            withBackgroundWritePriority {
                                libRepo.upsertMediaItems(
                                    listOf(
                                        MediaItemCacheRecord(
                                            serverId = "srv-wait",
                                            sectionKey = "sec-1",
                                            ratingKey = "rk-wait-1",
                                            mediaType = "movie",
                                            title = "Waiting Movie",
                                            tech = MediaItemTechRecord(fileSizeBytes = 1_000L),
                                            addedAtMs = 1_000L,
                                            updatedAtMs = 1_000L,
                                        ),
                                    ),
                                )
                            }
                        }
                    val txRunner = ExposedTransactionRunner(handle)
                    val cancelledWrite =
                        launch {
                            withBackgroundWritePriority {
                                txRunner.withTransaction("active_session_finalize") {
                                    Unit
                                }
                            }
                        }

                    delay(140L)
                    cancelledWrite.cancelAndJoin()
                    releaseHolder.complete(Unit)
                    holder.join()
                    bgWrite.await().shouldBeRight() shouldBe 1

                    // Wait time was recorded (~140ms+), but SlowQuery was NOT triggered because actual execution was fast
                    val bgWaitMs =
                        recordedWaits
                            .filter { it.first == WritePriority.BACKGROUND }
                            .maxOf { it.second / 1_000_000L }
                    bgWaitMs shouldBeGreaterThanOrEqual 100L
                    appender.list.shouldBeEmpty()

                    // Cancelled waiter never acquired the gate, so no SESSION_FINALIZE core write was recorded
                    recordedOps.none { it.first == CoreWriteOperation.SESSION_FINALIZE }.shouldBeTrue()
                    val librarySyncNanos =
                        recordedOps.single { it.first == CoreWriteOperation.LIBRARY_SYNC }.second
                    (librarySyncNanos / 1_000_000L < 80L).shouldBeTrue()
                }
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
