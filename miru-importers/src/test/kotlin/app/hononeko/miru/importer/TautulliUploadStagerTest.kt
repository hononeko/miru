package app.hononeko.miru.importer

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.port.ImportChunkReader
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPOutputStream

private fun createMinimalSqliteBytes(dir: Path): ByteArray {
    val dbFile = dir.resolve("minimal.db")
    Files.deleteIfExists(dbFile)
    DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
        conn.createStatement().use { it.executeUpdate("CREATE TABLE t (id INTEGER PRIMARY KEY)") }
    }
    return Files.readAllBytes(dbFile)
}

private fun gzip(bytes: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    GZIPOutputStream(out).use { it.write(bytes) }
    return out.toByteArray()
}

private fun listFiles(dir: Path): List<Path> =
    if (!Files.exists(dir)) emptyList() else Files.list(dir).use { it.toList() }

class TautulliUploadStagerTest :
    FunSpec({
        test("validates upload creation, chunk bounds, gzip decompression, SQLite header, and TTL eviction") {
            val dir = Files.createTempDirectory("miru-stager-test-")
            val stagingDir = dir.resolve("staging")
            val nowMs = AtomicLong(100_000L)
            val stopped = AtomicBoolean(false)
            val stager =
                TautulliUploadStager(
                    stagingDir = stagingDir,
                    maxUncompressedBytes = 64L * 1024L,
                    maxChunkBytes = 32L * 1024L,
                    maxActiveStagedUploads = 2,
                    uploadIdleTtlMs = 5_000L,
                    clock = nowMs::get,
                    isStopped = stopped::get,
                )

            try {
                // Stopped stager rejects createUpload
                stopped.set(true)
                stager.createUpload("a.db").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
                stopped.set(false)

                // Invalid inputs rejected
                stager.createUpload("   ").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                stager.createUpload("a.db", contentEncoding = "zstd").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                stager.createUpload("a.db", totalSizeBytes = 0L).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                stager.createUpload("a.db", totalSizeBytes = 100_000L).shouldBeLeft().shouldBeInstanceOf<MiruError.PayloadTooLarge>()

                // Valid gzip upload lifecycle
                val sqliteBytes = createMinimalSqliteBytes(dir)
                val gzBytes = gzip(sqliteBytes)
                val u1 = stager.createUpload("tautulli.db.gz", contentEncoding = "gzip").shouldBeRight()
                stager.appendChunk(u1.uploadId, 0, ImportChunkReader.fromBytes(gzBytes), gzBytes.size.toLong()).shouldBeRight()
                val finalized = stager.finalizeUpload(u1.uploadId).shouldBeRight()
                finalized.ready shouldBe true
                finalized.uncompressedBytes shouldBe sqliteBytes.size.toLong()
                listFiles(stagingDir) shouldHaveSize 1

                // withReadyUpload binds/completes dryRun (preserves file) then commit (deletes file)
                stager
                    .withReadyUpload(u1.uploadId) { path ->
                        Files.exists(path) shouldBe true
                        stager.bindActiveJob(u1.uploadId, "job-dry")
                        Either.Right("ok")
                    }.shouldBeRight()
                // Busy upload rejects concurrent job
                stager.withReadyUpload(u1.uploadId) { Either.Right("dup") }.shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
                stager.completeUploadJob(u1.uploadId, "job-dry", deleteAfterCommit = false)
                listFiles(stagingDir) shouldHaveSize 1

                stager
                    .withReadyUpload(u1.uploadId) {
                        stager.bindActiveJob(u1.uploadId, "job-commit")
                        Either.Right("ok")
                    }.shouldBeRight()
                stager.completeUploadJob(u1.uploadId, "job-commit", deleteAfterCommit = true)
                listFiles(stagingDir).shouldBeEmpty()

                // Declared overflow across chunks deletes staged file
                val uOverflow = stager.createUpload("big.db", contentEncoding = "identity").shouldBeRight()
                val chunk = ByteArray(32 * 1024) { 7 }
                stager.appendChunk(uOverflow.uploadId, 0, ImportChunkReader.fromBytes(chunk), chunk.size.toLong()).shouldBeRight()
                stager.appendChunk(uOverflow.uploadId, 1, ImportChunkReader.fromBytes(chunk), chunk.size.toLong()).shouldBeRight()
                stager
                    .appendChunk(uOverflow.uploadId, 2, ImportChunkReader.fromBytes(ByteArray(1)), 1L)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.PayloadTooLarge>()
                listFiles(stagingDir).shouldBeEmpty()

                // TTL purges idle uploads
                val uIdle = stager.createUpload("idle.db", contentEncoding = "identity").shouldBeRight()
                listFiles(stagingDir) shouldHaveSize 1
                nowMs.addAndGet(5_001L)
                stager.purgeExpiredUploads()
                listFiles(stagingDir).shouldBeEmpty()
                stager.finalizeUpload(uIdle.uploadId).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("defers file deletion when active job cancellation times out on deleteUpload and cleanupAllOnStop, and sweeps orphans") {
            val dir = Files.createTempDirectory("miru-stager-defer-test-")
            val stagingDir = dir.resolve("staging")
            val stopped = AtomicBoolean(false)
            val stager =
                TautulliUploadStager(
                    stagingDir = stagingDir,
                    isStopped = stopped::get,
                )

            try {
                // Sweep returns 0 when staging dir does not exist yet
                stager.sweepOrphanedStagedFiles() shouldBe 0

                val sqliteBytes = createMinimalSqliteBytes(dir)
                val u1 = stager.createUpload("one.db", "identity").shouldBeRight()
                stager.appendChunk(u1.uploadId, 0, ImportChunkReader.fromBytes(sqliteBytes), sqliteBytes.size.toLong()).shouldBeRight()
                stager.finalizeUpload(u1.uploadId).shouldBeRight()
                stager.bindActiveJob(u1.uploadId, "job-stuck-1")

                val stuckJob1 = CompletableDeferred<Unit>()
                stager.deleteUpload(u1.uploadId) { stuckJob1 }.shouldBeRight()
                // File still exists until stuckJob1 completes
                listFiles(stagingDir) shouldHaveSize 1
                stuckJob1.complete(Unit)
                listFiles(stagingDir).shouldBeEmpty()

                // Orphan sweep cleans orphaned files while preserving active uploads & unrelated files
                val u2 = stager.createUpload("two.db", "identity").shouldBeRight()
                stager.appendChunk(u2.uploadId, 0, ImportChunkReader.fromBytes(sqliteBytes), sqliteBytes.size.toLong()).shouldBeRight()
                stager.finalizeUpload(u2.uploadId).shouldBeRight()
                stager.bindActiveJob(u2.uploadId, "job-stuck-2")

                val orphan = Files.writeString(stagingDir.resolve("miru-tautulli-staged-old.db"), "orphan")
                val unrelated = Files.writeString(stagingDir.resolve("notes.txt"), "keep")
                stager.sweepOrphanedStagedFiles() shouldBe 1
                Files.exists(orphan) shouldBe false
                Files.exists(unrelated) shouldBe true

                // cleanupAllOnStop defers deletion for incomplete job and removes idle uploads immediately
                val u3 = stager.createUpload("three.db", "identity").shouldBeRight()
                val stuckJob2 = CompletableDeferred<Unit>()
                stopped.set(true)
                stager.cleanupAllOnStop(mapOf<String, Job>("job-stuck-2" to stuckJob2))
                // u3 deleted immediately; u2 file still present alongside notes.txt
                listFiles(stagingDir).map { it.fileName.toString() }.any { it.contains(u3.uploadId) } shouldBe false
                listFiles(stagingDir).map { it.fileName.toString() }.any { it.contains(u2.uploadId) } shouldBe true
                stuckJob2.complete(Unit)
                listFiles(stagingDir).map { it.fileName.toString() } shouldBe listOf("notes.txt")

                // Invalid gzip upload error message check
                stopped.set(false)
                val bad = stager.createUpload("bad.db.gz", "gzip").shouldBeRight()
                stager.appendChunk(bad.uploadId, 0, ImportChunkReader.fromBytes(byteArrayOf(1, 2, 3)), 3L).shouldBeRight()
                stager
                    .finalizeUpload(bad.uploadId)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                    .message shouldContain "gzip"
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
