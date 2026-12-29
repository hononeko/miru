package app.hononeko.miru.artwork.runtime

import app.hononeko.miru.artwork.ImageOutputFormat
import app.hononeko.miru.artwork.ImageTranscodeFailureReason
import app.hononeko.miru.artwork.ImageTranscodeMetricsListener
import app.hononeko.miru.artwork.ImageTranscoder
import app.hononeko.miru.artwork.NoOpImageTranscoder
import app.hononeko.miru.artwork.TranscodedImage
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.logging.kv
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.file.Files
import java.nio.file.Path

private const val DEFAULT_NATIVE_LIB_PATH = "/opt/miru/native/libmiru_img.so"
private const val LIB_PATH_SYSTEM_PROPERTY = "miru.image.lib.path"

internal const val NATIVE_ERR_INVALID_ARGS = -1
internal const val NATIVE_ERR_UNSUPPORTED_OR_CORRUPT = -2
internal const val NATIVE_ERR_DIMENSIONS_EXCEEDED = -3
internal const val NATIVE_ERR_DECODE_FAILED = -4
internal const val NATIVE_ERR_RESIZE_FAILED = -5
internal const val NATIVE_ERR_ENCODE_FAILED = -6
internal const val NATIVE_ERR_INTERNAL_PANIC = -7

private const val DEFAULT_MAX_CONCURRENT_TRANSCODES = 2
private const val DEFAULT_MAX_INPUT_PIXELS = 16_000_000L
private const val DEFAULT_MAX_INPUT_DIMENSION = 8_192
private const val MIN_QUALITY = 1
private const val MAX_QUALITY = 100

internal class NativeResizeRequest(
    val input: ByteArray,
    val maxWidth: Int,
    val maxHeight: Int,
    val maxInputPixels: Long,
    val maxInputDimension: Int,
    val format: ImageOutputFormat,
    val quality: Int,
)

internal sealed interface NativeResizeOutcome {
    class Success(
        val bytes: ByteArray,
        val width: Int,
        val height: Int,
    ) : NativeResizeOutcome

    data class Failure(
        val errorCode: Int,
    ) : NativeResizeOutcome
}

internal fun interface NativeResizeKernel {
    fun resize(request: NativeResizeRequest): NativeResizeOutcome
}

