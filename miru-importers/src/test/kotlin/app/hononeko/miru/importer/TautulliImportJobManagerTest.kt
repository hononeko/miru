package app.hononeko.miru.importer

import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.port.ImportChunkReader
import app.hononeko.miru.importer.port.StartTautulliApiImportRequest
import app.hononeko.miru.importer.port.TautulliImportJobResponse
import app.hononeko.miru.importer.port.TautulliImportJobStatus
import app.hononeko.miru.importer.port.TautulliImportPhase
import app.hononeko.miru.importer.port.TautulliImportReport
import app.hononeko.miru.persistence.port.DbWritePriorityContext
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.port.WritePriority
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import kotlin.time.Duration.Companion.seconds

private class JobManagerHarness(
    val tempDir: Path,
    val stagingDir: Path,
    val dbHandle: DatabaseHandle,
    val historyRepo: ExposedPlaybackHistoryRepository,
    val importerService: TautulliImporterService,
    val nowMs: AtomicLong,
) : AutoCloseable {
    fun createManager(
        maxUncompressedBytes: Long = 10L * 1024L * 1024L,
        maxChunkBytes: Long = 1024L * 1024L,
        maxActiveStagedUploads: Int = TautulliImportJobManager.MAX_ACTIVE_STAGED_UPLOADS,
        uploadIdleTtlMs: Long = TautulliImportJobManager.UPLOAD_IDLE_TTL_MS,
        completedJobTtlMs: Long = TautulliImportJobManager.COMPLETED_JOB_TTL_MS,
    ): TautulliImportJobManager =
        TautulliImportJobManager(
            tautulliImporterService = importerService,
            stagingDir = stagingDir,
            maxUncompressedBytes = maxUncompressedBytes,
            maxChunkBytes = maxChunkBytes,
            maxActiveStagedUploads = maxActiveStagedUploads,
            uploadIdleTtlMs = uploadIdleTtlMs,
            completedJobTtlMs = completedJobTtlMs,
            clock = nowMs::get,
        )

    fun stagedFiles(): List<Path> =
        if (!Files.exists(stagingDir)) {
            emptyList()
        } else {
            Files.list(stagingDir).use { stream -> stream.toList() }
        }

    override fun close() {
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createJobManagerHarness(): JobManagerHarness {
    val tempDir = Files.createTempDirectory("miru-job-manager-test-")
    val stagingDir = tempDir.resolve("staging")
    val dbPath = tempDir.resolve("miru.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val serverRepo = ExposedMediaServerRepository(handle)
    val userRepo = ExposedUserRepository(handle)
    val historyRepo = ExposedPlaybackHistoryRepository(handle)
    val importer =
        TautulliImporterService(
            importPort =
                MiruCanonicalHistoryImportPort(
                    mediaServerRepository = serverRepo,
                    userRepository = userRepo,
                    playbackHistoryRepository = historyRepo,
                ),
        )
    return JobManagerHarness(
        tempDir = tempDir,
        stagingDir = stagingDir,
        dbHandle = handle,
        historyRepo = historyRepo,
        importerService = importer,
        nowMs = AtomicLong(1_000_000L),
    )
}

private fun buildTautulliDbBytes(
    tempDir: Path,
    fileName: String = "source.db",
    rowCount: Int = 2,
    includeRequiredTables: Boolean = true,
): ByteArray {
    val dbFile = tempDir.resolve(fileName)
    Files.deleteIfExists(dbFile)
    DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
        conn.createStatement().use { stmt ->
            if (!includeRequiredTables) {
                stmt.executeUpdate("CREATE TABLE other (id INTEGER PRIMARY KEY)")
            } else {
                stmt.executeUpdate("CREATE TABLE users (user_id INTEGER, username TEXT, friendly_name TEXT)")
                stmt.executeUpdate(
                    "CREATE TABLE session_history (id INTEGER PRIMARY KEY, reference_id INTEGER, started INTEGER, " +
                        "stopped INTEGER, rating_key TEXT, user_id INTEGER, user TEXT, paused_counter INTEGER, " +
                        "view_offset INTEGER, media_type TEXT)",
                )
                stmt.executeUpdate("CREATE TABLE session_history_metadata (id INTEGER PRIMARY KEY, title TEXT, duration INTEGER)")
                stmt.executeUpdate("CREATE TABLE session_history_media_info (id INTEGER PRIMARY KEY, transcode_decision TEXT)")
                stmt.executeUpdate("INSERT INTO users VALUES (1, 'alice', 'Alice')")
                for (i in 1..rowCount) {
                    val started = 1_700_000_000L + i * 1_000L
                    stmt.executeUpdate(
                        "INSERT INTO session_history VALUES ($i, ${100 + i}, $started, ${started + 1800}, " +
                            "'rk-$i', 1, 'alice', 0, 1700, 'movie')",
                    )
                    stmt.executeUpdate("INSERT INTO session_history_metadata VALUES ($i, 'Movie $i', 1800)")
                    stmt.executeUpdate("INSERT INTO session_history_media_info VALUES ($i, 'direct play')")
                }
            }
        }
    }
    return Files.readAllBytes(dbFile)
}

private fun gzipBytes(raw: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    GZIPOutputStream(out).use { gz -> gz.write(raw) }
    return out.toByteArray()
}

private suspend fun awaitTerminalJob(
    manager: TautulliImportJobManager,
    jobId: String,
): TautulliImportJobResponse =
    withTimeout(10.seconds) {
        var result: TautulliImportJobResponse? = null
        while (result == null) {
            val snapshot = manager.getJob(jobId).shouldBeRight()
            if (snapshot.status != TautulliImportJobStatus.RUNNING) {
                result = snapshot
            } else {
                delay(15)
            }
        }
        result
    }

class TautulliImportJobManagerTest :
    FunSpec({
        test("validates createUpload inputs, size limits, concurrent staged upload cap, and TTL purge") {
            createJobManagerHarness().use { harness ->
                val manager = harness.createManager(maxUncompressedBytes = 4096L, uploadIdleTtlMs = 5_000L)
                try {
                    manager
                        .createUpload(fileName = "  ", contentEncoding = "identity", totalSizeBytes = null)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()
                        .fieldErrors.keys shouldBe setOf("fileName")

                    manager
                        .createUpload(fileName = "t.db", contentEncoding = "brotli", totalSizeBytes = null)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()
                        .fieldErrors.keys shouldBe setOf("contentEncoding")

                    manager
                        .createUpload(fileName = "t.db", contentEncoding = "identity", totalSizeBytes = 0L)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()
                        .fieldErrors.keys shouldBe setOf("totalSizeBytes")

                    manager
                        .createUpload(fileName = "t.db", contentEncoding = "gzip", totalSizeBytes = 4097L)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.PayloadTooLarge>()
                        .maxBytes shouldBe 4096L

                    val u1 = manager.createUpload("one.db", "identity", 1024L).shouldBeRight()
                    val u2 = manager.createUpload("two.db", "gzip", 2048L).shouldBeRight()
                    u1.maxUncompressedBytes shouldBe 4096L
                    u2.expiresAtMs shouldBe 1_005_000L

                    // Third active upload hits 409 Conflict
                    manager
                        .createUpload("three.db", "identity", 512L)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.Conflict>()

                    // Advancing clock past idle TTL purges expired uploads and their temp files
                    harness.nowMs.addAndGet(5_001L)
                    val u3 = manager.createUpload("three.db", "identity", 512L).shouldBeRight()
                    harness.stagedFiles().size shouldBe 1
                    manager.deleteUpload(u3.uploadId).shouldBeRight()
                    harness.stagedFiles().shouldBeEmpty()
                } finally {
                    manager.stop()
                }
            }
        }

        test("handles chunked identity upload, dryRun reuse, commit auto-cleanup, and invalid chunk errors") {
            createJobManagerHarness().use { harness ->
                val dbBytes = buildTautulliDbBytes(harness.tempDir, rowCount = 4)
                val manager = harness.createManager(maxChunkBytes = 4096L)
                try {
                    val upload = manager.createUpload("tautulli.db", "identity", dbBytes.size.toLong()).shouldBeRight()
                    val mid = dbBytes.size / 2
                    val part0 = dbBytes.copyOfRange(0, mid)

                    // Out-of-order and negative chunk indices fail
                    manager
                        .appendChunk(upload.uploadId, -1, ImportChunkReader.fromBytes(part0), part0.size.toLong())
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()
                    manager
                        .appendChunk(upload.uploadId, 1, ImportChunkReader.fromBytes(part0), part0.size.toLong())
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()

                    // Empty chunk fails
                    manager
                        .appendChunk(upload.uploadId, 0, ImportChunkReader.fromBytes(ByteArray(0)), 0L)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()
                    manager
                        .appendChunk(upload.uploadId, 0, ImportChunkReader.fromBytes(ByteArray(0)), null)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()

                    // Chunk larger than maxChunkBytes fails (both declared and streamed) without corrupting upload
                    val tooBigChunk = ByteArray(4097) { 1 }
                    manager
                        .appendChunk(upload.uploadId, 0, ImportChunkReader.fromBytes(tooBigChunk), tooBigChunk.size.toLong())
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.PayloadTooLarge>()
                    manager
                        .appendChunk(upload.uploadId, 0, ImportChunkReader.fromBytes(tooBigChunk), null)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.PayloadTooLarge>()

                    // Finalize with 0 bytes fails
                    manager
                        .finalizeUpload(upload.uploadId)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()

                    // Upload sequential 4 KiB chunks (exercises multi-chunk assembly)
                    val chunks = dbBytes.toList().chunked(4096).map { it.toByteArray() }
                    var expectedReceived = 0L
                    chunks.forEachIndexed { idx, chunk ->
                        val declared = if (idx == 0) chunk.size.toLong() else null
                        val res = manager.appendChunk(upload.uploadId, idx, ImportChunkReader.fromBytes(chunk), declared).shouldBeRight()
                        expectedReceived += chunk.size
                        res.receivedBytes shouldBe expectedReceived
                    }
                    expectedReceived shouldBe dbBytes.size.toLong()

                    // Start job before finalize -> 409
                    manager
                        .startJob(upload.uploadId, dryRun = true)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.Conflict>()

                    val finalized = manager.finalizeUpload(upload.uploadId).shouldBeRight()
                    finalized.ready shouldBe true
                    finalized.uncompressedBytes shouldBe dbBytes.size.toLong()

                    // Double finalize and appending after finalize -> 409
                    manager.finalizeUpload(upload.uploadId).shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
                    manager
                        .appendChunk(upload.uploadId, chunks.size, ImportChunkReader.fromBytes(part0), part0.size.toLong())
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.Conflict>()

                    // Dry-run completes and preserves staged file
                    val dryJob = manager.startJob(upload.uploadId, dryRun = true).shouldBeRight()
                    dryJob.status shouldBe TautulliImportJobStatus.RUNNING
                    val dryDone = awaitTerminalJob(manager, dryJob.jobId)
                    dryDone.status shouldBe TautulliImportJobStatus.COMPLETED
                    dryDone.report.shouldNotBeNull().historyImported shouldBe 4
                    dryDone.progress.phase shouldBe TautulliImportPhase.DONE
                    harness.stagedFiles().size shouldBe 1
                    harness.historyRepo.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 0L

                    // Commit reuses same uploadId and deletes staged file upon completion
                    val commitJob = manager.startJob(upload.uploadId, dryRun = false).shouldBeRight()
                    val commitDone = awaitTerminalJob(manager, commitJob.jobId)
                    commitDone.status shouldBe TautulliImportJobStatus.COMPLETED
                    commitDone.report.shouldNotBeNull().historyImported shouldBe 4
                    harness.stagedFiles().shouldBeEmpty()
                    harness.historyRepo.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 4L

                    // Staged upload was removed after commit
                    manager
                        .startJob(upload.uploadId, dryRun = false)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.NotFound>()
                } finally {
                    manager.stop()
                }
            }
        }

        test("decompresses gzip uploads, blocks zip-bombs, corrupt gzip, bad SQLite header, and cleans up temp files") {
            createJobManagerHarness().use { harness ->
                val dbBytes = buildTautulliDbBytes(harness.tempDir, rowCount = 3)
                val gzDbBytes = gzipBytes(dbBytes)
                val manager = harness.createManager(maxUncompressedBytes = 64L * 1024L, maxChunkBytes = 32L * 1024L)
                try {
                    // Valid gzip upload
                    val uValid = manager.createUpload("tautulli.db.gz", "gzip", null).shouldBeRight()
                    manager.appendChunk(uValid.uploadId, 0, ImportChunkReader.fromBytes(gzDbBytes), gzDbBytes.size.toLong()).shouldBeRight()
                    val finalized = manager.finalizeUpload(uValid.uploadId).shouldBeRight()
                    finalized.uncompressedBytes shouldBe dbBytes.size.toLong()
                    // .gz deleted, only .db remains
                    harness.stagedFiles().size shouldBe 1
                    harness.stagedFiles().single().fileName.toString().endsWith(".db") shouldBe true
                    manager.deleteUpload(uValid.uploadId).shouldBeRight()
                    harness.stagedFiles().shouldBeEmpty()

                    // Zip-bomb (> maxUncompressedBytes after decompression) -> 413 + deletes both .gz and partial .db
                    val bombGz = gzipBytes(ByteArray(80 * 1024) { 65 })
                    val uBomb = manager.createUpload("bomb.db.gz", "gzip", null).shouldBeRight()
                    manager.appendChunk(uBomb.uploadId, 0, ImportChunkReader.fromBytes(bombGz), bombGz.size.toLong()).shouldBeRight()
                    manager
                        .finalizeUpload(uBomb.uploadId)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.PayloadTooLarge>()
                    harness.stagedFiles().shouldBeEmpty()

                    // Corrupt gzip stream -> 400 + cleanup
                    val uBadGz = manager.createUpload("bad.db.gz", "gzip", null).shouldBeRight()
                    val junk = byteArrayOf(0x1f, 0x8b.toByte(), 0x08, 0x00, 1, 2, 3, 4)
                    manager.appendChunk(uBadGz.uploadId, 0, ImportChunkReader.fromBytes(junk), junk.size.toLong()).shouldBeRight()
                    manager
                        .finalizeUpload(uBadGz.uploadId)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()
                        .message shouldContain "gzip"
                    harness.stagedFiles().shouldBeEmpty()

                    // Empty gzip stream -> 400 + cleanup
                    val emptyGz = gzipBytes(ByteArray(0))
                    val uEmptyGz = manager.createUpload("empty.db.gz", "gzip", null).shouldBeRight()
                    manager.appendChunk(uEmptyGz.uploadId, 0, ImportChunkReader.fromBytes(emptyGz), emptyGz.size.toLong()).shouldBeRight()
                    manager
                        .finalizeUpload(uEmptyGz.uploadId)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()
                    harness.stagedFiles().shouldBeEmpty()

                    // Gzipped non-SQLite payload -> 400 + cleanup
                    val textGz = gzipBytes("not-a-sqlite-database".toByteArray())
                    val uNonSqlite = manager.createUpload("text.db.gz", "gzip", null).shouldBeRight()
                    manager.appendChunk(uNonSqlite.uploadId, 0, ImportChunkReader.fromBytes(textGz), textGz.size.toLong()).shouldBeRight()
                    manager
                        .finalizeUpload(uNonSqlite.uploadId)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()
                        .message shouldContain "Invalid SQLite"
                    harness.stagedFiles().shouldBeEmpty()

                    // Cumulative byte overflow across chunks -> 413 + deletes temp file
                    val uOverflow = manager.createUpload("overflow.db", "identity", null).shouldBeRight()
                    val chunk32k = ByteArray(32 * 1024) { 1 }
                    manager.appendChunk(uOverflow.uploadId, 0, ImportChunkReader.fromBytes(chunk32k), null).shouldBeRight()
                    manager.appendChunk(uOverflow.uploadId, 1, ImportChunkReader.fromBytes(chunk32k), null).shouldBeRight()
                    manager
                        .appendChunk(uOverflow.uploadId, 2, ImportChunkReader.fromBytes(ByteArray(1)), null)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.PayloadTooLarge>()
                    harness.stagedFiles().shouldBeEmpty()
                } finally {
                    manager.stop()
                }
            }
        }

        test("records FAILED job ProblemDetails, enforces job TTL & snapshot cap, and cleans up on deleteUpload and stop") {
            createJobManagerHarness().use { harness ->
                val badTableDb = buildTautulliDbBytes(harness.tempDir, fileName = "missing-tables.db", includeRequiredTables = false)
                val validDb = buildTautulliDbBytes(harness.tempDir, fileName = "valid.db", rowCount = 1)
                val manager = harness.createManager(completedJobTtlMs = 2_000L)
                try {
                    // Missing tables -> FAILED job with ProblemDetails
                    val uBad = manager.createUpload("missing.db", "identity", badTableDb.size.toLong()).shouldBeRight()
                    manager.appendChunk(uBad.uploadId, 0, ImportChunkReader.fromBytes(badTableDb), badTableDb.size.toLong()).shouldBeRight()
                    manager.finalizeUpload(uBad.uploadId).shouldBeRight()
                    val badJob = manager.startJob(uBad.uploadId, dryRun = false).shouldBeRight()
                    val badTerminal = awaitTerminalJob(manager, badJob.jobId)
                    badTerminal.status shouldBe TautulliImportJobStatus.FAILED
                    val badError = badTerminal.error.shouldNotBeNull()
                    badError.status shouldBe 400
                    badError.detail shouldContain "Missing required Tautulli table"

                    // TTL expires completed/failed job snapshot
                    harness.nowMs.addAndGet(2_001L)
                    manager.getJob(badJob.jobId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

                    // deleteUpload removes failed upload and cleans up
                    manager.deleteUpload(uBad.uploadId).shouldBeRight()
                    manager.deleteUpload(uBad.uploadId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

                    // stop() deletes any remaining staged temp files
                    val uPending = manager.createUpload("pending.db", "identity", validDb.size.toLong()).shouldBeRight()
                    manager.appendChunk(uPending.uploadId, 0, ImportChunkReader.fromBytes(validDb), validDb.size.toLong()).shouldBeRight()
                    harness.stagedFiles().size shouldBe 1
                    manager.stop()
                    harness.stagedFiles().shouldBeEmpty()

                    manager
                        .createUpload("after-stop.db", "identity", null)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.Conflict>()
                } finally {
                    manager.stop()
                }
            }
        }

        test("stop cancels child scope without cancelling injected parent scope and preserves restartability") {
            createJobManagerHarness().use { harness ->
                val validDb = buildTautulliDbBytes(harness.tempDir, fileName = "restart.db", rowCount = 1)
                val parentScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val manager =
                    TautulliImportJobManager(
                        tautulliImporterService = harness.importerService,
                        stagingDir = harness.stagingDir,
                        clock = { harness.nowMs.get() },
                        scope = parentScope,
                    )
                try {
                    val upload1 = manager.createUpload("first.db", "identity", validDb.size.toLong()).shouldBeRight()
                    manager.appendChunk(upload1.uploadId, 0, ImportChunkReader.fromBytes(validDb), validDb.size.toLong()).shouldBeRight()
                    manager.finalizeUpload(upload1.uploadId).shouldBeRight()
                    val job1 = manager.startJob(upload1.uploadId, dryRun = true).shouldBeRight()
                    awaitTerminalJob(manager, job1.jobId).status shouldBe TautulliImportJobStatus.COMPLETED

                    manager.stop()
                    parentScope.isActive shouldBe true

                    // Restarting after stop preserves parentScope and runs new jobs cleanly.
                    manager.start()
                    val upload2 = manager.createUpload("second.db", "identity", validDb.size.toLong()).shouldBeRight()
                    manager.appendChunk(upload2.uploadId, 0, ImportChunkReader.fromBytes(validDb), validDb.size.toLong()).shouldBeRight()
                    manager.finalizeUpload(upload2.uploadId).shouldBeRight()
                    val job2 = manager.startJob(upload2.uploadId, dryRun = true).shouldBeRight()
                    awaitTerminalJob(manager, job2.jobId).status shouldBe TautulliImportJobStatus.COMPLETED
                } finally {
                    manager.stop()
                    parentScope.cancel()
                }
            }
        }

        test("start sweeps crash-orphaned staged files while keeping unrelated files and active uploads intact") {
            createJobManagerHarness().use { harness ->
                Files.createDirectories(harness.stagingDir)
                val orphanDb = Files.writeString(harness.stagingDir.resolve("miru-tautulli-staged-crashed-1.db"), "orphan")
                val orphanGz = Files.writeString(harness.stagingDir.resolve("miru-tautulli-staged-crashed-2.db.gz"), "orphan")
                val unrelated = Files.writeString(harness.stagingDir.resolve("keep-me.txt"), "unrelated")

                val manager = harness.createManager()
                try {
                    val active = manager.createUpload("live.db", "identity", null).shouldBeRight()
                    val activeFilesBefore = harness.stagedFiles().filter { it.fileName.toString().contains(active.uploadId) }
                    activeFilesBefore.size shouldBe 1

                    manager.start()

                    Files.exists(orphanDb) shouldBe false
                    Files.exists(orphanGz) shouldBe false
                    Files.exists(unrelated) shouldBe true
                    activeFilesBefore.all { Files.exists(it) } shouldBe true
                } finally {
                    manager.stop()
                }
            }
        }

        test("executes both staged upload and live API import jobs with BACKGROUND SQLite write priority") {
            createJobManagerHarness().use { harness ->
                val dbBytes = buildTautulliDbBytes(harness.tempDir, fileName = "prio.db", rowCount = 1)
                val uploadPriority = AtomicReference<WritePriority?>(null)
                val apiPriority = AtomicReference<WritePriority?>(null)
                val mockService = mockk<TautulliImporterService>()
                val stubReport =
                    TautulliImportReport(
                        dryRun = true,
                        serverId = "srv-1",
                        usersDiscovered = 1,
                        usersUpserted = 0,
                        historyRowsRead = 1,
                        historyImported = 1,
                        historySkippedDuplicate = 0,
                        malformedRows = 0,
                        warnings = emptyList(),
                    )
                coEvery { mockService.import(any(), any(), any()) } coAnswers {
                    uploadPriority.set(currentCoroutineContext()[DbWritePriorityContext]?.priority)
                    Either.Right(stubReport)
                }
                coEvery { mockService.importFromApi(any(), any(), any(), any(), any()) } coAnswers {
                    apiPriority.set(currentCoroutineContext()[DbWritePriorityContext]?.priority)
                    Either.Right(stubReport)
                }

                val manager = TautulliImportJobManager(tautulliImporterService = mockService, stagingDir = harness.stagingDir)
                try {
                    val upload = manager.createUpload("prio.db", "identity", dbBytes.size.toLong()).shouldBeRight()
                    manager.appendChunk(upload.uploadId, 0, ImportChunkReader.fromBytes(dbBytes), dbBytes.size.toLong()).shouldBeRight()
                    manager.finalizeUpload(upload.uploadId).shouldBeRight()
                    val uploadJob = manager.startJob(upload.uploadId, dryRun = true).shouldBeRight()
                    awaitTerminalJob(manager, uploadJob.jobId).status shouldBe TautulliImportJobStatus.COMPLETED
                    uploadPriority.get() shouldBe WritePriority.BACKGROUND

                    val apiJob =
                        manager
                            .startApiJob(
                                StartTautulliApiImportRequest(
                                    baseUrl = "http://10.0.0.5:8181",
                                    apiKey = TestCredentials.apiKey(prefix = "tautulli", seed = "prio-api"),
                                    dryRun = true,
                                ),
                            ).shouldBeRight()
                    awaitTerminalJob(manager, apiJob.jobId).status shouldBe TautulliImportJobStatus.COMPLETED
                    apiPriority.get() shouldBe WritePriority.BACKGROUND
                } finally {
                    manager.stop()
                }
            }
        }
    })
