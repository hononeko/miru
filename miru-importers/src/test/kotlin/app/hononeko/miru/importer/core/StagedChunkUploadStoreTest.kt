package app.hononeko.miru.importer.core

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.TautulliUploadStager
import app.hononeko.miru.importer.port.ImportChunkReader
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

private val TEST_SPEC =
    StagedUploadSpec(
        filePrefix = "miru-test-staged-",
        plainSuffix = ".dat",
        gzipSuffix = ".dat.gz",
        resourceName = "TestUpload",
        displayLabel = "Test",
        emptyUploadMessage = "Uploaded Test file is empty",
        uploadTooLarge = { max, _ ->
            MiruError.PayloadTooLarge(
                maxBytes = max,
                field = "file",
                message = "Too large",
            )
        },
    )

private fun readerOf(bytes: ByteArray): ImportChunkReader =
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

private fun gzipBytes(raw: ByteArray): ByteArray =
    ByteArrayOutputStream().use { out ->
        GZIPOutputStream(out).use { it.write(raw) }
        out.toByteArray()
    }

class StagedChunkUploadStoreTest :
    FunSpec({
        test("handles missing file during finalize size read as InternalError and frees the upload slot") {
            val dir = Files.createTempDirectory("miru-store-size-err-")
            try {
                val store =
                    StagedChunkUploadStore(
                        spec = TEST_SPEC,
                        stagingDir = dir,
                        maxUncompressedBytes = 10_000L,
                        maxChunkBytes = 4_096L,
                        maxActiveStagedUploads = 1,
                        uploadIdleTtlMs = 60_000L,
                    )
                val created = store.createUpload("sample.dat").shouldBeRight()
                store.appendChunk(created.uploadId, 0, readerOf("hello".toByteArray()), 5L).shouldBeRight()

                // External deletion during validation makes Files.size throw NoSuchFileException -> InternalError
                val err =
                    store
                        .finalizeUpload(created.uploadId) { stagedPath ->
                            Files.deleteIfExists(stagedPath)
                            Either.Right("ok")
                        }.shouldBeLeft()
                err.shouldBeInstanceOf<MiruError.InternalError>()

                // Upload slot was reclaimed immediately so a new upload succeeds
                val next = store.createUpload("second.dat").shouldBeRight()
                store.deleteUpload(next.uploadId).shouldBeRight()
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("finalizeUpload keeps gzip source intact on cancellation and cleans up decompressed temp file") {
            val dir = Files.createTempDirectory("miru-store-fin-cancel-")
            try {
                val store =
                    StagedChunkUploadStore(
                        spec = TEST_SPEC,
                        stagingDir = dir,
                        maxUncompressedBytes = 10_000L,
                        maxChunkBytes = 4_096L,
                        maxActiveStagedUploads = 1,
                        uploadIdleTtlMs = 60_000L,
                    )
                val gz = gzipBytes("payload-data".toByteArray())
                val created = store.createUpload("sample.dat.gz", contentEncoding = "gzip").shouldBeRight()
                store.appendChunk(created.uploadId, 0, readerOf(gz), gz.size.toLong()).shouldBeRight()

                val enteredValidate = CompletableDeferred<Unit>()
                val gate = CompletableDeferred<Unit>()
                val finJob =
                    launch(Dispatchers.Default) {
                        store.finalizeUpload(created.uploadId) {
                            enteredValidate.complete(Unit)
                            gate.await()
                            Either.Right("ok")
                        }
                    }
                enteredValidate.await()
                finJob.cancel()
                finJob.join()

                // Decompressed .dat temp file was deleted while original .dat.gz remains intact for retry
                val remaining = Files.list(dir).use { it.toList() }
                remaining.size shouldBe 1
                remaining.single().fileName.toString() shouldContain ".dat.gz"

                // Retry succeeds cleanly instead of wedging with 404
                val finalized = store.finalizeUpload(created.uploadId) { Either.Right("ok") }.shouldBeRight()
                finalized.uncompressedBytes shouldBe "payload-data".length.toLong()
                store.deleteUpload(created.uploadId).shouldBeRight()
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("deleteUpload cancels job started concurrently in withReadyUpload and frees slot even when aborted") {
            val dir = Files.createTempDirectory("miru-store-del-race-")
            try {
                val store =
                    StagedChunkUploadStore(
                        spec = TEST_SPEC,
                        stagingDir = dir,
                        maxUncompressedBytes = 10_000L,
                        maxChunkBytes = 4_096L,
                        maxActiveStagedUploads = 1,
                        uploadIdleTtlMs = 60_000L,
                    )
                val created = store.createUpload("sample.dat").shouldBeRight()
                store.appendChunk(created.uploadId, 0, readerOf("abc".toByteArray()), 3L).shouldBeRight()
                store.finalizeUpload(created.uploadId) { Either.Right(Unit) }.shouldBeRight()

                val enteredReady = CompletableDeferred<Unit>()
                val allowBind = CompletableDeferred<Unit>()
                val activeJob = Job()
                var cancelledJobId: String? = null

                val readyCoroutine =
                    launch(Dispatchers.Default) {
                        store.withReadyUpload(created.uploadId) {
                            enteredReady.complete(Unit)
                            allowBind.await()
                            store.bindActiveJob(created.uploadId, "job-race")
                            Either.Right(Unit)
                        }
                    }
                enteredReady.await()

                val deleteCoroutine =
                    launch(Dispatchers.Default) {
                        store.deleteUpload(created.uploadId) { jobId ->
                            cancelledJobId = jobId
                            activeJob
                        }
                    }
                allowBind.complete(Unit)
                readyCoroutine.join()
                // Cancel the DELETE caller while suspended; NonCancellable finishes cleanup without leaking the slot
                deleteCoroutine.cancel()
                deleteCoroutine.join()

                cancelledJobId shouldBe "job-race"
                // File deletion is deferred until activeJob completes, never yanked out from under it
                val filesWhileRunning = Files.list(dir).use { it.toList() }
                filesWhileRunning.size shouldBe 1

                activeJob.complete()
                activeJob.join()
                Files.list(dir).use { it.toList() }.shouldBeEmpty()

                // Slot is free immediately
                store.createUpload("after.dat").shouldBeRight()
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("appendChunk rolls back on unexpected runtime exception and validates corrupt gzip vs write errors") {
            val dir = Files.createTempDirectory("miru-store-rollback-")
            try {
                val store =
                    StagedChunkUploadStore(
                        spec = TEST_SPEC,
                        stagingDir = dir,
                        maxUncompressedBytes = 10_000L,
                        maxChunkBytes = 4_096L,
                        maxActiveStagedUploads = 2,
                        uploadIdleTtlMs = 60_000L,
                    )
                val created = store.createUpload("chunked.dat").shouldBeRight()
                store.appendChunk(created.uploadId, 0, readerOf("head".toByteArray()), 4L).shouldBeRight()

                val failingReader =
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
                                val bytes = "partial".toByteArray()
                                System.arraycopy(bytes, 0, dst, offset, bytes.size)
                                return bytes.size
                            }
                            throw IOException("disk hiccup")
                        }
                    }
                store.appendChunk(created.uploadId, 1, failingReader, null).shouldBeLeft().shouldBeInstanceOf<MiruError.InternalError>()
                val stagedFile = Files.list(dir).use { it.toList() }.single()
                Files.size(stagedFile) shouldBe 4L

                // Corrupt gzip rejected with ValidationError
                val badGz = store.createUpload("bad.dat.gz", contentEncoding = "gzip").shouldBeRight()
                store.appendChunk(badGz.uploadId, 0, readerOf(byteArrayOf(1, 2, 3, 4)), 4L).shouldBeRight()
                store.finalizeUpload(badGz.uploadId) { Either.Right(Unit) }.shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()

                // Unfinalized upload uses neutral error message in withReadyUpload
                val unfinalizedErr = store.withReadyUpload(created.uploadId) { Either.Right(Unit) }.shouldBeLeft()
                unfinalizedErr.message shouldContain "finalized before continuing"
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("TautulliUploadStager uses injected clock for bindActiveJob and releaseActiveJob TTL expiration") {
            val dir = Files.createTempDirectory("miru-tautulli-clock-")
            var nowMs = 10_000L
            try {
                val stager =
                    TautulliUploadStager(
                        stagingDir = dir,
                        maxUncompressedBytes = 10_000L,
                        maxChunkBytes = 4_096L,
                        maxActiveStagedUploads = 1,
                        uploadIdleTtlMs = 500L,
                        clock = { nowMs },
                    )
                val created = stager.createUpload("tautulli.db").shouldBeRight()
                stager.bindActiveJob(created.uploadId, "job-1")
                stager.releaseActiveJob(created.uploadId, "job-1")

                // Advance injected clock past 500ms TTL -> upload must purge (proving injected clock, not System.currentTimeMillis)
                nowMs += 600L
                stager.purgeExpiredUploads()
                stager.withReadyUpload(created.uploadId) { Either.Right(Unit) }.shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
