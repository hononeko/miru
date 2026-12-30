package app.hononeko.miru.importer.playbackreporting

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.CanonicalExistingUserHint
import app.hononeko.miru.importer.core.CanonicalHistoryImportPort
import app.hononeko.miru.importer.core.CanonicalImportOptions
import app.hononeko.miru.importer.core.CanonicalImportRecord
import app.hononeko.miru.importer.core.CanonicalImportResult
import app.hononeko.miru.importer.core.CanonicalImportTargetServer
import app.hononeko.miru.importer.core.CanonicalImportWriter
import app.hononeko.miru.importer.core.CanonicalPlaceholderServerRequest
import app.hononeko.miru.importer.port.ImportChunkReader
import app.hononeko.miru.importer.port.PlaybackReportingFormat
import app.hononeko.miru.importer.port.PlaybackReportingImportJobStatus
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import kotlin.time.Duration.Companion.seconds

private class ByteArrayChunkReader(
    private val data: ByteArray,
) : ImportChunkReader {
    private var offset = 0

    override val isClosedForRead: Boolean
        get() = offset >= data.size

    override suspend fun readAvailable(
        dst: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (this.offset >= data.size) return -1
        val count = minOf(length, data.size - this.offset)
        System.arraycopy(data, this.offset, dst, offset, count)
        this.offset += count
        return count
    }
}

private class MinimalImportPort : CanonicalHistoryImportPort {
    override suspend fun listTargetServers(): Either<MiruError, List<CanonicalImportTargetServer>> =
        Either.Right(listOf(CanonicalImportTargetServer("jf-1", "JF", "jellyfin", "m1")))

    override suspend fun findTargetServerById(id: String): Either<MiruError, CanonicalImportTargetServer?> =
        Either.Right(if (id == "jf-1") CanonicalImportTargetServer("jf-1", "JF", "jellyfin", "m1") else null)

    override suspend fun findTargetServerByMachineId(machineId: String): Either<MiruError, CanonicalImportTargetServer?> =
        Either.Right(null)

    override suspend fun createPlaceholderServer(
        request: CanonicalPlaceholderServerRequest,
    ): Either<MiruError, CanonicalImportTargetServer> = Either.Left(MiruError.ValidationError("unexpected"))

    override suspend fun listExistingUsers(serverId: String): Either<MiruError, List<CanonicalExistingUserHint>> =
        Either.Right(emptyList())

    override suspend fun importStream(
        manifest: CanonicalImportRecord.Manifest,
        options: CanonicalImportOptions,
        produce: suspend (CanonicalImportWriter) -> Either<MiruError, Unit>,
    ): Either<MiruError, CanonicalImportResult> {
        var count = 0
        val writer =
            object : CanonicalImportWriter {
                override suspend fun emitUser(user: CanonicalImportRecord.User): Either<MiruError, Unit> = Either.Right(Unit)

                override suspend fun emitPlay(play: CanonicalImportRecord.Play): Either<MiruError, Unit> {
                    count++
                    return Either.Right(Unit)
                }
            }
        val produced = produce(writer)
        if (produced is Either.Left) return produced
        return Either.Right(
            CanonicalImportResult(
                serverId = options.serverId,
                dryRun = options.dryRun,
                source = manifest.source,
                usersDiscovered = 1,
                usersUpserted = if (options.dryRun) 0 else 1,
                playsRead = count,
                playsImported = count,
                playsSkippedDuplicate = 0,
                malformedPlays = 0,
                warnings = emptyList(),
            ),
        )
    }

    override suspend fun importRecords(
        records: Sequence<CanonicalImportRecord>,
        options: CanonicalImportOptions,
    ): Either<MiruError, CanonicalImportResult> = Either.Left(MiruError.ValidationError("unused"))

    override suspend fun notifyHistoryImported() = Unit
}

