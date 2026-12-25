package app.hononeko.miru.artwork.runtime

import app.hononeko.miru.domain.error.MiruError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.file.Files
import java.nio.file.Path
import java.util.Optional
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import app.hononeko.miru.artwork.ImageOutputFormat
import app.hononeko.miru.artwork.ImageTranscodeFailureReason
import app.hononeko.miru.artwork.ImageTranscodeMetricsListener
import app.hononeko.miru.artwork.NoOpImageTranscoder
import app.hononeko.miru.artwork.TranscodedImage
import java.util.concurrent.CopyOnWriteArrayList

private class FakeFfmEndpoints(
    private val backingArena: Arena,
    private val returnCode: Int,
    private val payload: ByteArray,
    private val reportedLength: Long = payload.size.toLong(),
    private val width: Int = 160,
    private val height: Int = 240,
    private val returnNullOutPtr: Boolean = false,
) {
    val freeCalls = AtomicInteger(0)

    @Suppress("UNUSED_PARAMETER")
    fun resize(
        inPtr: MemorySegment,
        inLen: Long,
        maxWidth: Int,
        maxHeight: Int,
        maxInputPixels: Long,
        maxInputDim: Int,
        outFormat: Byte,
        quality: Byte,
        outPtrSlot: MemorySegment,
        outLenSlot: MemorySegment,
        outWSlot: MemorySegment,
        outHSlot: MemorySegment,
    ): Int {
        if (returnCode != 0) return returnCode
        val outBuf =
            if (returnNullOutPtr) {
                MemorySegment.NULL
            } else {
                backingArena.allocate(payload.size.toLong().coerceAtLeast(1L)).also { buf ->
                    if (payload.isNotEmpty()) {
                        MemorySegment.copy(payload, 0, buf, ValueLayout.JAVA_BYTE, 0, payload.size)
                    }
                }
            }
        outPtrSlot.set(ValueLayout.ADDRESS, 0, outBuf)
        outLenSlot.set(ValueLayout.JAVA_LONG, 0, reportedLength)
        outWSlot.set(ValueLayout.JAVA_INT, 0, width)
        outHSlot.set(ValueLayout.JAVA_INT, 0, height)
        return 0
    }

    @Suppress("UNUSED_PARAMETER")
    fun free(
        ptr: MemorySegment,
        len: Long,
    ) {
        freeCalls.incrementAndGet()
    }

    fun toKernel(): FfmResizeKernel {
        val lookup = MethodHandles.lookup()
        val resizeHandle =
            lookup
                .findVirtual(
                    FakeFfmEndpoints::class.java,
                    "resize",
                    MethodType.methodType(
                        Int::class.javaPrimitiveType,
                        MemorySegment::class.java,
                        Long::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        Long::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        Byte::class.javaPrimitiveType,
                        Byte::class.javaPrimitiveType,
                        MemorySegment::class.java,
                        MemorySegment::class.java,
                        MemorySegment::class.java,
                        MemorySegment::class.java,
                    ),
                ).bindTo(this)
        val freeHandle =
            lookup
                .findVirtual(
                    FakeFfmEndpoints::class.java,
                    "free",
                    MethodType.methodType(
                        Void.TYPE,
                        MemorySegment::class.java,
                        Long::class.javaPrimitiveType,
                    ),
                ).bindTo(this)
        return FfmResizeKernel(resizeHandle = resizeHandle, freeHandle = freeHandle)
    }
}

