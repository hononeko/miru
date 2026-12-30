package app.hononeko.miru.importer.streamystats

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.port.ImportChunkReader
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

private fun chunkReaderOf(bytes: ByteArray): ImportChunkReader =
    object : ImportChunkReader {
        private var offset = 0
        override val isClosedForRead: Boolean get() = offset >= bytes.size

        override suspend fun readAvailable(
            dst: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            if (isClosedForRead) return -1
            val count = minOf(length, bytes.size - this.offset)
            System.arraycopy(bytes, this.offset, dst, offset, count)
            this.offset += count
            return count
        }
    }

private fun gzipBytesStager(raw: ByteArray): ByteArray =
    ByteArrayOutputStream().use { out ->
        GZIPOutputStream(out).use { it.write(raw) }
        out.toByteArray()
    }

class StreamystatsUploadStagerTest :
    FunSpec({
        test("supports identity and gzip chunked upload, validation, TTL purge, orphan sweep, and cleanup") {
            val stagingDir = Files.createTempDirectory("miru-streamystats-stager-")
            var nowMs = 1_000L
            try {
                val stager =
                    StreamystatsUploadStager(
                        stagingDir = stagingDir,
                        maxUncompressedBytes = 10_000L,
                        maxChunkBytes = 4_096L,
                        maxActiveStagedUploads = 1,
                        uploadIdleTtlMs = 500L,
                        clock = { nowMs },
                    )

                // Invalid encoding & blank filename
                stager.createUpload("  ").shouldBeLeft()
                stager.createUpload("b.json", contentEncoding = "br").shouldBeLeft()

                // Create gzip upload and test active cap
                val created = stager.createUpload("backup.json.gz", contentEncoding = "gzip").shouldBeRight()
                stager.createUpload("second.json").shouldBeLeft().message shouldContain "Maximum"

                // Out-of-order chunk rejected
                stager.appendChunk(created.uploadId, 1, chunkReaderOf(byteArrayOf(1)), 1L).shouldBeLeft()

                val gz = gzipBytesStager("""{"sessions":[]}""".toByteArray(Charsets.UTF_8))
                stager.appendChunk(created.uploadId, 0, chunkReaderOf(gz), gz.size.toLong()).shouldBeRight()
                val finalized = stager.finalizeUpload(created.uploadId).shouldBeRight()
                finalized.ready shouldBe true
                finalized.uncompressedBytes shouldBe 15L

                // Orphan file swept while active upload preserved
                val orphan = Files.createTempFile(stagingDir, "miru-streamystats-staged-orphan-", ".json")
                stager.sweepOrphanedStagedFiles() shouldBe 1
                Files.exists(orphan) shouldBe false

                // Ready upload still accessible before TTL expiry
                stager.withReadyUpload(created.uploadId) { path ->
                    StreamystatsBackupReader.validateJsonObjectHeader(path)
                }.shouldBeRight()

                // Advance clock past TTL -> purged automatically
                nowMs += 1_000L
                stager.purgeExpiredUploads()
                stager.withReadyUpload(created.uploadId) {
                    StreamystatsBackupReader.validateJsonObjectHeader(it)
                }.shouldBeLeft()

                // Non-JSON payload fails finalize and deletes upload
                val bad = stager.createUpload("sqlite.db", contentEncoding = "identity").shouldBeRight()
                val sqlBytes = "SQLite format 3\u0000".toByteArray()
                stager.appendChunk(bad.uploadId, 0, chunkReaderOf(sqlBytes), sqlBytes.size.toLong()).shouldBeRight()
                stager.finalizeUpload(bad.uploadId).shouldBeLeft().message shouldContain "JSON backup"
            } finally {
                stagingDir.toFile().deleteRecursively()
            }
        }

        test("returns InternalError when stagingDir cannot be created and cleans up temp files on cancellation") {
            val rootDir = Files.createTempDirectory("miru-streamystats-stager-err-")
            try {
                // stagingDir pointing at a regular file fails Files.createDirectories -> Either.Left(InternalError)
                val blockingFile = Files.writeString(rootDir.resolve("not-a-dir"), "x")
                val badStager = StreamystatsUploadStager(stagingDir = blockingFile)
                badStager.createUpload("backup.json").shouldBeLeft().shouldBeInstanceOf<MiruError.InternalError>()

                val stagingDir = rootDir.resolve("staging")
                val stager =
                    StreamystatsUploadStager(
                        stagingDir = stagingDir,
                        maxUncompressedBytes = 100L * 1024L * 1024L,
                        maxChunkBytes = 4L * 1024L * 1024L,
                    )

                // Cancelled mid-chunk append truncates back to previousBytes
                val chunkUpload = stager.createUpload("chunked.json", contentEncoding = "identity").shouldBeRight()
                val firstChunk = """{"sessions":[""".toByteArray(Charsets.UTF_8)
                stager
                    .appendChunk(chunkUpload.uploadId, 0, chunkReaderOf(firstChunk), firstChunk.size.toLong())
                    .shouldBeRight()

                val wrotePartial = CompletableDeferred<Unit>()
                val gate = CompletableDeferred<Unit>()
                val cancellingReader =
                    object : ImportChunkReader {
                        private var step = 0
                        override val isClosedForRead: Boolean get() = false

                        override suspend fun readAvailable(
                            dst: ByteArray,
                            offset: Int,
                            length: Int,
                        ): Int {
                            if (step == 0) {
                                step = 1
                                val bytes = "TRAILING_UNACKED_BYTES".toByteArray(Charsets.UTF_8)
                                System.arraycopy(bytes, 0, dst, offset, bytes.size)
                                return bytes.size
                            }
                            wrotePartial.complete(Unit)
                            gate.await()
                            return -1
                        }
                    }
                val chunkJob =
                    launch(Dispatchers.Default) {
                        stager.appendChunk(chunkUpload.uploadId, 1, cancellingReader, null)
                    }
                wrotePartial.await()
                chunkJob.cancel()
                chunkJob.join()

                val stagedJson =
                    Files.list(stagingDir).use { stream ->
                        stream.toList().single { it.fileName.toString().endsWith(".json") }
                    }
                Files.size(stagedJson) shouldBe firstChunk.size.toLong()
                stager.deleteUpload(chunkUpload.uploadId).shouldBeRight()

                // Cancelled gzip finalization leaves no leaked .json temp file
                val gzUpload = stager.createUpload("big.json.gz", contentEncoding = "gzip").shouldBeRight()
                val bigJson =
                    ByteArrayOutputStream().use { out ->
                        out.write("""{"pad":""".toByteArray(Charsets.UTF_8))
                        out.write('"'.code)
                        val chunk = ByteArray(1024) { 'a'.code.toByte() }
                        repeat(32 * 1024) { out.write(chunk) }
                        out.write('"'.code)
                        out.write("}".toByteArray(Charsets.UTF_8))
                        gzipBytesStager(out.toByteArray())
                    }
                stager.appendChunk(gzUpload.uploadId, 0, chunkReaderOf(bigJson), bigJson.size.toLong()).shouldBeRight()

                val finJob =
                    launch(Dispatchers.Default) {
                        stager.finalizeUpload(gzUpload.uploadId)
                    }
                withContext(Dispatchers.IO) {
                    var spins = 0
                    while (spins < 500) {
                        val hasJson =
                            Files.list(stagingDir).use { stream ->
                                stream.anyMatch { it.fileName.toString().endsWith(".json") }
                            }
                        if (hasJson) break
                        delay(1)
                        spins++
                    }
                }
                finJob.cancel()
                finJob.join()
                if (finJob.isCancelled) {
                    val leakedJsonFiles =
                        Files.list(stagingDir).use { stream ->
                            stream.toList().filter { it.fileName.toString().endsWith(".json") }
                        }
                    leakedJsonFiles shouldBe emptyList()
                }
                stager.deleteUpload(gzUpload.uploadId)
            } finally {
                rootDir.toFile().deleteRecursively()
            }
        }
    })