class PlaybackReportingUploadStagerAndJobManagerTest :
    FunSpec({
        test("stages gzipped TSV, detects format, enforces limits, and sweeps orphaned files") {
            val dir = Files.createTempDirectory("miru-pr-stager-")
            try {
                var nowMs = 1_000L
                val stager =
                    PlaybackReportingUploadStager(
                        stagingDir = dir,
                        maxUncompressedBytes = 10_000L,
                        maxChunkBytes = 4_000L,
                        maxActiveStagedUploads = 1,
                        uploadIdleTtlMs = 5_000L,
                        clock = { nowMs },
                    )
                val orphan = Files.createTempFile(dir, "miru-playback-reporting-staged-orphan-", ".upload")
                stager.sweepOrphanedStagedFiles() shouldBe 1
                Files.exists(orphan) shouldBe false

                val tsv =
                    (
                        listOf("2025-01-15 20:00:00", "u1", "i1", "Movie", "Dune", "DirectPlay", "Web", "Chrome", "3600")
                            .joinToString("\t") + "\n"
                    ).toByteArray()
                val gz =
                    ByteArrayOutputStream().use { out ->
                        GZIPOutputStream(out).use { it.write(tsv) }
                        out.toByteArray()
                    }
                val created = stager.createUpload("backup.tsv.gz", contentEncoding = "gzip").shouldBeRight()
                // Second upload blocked by maxActiveStagedUploads = 1
                stager.createUpload("second.tsv").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
                // Out-of-order chunk rejected
                stager.appendChunk(created.uploadId, 1, ByteArrayChunkReader(gz), gz.size.toLong()).shouldBeLeft()
                stager.appendChunk(created.uploadId, 0, ByteArrayChunkReader(gz), gz.size.toLong()).shouldBeRight()
                val finalized = stager.finalizeUpload(created.uploadId).shouldBeRight()
                finalized.ready shouldBe true
                finalized.format shouldBe PlaybackReportingFormat.TSV

                // Idle TTL purges upload after expiration
                nowMs += 6_000L
                stager.purgeExpiredUploads()
                stager.finalizeUpload(created.uploadId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

                // Rejects invalid binary payload on finalize
                val bad = stager.createUpload("junk.bin").shouldBeRight()
                val junkBytes = byteArrayOf(0x00, 0x01, 0x02, 0x03)
                stager.appendChunk(bad.uploadId, 0, ByteArrayChunkReader(junkBytes), junkBytes.size.toLong()).shouldBeRight()
                stager.finalizeUpload(bad.uploadId).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()

                // Cancelled chunk write rolls back partial bytes so a retry succeeds cleanly
                val chunk0 = (listOf("2025-01-15 20:00:00", "u1", "i1", "Movie", "Dune").joinToString("\t") + "\t").toByteArray()
                val chunk1Part = (listOf("DirectPlay", "Web").joinToString("\t") + "\t").toByteArray()
                val chunk1Full = (listOf("DirectPlay", "Web", "Chrome", "3600").joinToString("\t") + "\n").toByteArray()
                val retryUpload = stager.createUpload("retry.tsv").shouldBeRight()
                stager.appendChunk(retryUpload.uploadId, 0, ByteArrayChunkReader(chunk0), chunk0.size.toLong()).shouldBeRight()
                val cancellingReader =
                    object : ImportChunkReader {
                        private var sent = false
                        override val isClosedForRead: Boolean = false

                        override suspend fun readAvailable(
                            dst: ByteArray,
                            offset: Int,
                            length: Int,
                        ): Int {
                            if (!sent) {
                                sent = true
                                System.arraycopy(chunk1Part, 0, dst, offset, chunk1Part.size)
                                return chunk1Part.size
                            }
                            throw CancellationException("simulated mid-chunk cancel")
                        }
                    }
                val cancelled =
                    try {
                        stager.appendChunk(retryUpload.uploadId, 1, cancellingReader, null)
                        false
                    } catch (_: CancellationException) {
                        true
                    }
                cancelled shouldBe true
                val stagedFile = Files.list(dir).use { it.toList() }.single()
                Files.size(stagedFile) shouldBe chunk0.size.toLong()
                stager.appendChunk(retryUpload.uploadId, 1, ByteArrayChunkReader(chunk1Full), chunk1Full.size.toLong()).shouldBeRight()
                stager.finalizeUpload(retryUpload.uploadId).shouldBeRight().format shouldBe PlaybackReportingFormat.TSV

                // Storage errors return Either.Left(InternalError) instead of throwing
                val notADir = Files.createTempFile(dir, "not-a-dir-", ".tmp")
                val brokenStager = PlaybackReportingUploadStager(stagingDir = notADir)
                brokenStager.createUpload("x.tsv").shouldBeLeft().shouldBeInstanceOf<MiruError.InternalError>()
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("PlaybackReportingImportJobManager runs dry-run, reuses upload for commit, and validates timezone") {
            val dir = Files.createTempDirectory("miru-pr-jobs-")
            val service = PlaybackReportingImporterService(importPort = MinimalImportPort())
            val manager = PlaybackReportingImportJobManager(importerService = service, stagingDir = dir)
            manager.start()
            try {
                val tsv =
                    (
                        listOf("2025-01-15 20:00:00", "u1", "i1", "Movie", "Dune", "DirectPlay", "Web", "Chrome", "3600")
                            .joinToString("\t") + "\n"
                    ).toByteArray()
                val upload = manager.createUpload("backup.tsv").shouldBeRight()
                manager.appendChunk(upload.uploadId, 0, ByteArrayChunkReader(tsv), tsv.size.toLong()).shouldBeRight()
                manager.finalizeUpload(upload.uploadId).shouldBeRight().format shouldBe PlaybackReportingFormat.TSV

                // Invalid timezone rejected synchronously before starting job
                manager
                    .startJob(uploadId = upload.uploadId, sourceTimezone = "Invalid/TZ")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()

                val dryJob =
                    manager
                        .startJob(uploadId = upload.uploadId, dryRun = true, serverId = "jf-1", actorAccountId = "acc-1")
                        .shouldBeRight()
                val dryDone =
                    withTimeout(5.seconds) {
                        var completed: app.hononeko.miru.importer.port.PlaybackReportingImportJobResponse? = null
                        while (completed == null) {
                            val snap = manager.getJob(dryJob.jobId).shouldBeRight()
                            if (snap.status != PlaybackReportingImportJobStatus.RUNNING) {
                                completed = snap
                            } else {
                                delay(10)
                            }
                        }
                        completed
                    }
                dryDone.status shouldBe PlaybackReportingImportJobStatus.COMPLETED
                dryDone.report?.historyImported shouldBe 1

                // Dry-run preserves upload so commit can reuse it
                val commitJob =
                    manager
                        .startJob(uploadId = upload.uploadId, dryRun = false, serverId = "jf-1", actorAccountId = "acc-1")
                        .shouldBeRight()
                val commitDone =
                    withTimeout(5.seconds) {
                        var completed: app.hononeko.miru.importer.port.PlaybackReportingImportJobResponse? = null
                        while (completed == null) {
                            val snap = manager.getJob(commitJob.jobId).shouldBeRight()
                            if (snap.status != PlaybackReportingImportJobStatus.RUNNING) {
                                completed = snap
                            } else {
                                delay(10)
                            }
                        }
                        completed
                    }
                commitDone.status shouldBe PlaybackReportingImportJobStatus.COMPLETED
                manager.cancelOrDeleteJob(commitJob.jobId).shouldBeRight()
            } finally {
                manager.stop()
                dir.toFile().deleteRecursively()
            }
        }
    })
