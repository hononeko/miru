package app.hononeko.miru.importer.streamystats

import app.hononeko.miru.importer.port.ImportChunkReader
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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
    })
