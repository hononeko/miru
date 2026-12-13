package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.importer.core.HistoryBatchImportSink
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.repository.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.persistence.repository.HistoryDimensionStore
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

class SqliteWritePriorityGateTest :
    FunSpec({
        test("HIGH priority live writes preempt queued BACKGROUND batch writers") {
            val gate = SqliteWritePriorityGate()
            val order = CopyOnWriteArrayList<String>()
            val bg1Entered = CompletableDeferred<Unit>()
            val releaseBg1 = CompletableDeferred<Unit>()

            coroutineScope {
                val bg1 =
                    launch {
                        gate.withPermit(WritePriority.BACKGROUND) {
                            order += "bg-1"
                            bg1Entered.complete(Unit)
                            releaseBg1.await()
                        }
                    }
                bg1Entered.await()

                val bg2 =
                    launch {
                        gate.withPermit(WritePriority.BACKGROUND) {
                            order += "bg-2"
                        }
                    }
                val bg3 =
                    launch {
                        gate.withPermit(WritePriority.BACKGROUND) {
                            order += "bg-3"
                        }
                    }
                delay(30)
                gate.hasWaitingHighPriorityWrites().shouldBeFalse()

                val liveHigh =
                    launch {
                        gate.withPermit(WritePriority.HIGH) {
                            order += "high-live"
                        }
                    }
                delay(30)
                gate.hasWaitingHighPriorityWrites().shouldBeTrue()
                gate.yieldIfHighPriorityWaiting()

                releaseBg1.complete(Unit)
                listOf(bg1, bg2, bg3, liveHigh).forEach { it.join() }
            }

            order shouldContainExactly listOf("bg-1", "high-live", "bg-2", "bg-3")
            gate.hasWaitingHighPriorityWrites().shouldBeFalse()
        }

        test("cancelling queued waiters never leaks the writer permit") {
            val gate = SqliteWritePriorityGate()
            val holderEntered = CompletableDeferred<Unit>()
            val releaseHolder = CompletableDeferred<Unit>()

            coroutineScope {
                val holder =
                    launch {
                        gate.withPermit(WritePriority.HIGH) {
                            holderEntered.complete(Unit)
                            releaseHolder.await()
                        }
                    }
                holderEntered.await()

                val cancelledHigh = launch { gate.withPermit(WritePriority.HIGH) { error("should not run") } }
                val cancelledBg = launch { gate.withPermit(WritePriority.BACKGROUND) { error("should not run") } }
                delay(20)
                cancelledHigh.cancelAndJoin()
                cancelledBg.cancelAndJoin()

                releaseHolder.complete(Unit)
                holder.join()

                val afterCancel = gate.withPermit(WritePriority.HIGH) { "ok" }
                afterCancel shouldBe "ok"
            }
        }

        test("concurrent SQLite bulk import yields cleanly to live session writes with zero SQLITE_BUSY errors") {
            val dir = Files.createTempDirectory("miru-sqlite-priority-load-")
            try {
                val dbPath = dir.resolve("priority.db").toString()
                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath, readPoolSize = 2)).shouldBeRight().use { handle ->
                    val servers = ExposedMediaServerRepository(handle)
                    val users = ExposedUserRepository(handle)
                    val sessions = ExposedActiveSessionRepository(handle)
                    val dimStore = HistoryDimensionStore()
                    val writer = ExposedPlaybackWriteRepository(handle, dimStore)
                    val reader = ExposedHistoryReadRepository(handle, dimStore)

                    servers
                        .upsert(
                            MediaServerRecord(
                                id = "srv-prio",
                                name = "Priority Plex",
                                serverType = "PLEX",
                                machineId = "mach-prio",
                                baseUrl = "http://prio.local:32400",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    users
                        .upsert(
                            UserRecord(
                                id = "u-prio",
                                serverId = "srv-prio",
                                externalUserId = "1",
                                username = "alice",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()

                    coroutineScope {
                        val importJob =
                            async(Dispatchers.IO) {
                                val sink =
                                    HistoryBatchImportSink(
                                        playbackHistoryRepository = writer,
                                        dryRun = false,
                                        batchSize = 20,
                                    )
                                for (i in 1..200) {
                                    sink
                                        .add(
                                            PlaybackHistoryRecord(
                                                id = "imp-prio-$i",
                                                serverId = "srv-prio",
                                                userId = "u-prio",
                                                externalImportKey = "tautulli:srv-prio:$i",
                                                media =
                                                    MediaMetadataRecord(
                                                        ratingKey = "rk-$i",
                                                        mediaType = "movie",
                                                        title = "Movie $i",
                                                        durationMs = 3_600_000L,
                                                    ),
                                                player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
                                                streamTech = StreamTechRecord(streamDecision = "direct_play"),
                                                viewOffsetMs = 3_500_000L,
                                                watchedDurationSec = 3_500,
                                                completionPercent = 97.2,
                                                isWatched = true,
                                                startedAtMs = 1_750_000_000_000L + i * 1_000L,
                                                stoppedAtMs = 1_750_003_500_000L + i * 1_000L,
                                            ),
                                        ).shouldBeRight()
                                }
                                sink.flush().shouldBeRight()
                                sink.importedCount
                            }

                        val liveJobs =
                            (1..15).map { idx ->
                                async(Dispatchers.IO) {
                                    sessions
                                        .upsert(
                                            ActiveSessionRecord(
                                                serverId = "srv-prio",
                                                sessionKey = "live-sess-$idx",
                                                userId = "u-prio",
                                                media =
                                                    MediaMetadataRecord(
                                                        ratingKey = "live-rk-$idx",
                                                        mediaType = "movie",
                                                        title = "Live Movie $idx",
                                                        durationMs = 5_000_000L,
                                                    ),
                                                player = PlayerRecord(playerName = "Shield", playerPlatform = "Android TV"),
                                                streamTech = StreamTechRecord(streamDecision = "direct_play"),
                                                state = "playing",
                                                viewOffsetMs = idx * 10_000L,
                                                startedAtMs = 1_760_000_000_000L,
                                                lastSeenAtMs = 1_760_000_010_000L,
                                            ),
                                        ).shouldBeRight()
                                }
                            }

                        importJob.await() shouldBe 200
                        liveJobs.awaitAll()
                    }

                    reader.summarizeByUser(setOf("u-prio"), serverId = "srv-prio").shouldBeRight()["u-prio"]?.totalPlays shouldBe 200L
                    sessions.findAll().shouldBeRight().size shouldBe 15
                    handle.optimizeQueryPlanner().shouldBeRight()
                    handle.checkpointWalPassive().shouldBeRight()
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("DatabaseFactory builds independent PostgreSQL write and read HikariConfigs with read-only and timeout settings") {
            val pgConfig =
                DatabaseConfig.Postgres(
                    url = "jdbc:postgresql://pg-primary:5432/miru",
                    user = "miru",
                    password = "pw",
                    maxPoolSize = 6,
                    readUrl = "jdbc:postgresql://pg-replica:5432/miru",
                    readMaxPoolSize = 14,
                    statementTimeoutMs = 20_000,
                    readStatementTimeoutMs = 45_000,
                )
            val writerCfg = DatabaseFactory.buildHikariConfig(pgConfig)
            val readerCfg = DatabaseFactory.buildPostgresReadHikariConfig(pgConfig)

            writerCfg.poolName shouldBe "miru-postgres"
            writerCfg.jdbcUrl shouldBe "jdbc:postgresql://pg-primary:5432/miru"
            writerCfg.maximumPoolSize shouldBe 6
            writerCfg.minimumIdle shouldBe 2
            writerCfg.keepaliveTime shouldBe 300_000L
            writerCfg.isReadOnly.shouldBeFalse()
            writerCfg.connectionInitSql shouldBe "SET statement_timeout = 20000"
            writerCfg.dataSourceProperties.getProperty("ApplicationName") shouldBe "miru-postgres"
            writerCfg.dataSourceProperties.getProperty("tcpKeepAlive") shouldBe "true"
            writerCfg.dataSourceProperties.getProperty("connectTimeout") shouldBe "10"

            readerCfg.poolName shouldBe "miru-postgres-reader"
            readerCfg.jdbcUrl shouldBe "jdbc:postgresql://pg-replica:5432/miru"
            readerCfg.maximumPoolSize shouldBe 14
            readerCfg.minimumIdle shouldBe 2
            readerCfg.keepaliveTime shouldBe 300_000L
            readerCfg.isReadOnly.shouldBeTrue()
            readerCfg.connectionInitSql shouldContain "SET default_transaction_read_only = on"
            readerCfg.connectionInitSql shouldContain "SET statement_timeout = 45000"
            readerCfg.dataSourceProperties.getProperty("ApplicationName") shouldBe "miru-postgres-reader"
            readerCfg.dataSourceProperties.getProperty("tcpKeepAlive") shouldBe "true"
            readerCfg.dataSourceProperties.getProperty("connectTimeout") shouldBe "10"

            // minimumIdle clamps to maxPoolSize when a pool is sized to 1
            val singleConn = pgConfig.copy(maxPoolSize = 1, readMaxPoolSize = 1)
            DatabaseFactory.buildHikariConfig(singleConn).minimumIdle shouldBe 1
            DatabaseFactory.buildPostgresReadHikariConfig(singleConn).minimumIdle shouldBe 1

            // Fallback to primary URL when readUrl is blank and omit statement_timeout when 0
            val noTimeout =
                pgConfig.copy(
                    readUrl = "  ",
                    statementTimeoutMs = 0,
                    readStatementTimeoutMs = 0,
                )
            val writerNoTimeout = DatabaseFactory.buildHikariConfig(noTimeout)
            val readerNoTimeout = DatabaseFactory.buildPostgresReadHikariConfig(noTimeout)
            writerNoTimeout.connectionInitSql.shouldBeNull()
            readerNoTimeout.jdbcUrl shouldBe "jdbc:postgresql://pg-primary:5432/miru"
            readerNoTimeout.connectionInitSql shouldBe "SET default_transaction_read_only = on"
        }
    })
