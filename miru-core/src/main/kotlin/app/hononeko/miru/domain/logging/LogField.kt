package app.hononeko.miru.domain.logging

/**
 * Structured key-value log argument rendered inline as `key=value` in formatted messages and
 * emitted as a top-level JSON field by `MiruJsonLogEncoder`.
 */
data class LogField(
    val key: String,
    val value: Any?,
) {
    override fun toString(): String = "$key=$value"
}

fun kv(
    key: String,
    value: Any?,
): LogField = LogField(key = key, value = value)