internal class FfmResizeKernel internal constructor(
    private val resizeHandle: MethodHandle,
    private val freeHandle: MethodHandle,
) : NativeResizeKernel {
    constructor(libraryPath: Path) : this(
        lookup = SymbolLookup.libraryLookup(libraryPath, Arena.global()),
        label = libraryPath.toString(),
    )

    internal constructor(
        lookup: SymbolLookup,
        label: String,
    ) : this(
        resizeHandle =
            Linker.nativeLinker().downcallHandle(
                lookup.find("miru_img_resize").orElseThrow {
                    IllegalStateException("Missing symbol 'miru_img_resize' in $label")
                },
                RESIZE_DESCRIPTOR,
            ),
        freeHandle =
            Linker.nativeLinker().downcallHandle(
                lookup.find("miru_img_free").orElseThrow {
                    IllegalStateException("Missing symbol 'miru_img_free' in $label")
                },
                FREE_DESCRIPTOR,
            ),
    )

    override fun resize(request: NativeResizeRequest): NativeResizeOutcome =
        Arena.ofConfined().use { arena ->
            val inBuf = arena.allocate(request.input.size.toLong())
            MemorySegment.copy(request.input, 0, inBuf, ValueLayout.JAVA_BYTE, 0, request.input.size)
            val outPtrSlot = arena.allocate(ValueLayout.ADDRESS)
            val outLenSlot = arena.allocate(ValueLayout.JAVA_LONG)
            val outWSlot = arena.allocate(ValueLayout.JAVA_INT)
            val outHSlot = arena.allocate(ValueLayout.JAVA_INT)

            val rc =
                resizeHandle.invokeExact(
                    inBuf,
                    request.input.size.toLong(),
                    request.maxWidth,
                    request.maxHeight,
                    request.maxInputPixels,
                    request.maxInputDimension,
                    request.format.nativeCode,
                    request.quality.toByte(),
                    outPtrSlot,
                    outLenSlot,
                    outWSlot,
                    outHSlot,
                ) as Int
            if (rc != 0) {
                return@use NativeResizeOutcome.Failure(rc)
            }

            val nativeOutPtr = outPtrSlot.get(ValueLayout.ADDRESS, 0)
            val nativeOutLen = outLenSlot.get(ValueLayout.JAVA_LONG, 0)
            val width = outWSlot.get(ValueLayout.JAVA_INT, 0)
            val height = outHSlot.get(ValueLayout.JAVA_INT, 0)
            if (nativeOutPtr.address() == 0L) {
                return@use NativeResizeOutcome.Failure(NATIVE_ERR_ENCODE_FAILED)
            }
            try {
                if (nativeOutLen <= 0L || nativeOutLen > Int.MAX_VALUE) {
                    return@use NativeResizeOutcome.Failure(NATIVE_ERR_ENCODE_FAILED)
                }
                val bytes = ByteArray(nativeOutLen.toInt())
                val sizedSegment = nativeOutPtr.reinterpret(nativeOutLen)
                MemorySegment.copy(sizedSegment, ValueLayout.JAVA_BYTE, 0, bytes, 0, bytes.size)
                NativeResizeOutcome.Success(bytes = bytes, width = width, height = height)
            } finally {
                freeHandle.invokeExact(nativeOutPtr, nativeOutLen)
            }
        }

    companion object {
        // C ABI uses fixed-width u64 / *mut u64 for all byte lengths (in_len, out_len, free len)
        // so ValueLayout.JAVA_LONG matches unconditionally on both 32-bit and 64-bit hosts.
        internal val RESIZE_DESCRIPTOR: FunctionDescriptor =
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_BYTE,
                ValueLayout.JAVA_BYTE,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
            )

        internal val FREE_DESCRIPTOR: FunctionDescriptor =
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG)
    }
}

/**
 * Local [ImageTranscoder] backed by Miru's native Rust `libmiru_img.so` via Java 25 FFM.
 *
 * All native calls execute on [dispatcher] behind a bounded [Semaphore] so concurrent cold-cache
 * bursts stay within Miru's container memory and CPU limits without blocking the Netty event loop.
 */
