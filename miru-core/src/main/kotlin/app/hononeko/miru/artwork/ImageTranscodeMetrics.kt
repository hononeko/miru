package app.hononeko.miru.artwork

/**
 * Bounded-cardinality failure reasons reported by [ImageTranscoder] implementations for
 * structured logging and Prometheus/metrics telemetry.
 */
enum class ImageTranscodeFailureReason(
    val label: String,
) {
    INVALID_ARGS("invalid_args"),
    CORRUPT_OR_UNSUPPORTED("corrupt_or_unsupported"),
    DIMENSIONS_EXCEEDED("dimensions_exceeded"),
    DECODE_FAILED("decode_failed"),
    RESIZE_FAILED("resize_failed"),
    ENCODE_FAILED("encode_failed"),
    INTERNAL_PANIC("internal_panic"),
    UNEXPECTED_ERROR("unexpected_error"),
}

/**
 * Observer callback invoked by [ImageTranscoder] implementations on transcode completions and
 * failures without coupling `:miru-core` or transcoder code to Micrometer/Prometheus.
 */
interface ImageTranscodeMetricsListener {
    fun onSuccess(
        format: ImageOutputFormat,
        durationNanos: Long,
    ) = Unit

    fun onFailure(
        format: ImageOutputFormat,
        reason: ImageTranscodeFailureReason,
        durationNanos: Long,
    )

    companion object {
        val NO_OP: ImageTranscodeMetricsListener =
            object : ImageTranscodeMetricsListener {
                override fun onFailure(
                    format: ImageOutputFormat,
                    reason: ImageTranscodeFailureReason,
                    durationNanos: Long,
                ) = Unit
            }
    }
}
