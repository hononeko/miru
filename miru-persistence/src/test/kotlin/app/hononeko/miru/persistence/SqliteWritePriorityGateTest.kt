package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.SessionFinalizationOutcome
import app.hononeko.miru.persistence.model.SessionFinalizationRequest
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.WebhookDeliveryRecord
import app.hononeko.miru.persistence.model.WebhookDeliveryStatus
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.exposed.ExposedWebhookDeliveryRepository
import app.hononeko.miru.persistence.exposed.ExposedWebhookTargetRepository
import app.hononeko.miru.persistence.exposed.HistoryDimensionStore
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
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
import java.util.concurrent.atomic.AtomicInteger
import app.hononeko.miru.persistence.port.DatabaseTelemetryListener
import app.hononeko.miru.persistence.port.SqliteWritePriorityGate
import app.hononeko.miru.persistence.port.WritePriority
import app.hononeko.miru.persistence.port.withBackgroundWritePriority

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
                                var imported = 0
                                val batch = ArrayList<PlaybackHistoryRecord>(20)
                                for (i in 1..200) {
                                    batch +=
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
                                        )
                                    if (batch.size == 20) {
                                        imported +=
                                            withBackgroundWritePriority {
                                                writer.insertBatchIfAbsentByImportKey(batch)
                                            }.shouldBeRight()
                                        batch.clear()
                                    }
                                }
                                if (batch.isNotEmpty()) {
                                    imported +=
                                        withBackgroundWritePriority {
                                            writer.insertBatchIfAbsentByImportKey(batch)
                                        }.shouldBeRight()
                                }
                                imported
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

        test("ExposedWebhookDeliveryRepository avoids writer gate on no-op prune and combines final write plus prune") {
            val dir = Files.createTempDirectory("miru-sqlite-webhook-prune-")
            try {
                val dbPath = dir.resolve("webhook-prune.db").toString()
                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath, readPoolSize = 2)).shouldBeRight().use { handle ->
                    val targets = ExposedWebhookTargetRepository(handle)
                    val deliveries = ExposedWebhookDeliveryRepository(handle)

                    targets
                        .insert(
                            WebhookTargetRecord(
                                id = "wh-opt",
                                name = "Opt Hook",
                                url = "http://hook.local/events",
                                subscribedEvents = listOf(WebhookEventType.PLAYBACK_STARTED),
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()

                    val writeGateAcquisitions = AtomicInteger(0)
                    handle.attachTelemetryListener(
                        object : DatabaseTelemetryListener {
                            override fun onWriteWait(
                                priority: WritePriority,
                                durationNanos: Long,
                            ) {
                                writeGateAcquisitions.incrementAndGet()
                            }
                        },
                    )

                    fun sampleDelivery(
                        id: String,
                        createdAtMs: Long,
                        status: WebhookDeliveryStatus = WebhookDeliveryStatus.DELIVERED,
                    ) = WebhookDeliveryRecord(
                        id = id,
                        targetId = "wh-opt",
                        targetName = "Opt Hook",
                        eventId = "evt-$id",
                        eventType = "playback.started",
                        status = status,
                        attemptCount = 1,
                        httpStatus = 200,
                        durationMs = 15,
                        errorMessage = null,
                        createdAtMs = createdAtMs,
                        completedAtMs = createdAtMs + 15L,
                    )

                    // No-op prune when table is empty never touches the SQLite writer gate
                    deliveries.pruneOldest(maxRows = 2).shouldBeRight() shouldBe 0
                    writeGateAcquisitions.get() shouldBe 0

                    // recordFinalDelivery persists and checks/prunes in a single writer-gate acquisition
                    deliveries
                        .recordFinalDelivery(sampleDelivery("d-1", 1_000L), alreadyInserted = false, maxRetainedRows = 2)
                        .shouldBeRight() shouldBe 0
                    deliveries
                        .recordFinalDelivery(sampleDelivery("d-2", 2_000L), alreadyInserted = false, maxRetainedRows = 2)
                        .shouldBeRight() shouldBe 0
                    writeGateAcquisitions.get() shouldBe 2

                    // No-op prune at exact cap still uses read pool only (0 write acquisitions)
                    deliveries.pruneOldest(maxRows = 2).shouldBeRight() shouldBe 0
                    writeGateAcquisitions.get() shouldBe 2

                    // Third final delivery inserts and prunes oldest row in ONE writer-gate acquisition
                    deliveries
                        .recordFinalDelivery(sampleDelivery("d-3", 3_000L), alreadyInserted = false, maxRetainedRows = 2)
                        .shouldBeRight() shouldBe 1
                    writeGateAcquisitions.get() shouldBe 3

                    val retained = deliveries.query().shouldBeRight()
                    retained.totalCount shouldBe 2L
                    retained.items.map { it.id } shouldContainExactly listOf("d-3", "d-2")
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("concurrent live finalization, library sync, webhook logging, import, and history reads incur zero SQLITE_BUSY") {
            val dir = Files.createTempDirectory("miru-sqlite-multi-stress-")
            try {
                val dbPath = dir.resolve("multi-stress.db").toString()
                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath, readPoolSize = 3)).shouldBeRight().use { handle ->
                    val servers = ExposedMediaServerRepository(handle)
                    val users = ExposedUserRepository(handle)
                    val sessions = ExposedActiveSessionRepository(handle)
                    val libraries = ExposedLibraryRepository(handle)
                    val webhookTargets = ExposedWebhookTargetRepository(handle)
                    val webhookDeliveries = ExposedWebhookDeliveryRepository(handle)
                    val dimStore = HistoryDimensionStore()
                    val writer = ExposedPlaybackWriteRepository(handle, dimStore)
                    val reader = ExposedHistoryReadRepository(handle, dimStore)

                    val highWaits = AtomicInteger(0)
                    val backgroundWaits = AtomicInteger(0)
                    val busyRetries = AtomicInteger(0)
                    handle.attachTelemetryListener(
                        object : DatabaseTelemetryListener {
                            override fun onWriteWait(
                                priority: WritePriority,
                                durationNanos: Long,
                            ) {
                                when (priority) {
                                    WritePriority.HIGH -> highWaits.incrementAndGet()
                                    WritePriority.BACKGROUND -> backgroundWaits.incrementAndGet()
                                }
                            }

                            override fun onBusyRetry() {
                                busyRetries.incrementAndGet()
                            }
                        },
                    )

                    servers
                        .upsert(
                            MediaServerRecord(
                                id = "srv-stress",
                                name = "Stress Plex",
                                serverType = "PLEX",
                                machineId = "mach-stress",
                                baseUrl = "http://stress.local:32400",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    users
                        .upsert(
                            UserRecord(
                                id = "u-stress",
                                serverId = "srv-stress",
                                externalUserId = "1",
                                username = "alice",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    libraries
                        .upsertSection(
                            LibrarySectionRecord(
                                serverId = "srv-stress",
                                sectionKey = "1",
                                title = "Movies",
                                sectionType = "movie",
                                itemCount = 0,
                                childCount = 0,
                                leafCount = 0,
                                totalSizeBytes = 0L,
                                totalDurationMs = 0L,
                                lastSyncedAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    webhookTargets
                        .insert(
                            WebhookTargetRecord(
                                id = "wh-stress",
                                name = "Stress Hook",
                                url = "http://hook.local/stress",
                                subscribedEvents = listOf(WebhookEventType.PLAYBACK_STOPPED),
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()

                    val livePlayCount = 30
                    val importPlayCount = 120
                    val libraryBatchCount = 8
                    val libraryBatchSize = 25
                    val webhookDeliveryCount = 40
                    val webhookRetentionCap = 20

                    coroutineScope {
                        // 1) HIGH-priority live active-session upserts + atomic session finalizations (writes rollups)
                        val liveFinalizerJob =
                            async(Dispatchers.IO) {
                                for (i in 1..livePlayCount) {
                                    val startedAt = 1_760_000_000_000L + i * 10_000L
                                    val stoppedAt = startedAt + 3_600_000L
                                    val active =
                                        ActiveSessionRecord(
                                            serverId = "srv-stress",
                                            sessionKey = "live-sess-$i",
                                            userId = "u-stress",
                                            media =
                                                MediaMetadataRecord(
                                                    ratingKey = "live-rk-$i",
                                                    mediaType = "movie",
                                                    title = "Live Film $i",
                                                    year = 2024,
                                                    durationMs = 4_000_000L,
                                                    librarySectionKey = "1",
                                                    providerGuid = "tmdb://${10_000 + i}",
                                                ),
                                            player =
                                                PlayerRecord(
                                                    playerName = "Apple TV",
                                                    playerPlatform = "tvOS",
                                                    playerMachineId = "atv-stress",
                                                ),
                                            streamTech = StreamTechRecord(streamDecision = "direct_play"),
                                            state = "playing",
                                            viewOffsetMs = 3_600_000L,
                                            startedAtMs = startedAt,
                                            lastSeenAtMs = stoppedAt,
                                        )
                                    sessions.upsert(active).shouldBeRight()
                                    val outcome =
                                        writer
                                            .finalizeActiveSession(
                                                request =
                                                    SessionFinalizationRequest(
                                                        session = active,
                                                        watchedDurationSec = 3_600,
                                                        pausedDurationSec = 0,
                                                        completionPercent = 90.0,
                                                        isWatched = true,
                                                        peakStreamTech = active.streamTech,
                                                        stoppedAtMs = stoppedAt,
                                                        minPlayDurationSeconds = 60,
                                                        resumeMergeWindowSeconds = 0,
                                                        watchedThresholdPercent = 85,
                                                    ),
                                                historyIdGenerator = { "live-hist-$i" },
                                            ).shouldBeRight()
                                    outcome.shouldBeInstanceOf<SessionFinalizationOutcome.Inserted>()
                                }
                            }

                        // 2) BACKGROUND-priority library sync batches (writes media_items_cache + MediaGraphStore)
                        val librarySyncJob =
                            async(Dispatchers.IO) {
                                withBackgroundWritePriority {
                                    for (batchIdx in 0 until libraryBatchCount) {
                                        val items =
                                            (0 until libraryBatchSize).map { itemIdx ->
                                                val seq = batchIdx * libraryBatchSize + itemIdx + 1
                                                MediaItemCacheRecord(
                                                    serverId = "srv-stress",
                                                    ratingKey = "lib-rk-$seq",
                                                    sectionKey = "1",
                                                    mediaType = "movie",
                                                    title = "Library Movie $seq",
                                                    year = 2020 + (seq % 6),
                                                    durationMs = 5_400_000L,
                                                    addedAtMs = 1_750_000_000_000L + seq * 1_000L,
                                                    updatedAtMs = 1_750_000_000_000L + seq * 1_000L,
                                                    providerGuid = "tmdb://${50_000 + seq}",
                                                )
                                            }
                                        libraries.upsertMediaItems(items).shouldBeRight() shouldBe libraryBatchSize
                                    }
                                }
                            }

                        // 3) BACKGROUND-priority webhook delivery logging + retention pruning
                        val webhookLogJob =
                            async(Dispatchers.IO) {
                                withBackgroundWritePriority {
                                    for (i in 1..webhookDeliveryCount) {
                                        val createdAt = 1_760_100_000_000L + i * 100L
                                        webhookDeliveries
                                            .recordFinalDelivery(
                                                record =
                                                    WebhookDeliveryRecord(
                                                        id = "wh-del-$i",
                                                        targetId = "wh-stress",
                                                        targetName = "Stress Hook",
                                                        eventId = "wh-evt-$i",
                                                        eventType = "playback.stopped",
                                                        status = WebhookDeliveryStatus.DELIVERED,
                                                        attemptCount = 1,
                                                        httpStatus = 200,
                                                        durationMs = 20,
                                                        errorMessage = null,
                                                        createdAtMs = createdAt,
                                                        completedAtMs = createdAt + 20L,
                                                    ),
                                                alreadyInserted = false,
                                                maxRetainedRows = webhookRetentionCap,
                                            ).shouldBeRight()
                                    }
                                }
                            }

                        // 4) BACKGROUND-priority bulk history import
                        val importJob =
                            async(Dispatchers.IO) {
                                var imported = 0
                                val batch = ArrayList<PlaybackHistoryRecord>(24)
                                for (i in 1..importPlayCount) {
                                    batch +=
                                        PlaybackHistoryRecord(
                                            id = "imp-stress-$i",
                                            serverId = "srv-stress",
                                            userId = "u-stress",
                                            externalImportKey = "tautulli:srv-stress:$i",
                                            media =
                                                MediaMetadataRecord(
                                                    ratingKey = "imp-rk-$i",
                                                    mediaType = "movie",
                                                    title = "Imported Movie $i",
                                                    durationMs = 3_600_000L,
                                                    librarySectionKey = "1",
                                                ),
                                            player = PlayerRecord(playerName = "Web", playerPlatform = "Chrome"),
                                            streamTech = StreamTechRecord(streamDecision = "direct_play"),
                                            viewOffsetMs = 3_500_000L,
                                            watchedDurationSec = 3_500,
                                            completionPercent = 97.2,
                                            isWatched = true,
                                            startedAtMs = 1_740_000_000_000L + i * 1_000L,
                                            stoppedAtMs = 1_740_003_500_000L + i * 1_000L,
                                        )
                                    if (batch.size == 24) {
                                        imported +=
                                            withBackgroundWritePriority {
                                                writer.insertBatchIfAbsentByImportKey(batch)
                                            }.shouldBeRight()
                                        batch.clear()
                                    }
                                }
                                if (batch.isNotEmpty()) {
                                    imported +=
                                        withBackgroundWritePriority {
                                            writer.insertBatchIfAbsentByImportKey(batch)
                                        }.shouldBeRight()
                                }
                                imported
                            }

                        // 5) Lock-free concurrent WAL reads across history, library, and webhook delivery tables
                        val readerJobs =
                            (1..6).map {
                                async(Dispatchers.IO) {
                                    repeat(20) {
                                        reader.query(HistoryFilter(serverId = "srv-stress", limit = 25, offset = 0)).shouldBeRight()
                                        libraries.findAllSections().shouldBeRight()
                                        webhookDeliveries.query().shouldBeRight()
                                        sessions.findAll().shouldBeRight()
                                    }
                                }
                            }

                        liveFinalizerJob.await()
                        librarySyncJob.await()
                        webhookLogJob.await()
                        importJob.await() shouldBe importPlayCount
                        readerJobs.awaitAll()
                    }

                    busyRetries.get() shouldBe 0
                    highWaits.get() shouldBeGreaterThan 0
                    backgroundWaits.get() shouldBeGreaterThan 0

                    val expectedTotalPlays = (livePlayCount + importPlayCount).toLong()
                    reader
                        .query(HistoryFilter(serverId = "srv-stress", limit = 10, offset = 0))
                        .shouldBeRight()
                        .totalCount shouldBe expectedTotalPlays
                    reader
                        .summarizeByUser(setOf("u-stress"), serverId = "srv-stress")
                        .shouldBeRight()["u-stress"]
                        ?.totalPlays shouldBe expectedTotalPlays
                    sessions.findAll().shouldBeRight().size shouldBe 0
                    libraries.findCachedRatingKeys("srv-stress", "1").shouldBeRight().size shouldBe (libraryBatchCount * libraryBatchSize)
                    webhookDeliveries.query().shouldBeRight().totalCount shouldBe webhookRetentionCap.toLong()
                    writer.reconcileStatsRollupsIfNeeded().shouldBeRight() shouldBe false
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