class NativeImageTranscoder internal constructor(
    private val kernel: NativeResizeKernel,
    maxConcurrency: Int = DEFAULT_MAX_CONCURRENT_TRANSCODES,
    private val maxInputPixels: Long = DEFAULT_MAX_INPUT_PIXELS,
    private val maxInputDimension: Int = DEFAULT_MAX_INPUT_DIMENSION,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val metricsListener: ImageTranscodeMetricsListener = ImageTranscodeMetricsListener.NO_OP,
) : ImageTranscoder {
    init {
        require(maxConcurrency > 0) { "maxConcurrency must be > 0" }
        require(maxInputPixels > 0L) { "maxInputPixels must be > 0" }
        require(maxInputDimension > 0) { "maxInputDimension must be > 0" }
    }

    private val semaphore = Semaphore(maxConcurrency)

    override val isAvailable: Boolean = true

    override suspend fun transcode(
        input: ByteArray,
        maxWidth: Int?,
        maxHeight: Int?,
        format: ImageOutputFormat,
        quality: Int,
    ): Either<MiruError, TranscodedImage> =
        either {
            ensure(input.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Image payload must not be empty",
                    fieldErrors = mapOf("image" to "must not be empty"),
                )
            }
            ensure(maxWidth == null || maxWidth > 0) {
                MiruError.ValidationError(
                    message = "Invalid target width",
                    fieldErrors = mapOf("w" to "must be > 0"),
                )
            }
            ensure(maxHeight == null || maxHeight > 0) {
                MiruError.ValidationError(
                    message = "Invalid target height",
                    fieldErrors = mapOf("h" to "must be > 0"),
                )
            }
            val clampedQuality = quality.coerceIn(MIN_QUALITY, MAX_QUALITY)
            val request =
                NativeResizeRequest(
                    input = input,
                    maxWidth = maxWidth ?: 0,
                    maxHeight = maxHeight ?: 0,
                    maxInputPixels = maxInputPixels,
                    maxInputDimension = maxInputDimension,
                    format = format,
                    quality = clampedQuality,
                )

            val (outcome, durationNanos) =
                semaphore.withPermit {
                    withContext(dispatcher) {
                        val startedNanos = System.nanoTime()
                        Either
                            .catch { kernel.resize(request) }
                            .map { result -> result to (System.nanoTime() - startedNanos).coerceAtLeast(0L) }
                            .mapLeft { cause ->
                                val elapsedNanos = (System.nanoTime() - startedNanos).coerceAtLeast(0L)
                                metricsListener.onFailure(
                                    format = format,
                                    reason = ImageTranscodeFailureReason.INTERNAL_PANIC,
                                    durationNanos = elapsedNanos,
                                )
                                logger.error(
                                    "Native image transcoder threw unexpected exception during transcode",
                                    kv("event", "image_transcode_panic"),
                                    kv("reason", ImageTranscodeFailureReason.INTERNAL_PANIC.label),
                                    kv("format", format.cacheKeyToken),
                                    kv("inputBytes", input.size),
                                    kv("maxWidth", maxWidth ?: 0),
                                    kv("maxHeight", maxHeight ?: 0),
                                    cause,
                                )
                                MiruError.InternalError(
                                    message = "Native image transcoder invocation failed",
                                    cause = cause,
                                )
                            }
                    }
                }.bind()

            when (outcome) {
                is NativeResizeOutcome.Success -> {
                    if (outcome.bytes.isEmpty() || outcome.width <= 0 || outcome.height <= 0) {
                        metricsListener.onFailure(
                            format = format,
                            reason = ImageTranscodeFailureReason.ENCODE_FAILED,
                            durationNanos = durationNanos,
                        )
                        logger.warn(
                            "Native image transcoder returned an empty image",
                            kv("event", "image_transcode_failed"),
                            kv("reason", ImageTranscodeFailureReason.ENCODE_FAILED.label),
                            kv("format", format.cacheKeyToken),
                            kv("inputBytes", input.size),
                        )
                        raise(MiruError.InternalError(message = "Native image transcoder returned an empty image"))
                    }
                    metricsListener.onSuccess(format = format, durationNanos = durationNanos)
                    TranscodedImage(
                        bytes = outcome.bytes,
                        contentType = format.contentType,
                        width = outcome.width,
                        height = outcome.height,
                    )
                }

                is NativeResizeOutcome.Failure -> {
                    val failureReason = classifyNativeFailure(outcome.errorCode)
                    metricsListener.onFailure(
                        format = format,
                        reason = failureReason,
                        durationNanos = durationNanos,
                    )
                    logNativeFailure(
                        errorCode = outcome.errorCode,
                        reason = failureReason,
                        format = format,
                        inputBytes = input.size,
                        maxWidth = maxWidth,
                        maxHeight = maxHeight,
                    )
                    raise(mapNativeError(outcome.errorCode))
                }
            }
        }

    private fun classifyNativeFailure(errorCode: Int): ImageTranscodeFailureReason =
        when (errorCode) {
            NATIVE_ERR_INVALID_ARGS -> ImageTranscodeFailureReason.INVALID_ARGS
            NATIVE_ERR_UNSUPPORTED_OR_CORRUPT -> ImageTranscodeFailureReason.CORRUPT_OR_UNSUPPORTED
            NATIVE_ERR_DIMENSIONS_EXCEEDED -> ImageTranscodeFailureReason.DIMENSIONS_EXCEEDED
            NATIVE_ERR_DECODE_FAILED -> ImageTranscodeFailureReason.DECODE_FAILED
            NATIVE_ERR_RESIZE_FAILED -> ImageTranscodeFailureReason.RESIZE_FAILED
            NATIVE_ERR_ENCODE_FAILED -> ImageTranscodeFailureReason.ENCODE_FAILED
            NATIVE_ERR_INTERNAL_PANIC -> ImageTranscodeFailureReason.INTERNAL_PANIC
            else -> ImageTranscodeFailureReason.UNEXPECTED_ERROR
        }

    private fun logNativeFailure(
        errorCode: Int,
        reason: ImageTranscodeFailureReason,
        format: ImageOutputFormat,
        inputBytes: Int,
        maxWidth: Int?,
        maxHeight: Int?,
    ) {
        when (errorCode) {
            NATIVE_ERR_INTERNAL_PANIC ->
                logger.error(
                    "Native image transcoder panicked during transcode",
                    kv("event", "image_transcode_panic"),
                    kv("reason", reason.label),
                    kv("errorCode", errorCode),
                    kv("format", format.cacheKeyToken),
                    kv("inputBytes", inputBytes),
                    kv("maxWidth", maxWidth ?: 0),
                    kv("maxHeight", maxHeight ?: 0),
                )

            NATIVE_ERR_DIMENSIONS_EXCEEDED ->
                logger.warn(
                    "Native image transcoder rejected oversized image (possible pixel bomb)",
                    kv("event", "image_transcode_pixel_bomb_rejected"),
                    kv("reason", reason.label),
                    kv("errorCode", errorCode),
                    kv("format", format.cacheKeyToken),
                    kv("inputBytes", inputBytes),
                    kv("maxInputPixels", maxInputPixels),
                    kv("maxInputDimension", maxInputDimension),
                )

            else ->
                logger.warn(
                    "Native image transcoder failed",
                    kv("event", "image_transcode_failed"),
                    kv("reason", reason.label),
                    kv("errorCode", errorCode),
                    kv("format", format.cacheKeyToken),
                    kv("inputBytes", inputBytes),
                )
        }
    }

    private fun mapNativeError(errorCode: Int): MiruError =
        when (errorCode) {
            NATIVE_ERR_INVALID_ARGS ->
                MiruError.ValidationError(
                    message = "Invalid image transcoding parameters",
                    fieldErrors = mapOf("image" to "invalid transcoding arguments"),
                )

            NATIVE_ERR_UNSUPPORTED_OR_CORRUPT,
            NATIVE_ERR_DECODE_FAILED,
            ->
                MiruError.ValidationError(
                    message = "Unsupported or corrupt image payload",
                    fieldErrors = mapOf("image" to "could not be decoded as PNG, JPEG, or WebP"),
                )

            NATIVE_ERR_DIMENSIONS_EXCEEDED ->
                MiruError.ValidationError(
                    message = "Image dimensions exceed maximum allowed limits",
                    fieldErrors = mapOf("image" to "exceeds maximum allowed pixel or dimension limits"),
                )

            NATIVE_ERR_RESIZE_FAILED,
            NATIVE_ERR_ENCODE_FAILED,
            NATIVE_ERR_INTERNAL_PANIC,
            ->
                MiruError.InternalError(message = "Native image transcoder failed (code=$errorCode)")

            else ->
                MiruError.InternalError(message = "Native image transcoder returned unexpected error (code=$errorCode)")
        }

    companion object {
        private val logger = LoggerFactory.getLogger(NativeImageTranscoder::class.java)

        /**
         * Resolves the native image transcoder library path using precedence:
         * configured path (`MIRU_IMAGE_LIB_PATH` via `ArtworkCacheConfig`) > `-Dmiru.image.lib.path`
         * > `/opt/miru/native/libmiru_img.so`.
         */
        fun resolveLibraryPath(
            configuredPath: String? = null,
            systemProperty: String? = System.getProperty(LIB_PATH_SYSTEM_PROPERTY),
        ): Path {
            val raw =
                configuredPath?.trim()?.takeIf { it.isNotEmpty() }
                    ?: systemProperty?.trim()?.takeIf { it.isNotEmpty() }
                    ?: DEFAULT_NATIVE_LIB_PATH
            return Path.of(raw)
        }

        /**
         * Attempts to load `libmiru_img.so` from [libraryPath] (defaulting to `-Dmiru.image.lib.path`
         * or `/opt/miru/native/libmiru_img.so`). Returns [NoOpImageTranscoder] if the library is
         * absent or cannot be loaded on the current host.
         */
        fun tryLoad(
            libraryPath: Path = resolveLibraryPath(),
            maxConcurrency: Int = DEFAULT_MAX_CONCURRENT_TRANSCODES,
            dispatcher: CoroutineDispatcher = Dispatchers.IO,
            metricsListener: ImageTranscodeMetricsListener = ImageTranscodeMetricsListener.NO_OP,
        ): ImageTranscoder =
            tryLoad(
                libraryPath = libraryPath,
                maxConcurrency = maxConcurrency,
                dispatcher = dispatcher,
                metricsListener = metricsListener,
                kernelLoader = ::FfmResizeKernel,
            )

        /**
         * Attempts to load `libmiru_img.so` using [configuredPath] (from `ArtworkCacheConfig.imageLibPath`)
         * with fallback to `-Dmiru.image.lib.path` and `/opt/miru/native/libmiru_img.so`.
         */
        fun tryLoad(
            configuredPath: String?,
            maxConcurrency: Int = DEFAULT_MAX_CONCURRENT_TRANSCODES,
            dispatcher: CoroutineDispatcher = Dispatchers.IO,
            metricsListener: ImageTranscodeMetricsListener = ImageTranscodeMetricsListener.NO_OP,
        ): ImageTranscoder =
            tryLoad(
                libraryPath = resolveLibraryPath(configuredPath = configuredPath),
                maxConcurrency = maxConcurrency,
                dispatcher = dispatcher,
                metricsListener = metricsListener,
            )

        internal fun tryLoad(
            libraryPath: Path,
            maxConcurrency: Int = DEFAULT_MAX_CONCURRENT_TRANSCODES,
            dispatcher: CoroutineDispatcher = Dispatchers.IO,
            metricsListener: ImageTranscodeMetricsListener = ImageTranscodeMetricsListener.NO_OP,
            kernelLoader: (Path) -> NativeResizeKernel,
        ): ImageTranscoder {
            if (!Files.isRegularFile(libraryPath)) {
                logger.info(
                    "Native image transcoder library not found at {}; falling back to upstream artwork delivery",
                    libraryPath,
                )
                return NoOpImageTranscoder
            }
            return try {
                val kernel = kernelLoader(libraryPath)
                logger.info("Loaded native image transcoder from {} (maxConcurrency={})", libraryPath, maxConcurrency)
                NativeImageTranscoder(
                    kernel = kernel,
                    maxConcurrency = maxConcurrency,
                    dispatcher = dispatcher,
                    metricsListener = metricsListener,
                )
            } catch (e: UnsatisfiedLinkError) {
                logLoadFailure(libraryPath, e)
                NoOpImageTranscoder
            } catch (e: IllegalArgumentException) {
                logLoadFailure(libraryPath, e)
                NoOpImageTranscoder
            } catch (e: IllegalStateException) {
                logLoadFailure(libraryPath, e)
                NoOpImageTranscoder
            } catch (e: SecurityException) {
                logLoadFailure(libraryPath, e)
                NoOpImageTranscoder
            }
        }

        private fun logLoadFailure(
            libraryPath: Path,
            cause: Throwable,
        ) {
            logger.warn(
                "Failed to load native image transcoder from {}; falling back to upstream artwork delivery: {}",
                libraryPath,
                cause.message ?: cause::class.simpleName,
            )
        }
    }
}
