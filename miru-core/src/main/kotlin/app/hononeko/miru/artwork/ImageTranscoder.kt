package app.hononeko.miru.artwork

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left

/**
 * Output image encodings supported by [ImageTranscoder].
 */
enum class ImageOutputFormat(
    internal val nativeCode: Byte,
    val contentType: String,
    val cacheKeyToken: String,
) {
    WEBP(nativeCode = 1, contentType = "image/webp", cacheKeyToken = "webp"),
    JPEG(nativeCode = 2, contentType = "image/jpeg", cacheKeyToken = "jpeg"),
    ;

    companion object {
        /**
         * Selects [WEBP] when the HTTP `Accept` header explicitly advertises `image/webp` with a non-zero
         * quality factor, falling back to [JPEG] otherwise.
         */
        fun negotiate(acceptHeader: String?): ImageOutputFormat {
            if (acceptHeader.isNullOrBlank()) return JPEG
            val accepted =
                acceptHeader
                    .split(',')
                    .any { rawRange ->
                        val parts = rawRange.split(';')
                        val mediaType = parts.firstOrNull()?.trim()?.lowercase() ?: return@any false
                        if (mediaType != WEBP.contentType) return@any false
                        val qParam =
                            parts
                                .drop(1)
                                .map { it.trim() }
                                .firstOrNull { it.startsWith("q=", ignoreCase = true) }
                        if (qParam == null) return@any true
                        val qValue = qParam.substringAfter('=').trim().toDoubleOrNull()
                        qValue == null || qValue > 0.0
                    }
            return if (accepted) WEBP else JPEG
        }
    }
}

/**
 * Result of a successful local image downscale and re-encode.
 */
data class TranscodedImage(
    val bytes: ByteArray,
    val contentType: String,
    val width: Int,
    val height: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TranscodedImage) return false
        return bytes.contentEquals(other.bytes) &&
            contentType == other.contentType &&
            width == other.width &&
            height == other.height
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + contentType.hashCode()
        result = 31 * result + width
        result = 31 * result + height
        return result
    }

    override fun toString(): String =
        "TranscodedImage(size=${bytes.size}, contentType=$contentType, width=$width, height=$height)"
}

/**
 * Server-agnostic local image downscaler and compressor (WebP / JPEG).
 */
interface ImageTranscoder {
    val isAvailable: Boolean

    suspend fun transcode(
        input: ByteArray,
        maxWidth: Int? = null,
        maxHeight: Int? = null,
        format: ImageOutputFormat = ImageOutputFormat.WEBP,
        quality: Int = DEFAULT_TRANSCODE_QUALITY,
    ): Either<MiruError, TranscodedImage>

    companion object {
        const val DEFAULT_TRANSCODE_QUALITY = 80
    }
}

/**
 * Fallback [ImageTranscoder] used when the native `libmiru_img.so` library is not installed
 * (for example, during local JVM-only development or unit test runs).
 */
data object NoOpImageTranscoder : ImageTranscoder {
    override val isAvailable: Boolean = false

    override suspend fun transcode(
        input: ByteArray,
        maxWidth: Int?,
        maxHeight: Int?,
        format: ImageOutputFormat,
        quality: Int,
    ): Either<MiruError, TranscodedImage> =
        MiruError
            .UpstreamUnavailable(
                provider = "image_transcoder",
                message = "Local image transcoder is not available",
            ).left()
}