class NativeImageTranscoderTest :
    FunSpec({
        test("ImageOutputFormat.negotiate prefers WebP only when Accept allows image/webp with q > 0") {
            ImageOutputFormat.negotiate(null) shouldBe ImageOutputFormat.JPEG
            ImageOutputFormat.negotiate("") shouldBe ImageOutputFormat.JPEG
            ImageOutputFormat.negotiate("image/jpeg, image/png, */*;q=0.8") shouldBe ImageOutputFormat.JPEG
            ImageOutputFormat.negotiate("image/webp;q=0, image/jpeg;q=0.9") shouldBe ImageOutputFormat.JPEG
            ImageOutputFormat.negotiate("image/avif,image/webp,image/apng,*/*;q=0.8") shouldBe ImageOutputFormat.WEBP
            ImageOutputFormat.negotiate("IMAGE/WEBP; q=0.9") shouldBe ImageOutputFormat.WEBP
            ImageOutputFormat.negotiate("image/webp;q=invalid") shouldBe ImageOutputFormat.WEBP
        }

        test("NoOpImageTranscoder reports unavailable and fails with UpstreamUnavailable") {
            NoOpImageTranscoder.isAvailable.shouldBeFalse()
            val error =
                NoOpImageTranscoder
                    .transcode(byteArrayOf(1, 2, 3))
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            error.provider shouldBe "image_transcoder"
        }

        test("resolveLibraryPath follows configuredPath > systemProperty > default precedence without reading raw env") {
            NativeImageTranscoder.resolveLibraryPath(
                configuredPath = " /custom/a.so ",
                systemProperty = "/prop/b.so",
            ) shouldBe Path.of("/custom/a.so")

            NativeImageTranscoder.resolveLibraryPath(
                configuredPath = "  ",
                systemProperty = "/prop/b.so",
            ) shouldBe Path.of("/prop/b.so")

            NativeImageTranscoder.resolveLibraryPath(
                configuredPath = null,
                systemProperty = null,
            ) shouldBe Path.of("/opt/miru/native/libmiru_img.so")

            NativeImageTranscoder.resolveLibraryPath(
                configuredPath = null,
                systemProperty = "",
            ) shouldBe Path.of("/opt/miru/native/libmiru_img.so")

            NativeImageTranscoder.tryLoad(configuredPath = "/nonexistent/configured-miru-img.so") shouldBe NoOpImageTranscoder
        }

        test("tryLoad returns NoOpImageTranscoder when file is missing or loader fails, and NativeImageTranscoder when valid") {
            val missing = Path.of("/nonexistent/miru-img-missing.so")
            NativeImageTranscoder.tryLoad(libraryPath = missing) shouldBe NoOpImageTranscoder

            val tempFile = Files.createTempFile("miru-img-test-", ".so")
            try {
                NativeImageTranscoder
                    .tryLoad(libraryPath = tempFile, kernelLoader = { throw UnsatisfiedLinkError("bad arch") })
                    .shouldBe(NoOpImageTranscoder)
                NativeImageTranscoder
                    .tryLoad(libraryPath = tempFile, kernelLoader = { throw IllegalArgumentException("bad lib") })
                    .shouldBe(NoOpImageTranscoder)
                NativeImageTranscoder
                    .tryLoad(libraryPath = tempFile, kernelLoader = { throw IllegalStateException("missing sym") })
                    .shouldBe(NoOpImageTranscoder)
                NativeImageTranscoder
                    .tryLoad(libraryPath = tempFile, kernelLoader = { throw SecurityException("denied") })
                    .shouldBe(NoOpImageTranscoder)

                val loaded =
                    NativeImageTranscoder.tryLoad(
                        libraryPath = tempFile,
                        kernelLoader = { NativeResizeKernel { NativeResizeOutcome.Success(byteArrayOf(1), 10, 10) } },
                    )
                loaded.shouldBeInstanceOf<NativeImageTranscoder>()
                loaded.isAvailable.shouldBeTrue()
            } finally {
                Files.deleteIfExists(tempFile)
            }
        }

        test("transcode validates input and clamps quality before invoking native kernel") {
            val captured = mutableListOf<NativeResizeRequest>()
            val transcoder =
                NativeImageTranscoder(
                    kernel = { req ->
                        captured += req
                        NativeResizeOutcome.Success(bytes = byteArrayOf(0x52, 0x49, 0x46, 0x46), width = 160, height = 240)
                    },
                )

            transcoder.transcode(ByteArray(0)).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            transcoder.transcode(byteArrayOf(1), maxWidth = 0).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            transcoder.transcode(byteArrayOf(1), maxHeight = -5).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            captured.size shouldBe 0

            val webp =
                transcoder
                    .transcode(
                        input = byteArrayOf(1, 2, 3),
                        maxWidth = 160,
                        maxHeight = null,
                        format = ImageOutputFormat.WEBP,
                        quality = 250,
                    ).shouldBeRight()
            webp.contentType shouldBe "image/webp"
            webp.width shouldBe 160
            webp.height shouldBe 240
            webp.toString() shouldContain "size=4"
            webp shouldBe TranscodedImage(byteArrayOf(0x52, 0x49, 0x46, 0x46), "image/webp", 160, 240)
            webp.hashCode() shouldBe TranscodedImage(byteArrayOf(0x52, 0x49, 0x46, 0x46), "image/webp", 160, 240).hashCode()

            captured.single().let { req ->
                req.maxWidth shouldBe 160
                req.maxHeight shouldBe 0
                req.quality shouldBe 100
                req.format shouldBe ImageOutputFormat.WEBP
            }

            transcoder
                .transcode(
                    input = byteArrayOf(4, 5),
                    maxWidth = null,
                    maxHeight = 320,
                    format = ImageOutputFormat.JPEG,
                    quality = -10,
                ).shouldBeRight()
                .contentType shouldBe "image/jpeg"
            captured.last().quality shouldBe 1
        }

        test("transcode maps all native error codes, empty outputs, and thrown exceptions to typed MiruError") {
            val cases =
                listOf(
                    NATIVE_ERR_INVALID_ARGS to MiruError.ValidationError::class,
                    NATIVE_ERR_UNSUPPORTED_OR_CORRUPT to MiruError.ValidationError::class,
                    NATIVE_ERR_DECODE_FAILED to MiruError.ValidationError::class,
                    NATIVE_ERR_DIMENSIONS_EXCEEDED to MiruError.ValidationError::class,
                    NATIVE_ERR_RESIZE_FAILED to MiruError.InternalError::class,
                    NATIVE_ERR_ENCODE_FAILED to MiruError.InternalError::class,
                    NATIVE_ERR_INTERNAL_PANIC to MiruError.InternalError::class,
                    -99 to MiruError.InternalError::class,
                )
            for ((code, expectedClass) in cases) {
                val transcoder = NativeImageTranscoder(kernel = { NativeResizeOutcome.Failure(code) })
                val err = transcoder.transcode(byteArrayOf(1, 2, 3)).shouldBeLeft()
                expectedClass.isInstance(err).shouldBeTrue()
            }

            val emptyOut = NativeImageTranscoder(kernel = { NativeResizeOutcome.Success(ByteArray(0), 10, 10) })
            emptyOut.transcode(byteArrayOf(1, 2, 3)).shouldBeLeft().shouldBeInstanceOf<MiruError.InternalError>()

            val zeroDim = NativeImageTranscoder(kernel = { NativeResizeOutcome.Success(byteArrayOf(1), 0, 10) })
            zeroDim.transcode(byteArrayOf(1, 2, 3)).shouldBeLeft().shouldBeInstanceOf<MiruError.InternalError>()

            val throwing = NativeImageTranscoder(kernel = { throw IllegalStateException("native crash") })
            throwing.transcode(byteArrayOf(1, 2, 3)).shouldBeLeft().shouldBeInstanceOf<MiruError.InternalError>()
        }

        test("transcode bounds concurrent native calls to maxConcurrency via semaphore") {
            val active = AtomicInteger(0)
            val peak = AtomicInteger(0)
            val firstTwoEntered = CountDownLatch(2)
            val releaseGate = CountDownLatch(1)

            val transcoder =
                NativeImageTranscoder(
                    kernel = {
                        val now = active.incrementAndGet()
                        peak.accumulateAndGet(now, ::maxOf)
                        firstTwoEntered.countDown()
                        releaseGate.await(2, TimeUnit.SECONDS)
                        active.decrementAndGet()
                        NativeResizeOutcome.Success(byteArrayOf(1, 2, 3), 100, 100)
                    },
                    maxConcurrency = 2,
                )

            withContext(Dispatchers.Default) {
                coroutineScope {
                    val jobs =
                        (1..6).map {
                            async { transcoder.transcode(byteArrayOf(9, 8, 7)).shouldBeRight() }
                        }
                    firstTwoEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()
                    peak.get() shouldBe 2
                    releaseGate.countDown()
                    jobs.awaitAll()
                }
            }
            peak.get() shouldBeLessThanOrEqual 2
        }

        test("FfmResizeKernel copies buffers across confined Arena, frees native output, and handles error/missing symbols") {
            Arena.ofConfined().use { arena ->
                val expected = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x11, 0x22)
                val okStub = FakeFfmEndpoints(arena, returnCode = 0, payload = expected, width = 160, height = 240)
                val req =
                    NativeResizeRequest(
                        input = byteArrayOf(1, 2, 3, 4),
                        maxWidth = 160,
                        maxHeight = 0,
                        maxInputPixels = 16_000_000L,
                        maxInputDimension = 8_192,
                        format = ImageOutputFormat.WEBP,
                        quality = 80,
                    )

                val ok = okStub.toKernel().resize(req).shouldBeInstanceOf<NativeResizeOutcome.Success>()
                ok.bytes shouldBe expected
                ok.width shouldBe 160
                ok.height shouldBe 240
                okStub.freeCalls.get() shouldBe 1

                val errStub = FakeFfmEndpoints(arena, returnCode = NATIVE_ERR_DIMENSIONS_EXCEEDED, payload = ByteArray(0))
                val fail = errStub.toKernel().resize(req).shouldBeInstanceOf<NativeResizeOutcome.Failure>()
                fail.errorCode shouldBe NATIVE_ERR_DIMENSIONS_EXCEEDED
                errStub.freeCalls.get() shouldBe 0

                val zeroLenStub = FakeFfmEndpoints(arena, returnCode = 0, payload = ByteArray(0), reportedLength = 0L)
                val zeroFail = zeroLenStub.toKernel().resize(req).shouldBeInstanceOf<NativeResizeOutcome.Failure>()
                zeroFail.errorCode shouldBe NATIVE_ERR_ENCODE_FAILED
                zeroLenStub.freeCalls.get() shouldBe 1

                val missingResizeLookup = SymbolLookup { Optional.empty() }
                shouldThrow<IllegalStateException> {
                    FfmResizeKernel(missingResizeLookup, "fake.so")
                }

                val missingFreeLookup =
                    SymbolLookup { name ->
                        if (name == "miru_img_resize") Optional.of(MemorySegment.ofAddress(1L)) else Optional.empty()
                    }
                shouldThrow<IllegalStateException> {
                    FfmResizeKernel(missingFreeLookup, "fake.so")
                }
            }
        }

        test("transcode uses 16MP default input pixel cap compatible with default container memory limits") {
            var captured: NativeResizeRequest? = null
            val transcoder =
                NativeImageTranscoder(
                    kernel = { req ->
                        captured = req
                        NativeResizeOutcome.Success(byteArrayOf(1, 2, 3), 160, 240)
                    },
                )
            transcoder.transcode(byteArrayOf(9, 8, 7), maxWidth = 160).shouldBeRight()
            captured?.maxInputPixels shouldBe 16_000_000L
        }

        test("R15: transcode records durationNanos inside semaphore permit and FfmResizeKernel guards null output pointer") {
            val firstEntered = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val callIndex = AtomicInteger(0)
            val durations = CopyOnWriteArrayList<Long>()
            val listener =
                object : ImageTranscodeMetricsListener {
                    override fun onSuccess(
                        format: ImageOutputFormat,
                        durationNanos: Long,
                    ) {
                        durations += durationNanos
                    }

                    override fun onFailure(
                        format: ImageOutputFormat,
                        reason: ImageTranscodeFailureReason,
                        durationNanos: Long,
                    ) = Unit
                }

            val transcoder =
                NativeImageTranscoder(
                    kernel = {
                        if (callIndex.incrementAndGet() == 1) {
                            firstEntered.countDown()
                            releaseFirst.await(2, TimeUnit.SECONDS)
                        }
                        NativeResizeOutcome.Success(byteArrayOf(1, 2, 3), 100, 100)
                    },
                    maxConcurrency = 1,
                    metricsListener = listener,
                )

            withContext(Dispatchers.Default) {
                coroutineScope {
                    val first = async { transcoder.transcode(byteArrayOf(1), maxWidth = 100).shouldBeRight() }
                    firstEntered.await(2, TimeUnit.SECONDS).shouldBeTrue()
                    val queued = async { transcoder.transcode(byteArrayOf(2), maxWidth = 100).shouldBeRight() }
                    // Hold semaphore for 150ms while second request waits in queue
                    kotlinx.coroutines.delay(150L)
                    releaseFirst.countDown()
                    first.await()
                    queued.await()
                }
            }

            durations.size shouldBe 2
            // Second request waited >= 150ms on the semaphore, but its own kernel ran almost instantly (< 80ms)
            durations[1] shouldBeLessThan 80_000_000L

            // FfmResizeKernel must reject MemorySegment.NULL without calling reinterpret or miru_img_free
            Arena.ofConfined().use { arena ->
                val nullPtrStub =
                    FakeFfmEndpoints(
                        backingArena = arena,
                        returnCode = 0,
                        payload = ByteArray(0),
                        reportedLength = 16L,
                        returnNullOutPtr = true,
                    )
                val req =
                    NativeResizeRequest(
                        input = byteArrayOf(1, 2, 3, 4),
                        maxWidth = 160,
                        maxHeight = 0,
                        maxInputPixels = 16_000_000L,
                        maxInputDimension = 8_192,
                        format = ImageOutputFormat.WEBP,
                        quality = 80,
                    )
                val nullFail = nullPtrStub.toKernel().resize(req).shouldBeInstanceOf<NativeResizeOutcome.Failure>()
                nullFail.errorCode shouldBe NATIVE_ERR_ENCODE_FAILED
                nullPtrStub.freeCalls.get() shouldBe 0
            }
        }
    })
