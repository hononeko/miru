package app.hononeko.miru.http

import java.io.BufferedWriter
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.Writer
import java.nio.charset.StandardCharsets

@PublishedApi
internal const val DEFAULT_JSON_BUFFER_CHARS = 8_192
private const val INITIAL_STACK_DEPTH = 16
private const val CONTROL_CHAR_LIMIT = 0x20
private const val HEX_MASK = 0x0F
private const val HEX_SHIFT = 4
private val HEX_DIGITS = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f')

/**
 * Compact RFC 8259 streaming JSON writer that emits UTF-8 JSON directly to an [OutputStream] or [Writer]
 * using a fixed buffer, avoiding intermediate `JsonObject`/`JsonArray` AST graphs and full-payload `String`s.
 */
@Suppress("TooManyFunctions")
class StreamingJsonWriter(
    private val writer: Writer,
) {
    private var commaStack = BooleanArray(INITIAL_STACK_DEPTH)
    private var depth = 0
    private var expectingFieldValue = false

    inline fun obj(block: StreamingJsonWriter.() -> Unit) {
        beginObject()
        block()
        endObject()
    }

    inline fun arr(block: StreamingJsonWriter.() -> Unit) {
        beginArray()
        block()
        endArray()
    }

    @PublishedApi
    internal fun beginObject() {
        beforeElement()
        writer.write('{'.code)
        pushDepth()
    }

    @PublishedApi
    internal fun endObject() {
        popDepth()
        writer.write('}'.code)
    }

    @PublishedApi
    internal fun beginArray() {
        beforeElement()
        writer.write('['.code)
        pushDepth()
    }

    @PublishedApi
    internal fun endArray() {
        popDepth()
        writer.write(']'.code)
    }

    inline fun field(
        name: String,
        writeValue: StreamingJsonWriter.() -> Unit,
    ) {
        writeFieldName(name)
        writeValue()
    }

    fun field(
        name: String,
        value: String?,
    ) {
        writeFieldName(name)
        value(value)
    }

    fun field(
        name: String,
        value: Int?,
    ) {
        writeFieldName(name)
        value(value)
    }

    fun field(
        name: String,
        value: Long?,
    ) {
        writeFieldName(name)
        value(value)
    }

    fun field(
        name: String,
        value: Double?,
    ) {
        writeFieldName(name)
        value(value)
    }

    fun field(
        name: String,
        value: Boolean?,
    ) {
        writeFieldName(name)
        value(value)
    }

    fun fieldNull(name: String) {
        writeFieldName(name)
        valueNull()
    }

    fun value(value: String?) {
        beforeElement()
        if (value == null) {
            writer.write("null")
        } else {
            writeEscapedString(value)
        }
    }

    fun value(value: Int?) {
        beforeElement()
        if (value == null) {
            writer.write("null")
        } else {
            writer.write(value.toString())
        }
    }

    fun value(value: Long?) {
        beforeElement()
        if (value == null) {
            writer.write("null")
        } else {
            writer.write(value.toString())
        }
    }

    fun value(value: Double?) {
        beforeElement()
        if (value == null || !value.isFinite()) {
            writer.write("null")
        } else {
            writer.write(value.toString())
        }
    }

    fun value(value: Boolean?) {
        beforeElement()
        when (value) {
            null -> writer.write("null")
            true -> writer.write("true")
            false -> writer.write("false")
        }
    }

    fun valueNull() {
        beforeElement()
        writer.write("null")
    }

    @PublishedApi
    internal fun writeFieldName(name: String) {
        beforeElement()
        writeEscapedString(name)
        writer.write(':'.code)
        expectingFieldValue = true
    }

    private fun beforeElement() {
        if (expectingFieldValue) {
            expectingFieldValue = false
            return
        }
        if (depth > 0) {
            val idx = depth - 1
            if (commaStack[idx]) {
                writer.write(','.code)
            } else {
                commaStack[idx] = true
            }
        }
    }

    private fun pushDepth() {
        if (depth == commaStack.size) {
            commaStack = commaStack.copyOf(commaStack.size * 2)
        }
        commaStack[depth] = false
        depth++
    }

    private fun popDepth() {
        depth--
    }

    private fun writeEscapedString(value: String) {
        writer.write('"'.code)
        var segmentStart = 0
        val len = value.length
        for (i in 0 until len) {
            val ch = value[i]
            val replacement: String? =
                when {
                    ch == '"' -> "\\\""
                    ch == '\\' -> "\\\\"
                    ch == '\b' -> "\\b"
                    ch == '\u000C' -> "\\f"
                    ch == '\n' -> "\\n"
                    ch == '\r' -> "\\r"
                    ch == '\t' -> "\\t"
                    ch.code < CONTROL_CHAR_LIMIT -> null
                    else -> continue
                }
            if (i > segmentStart) {
                writer.write(value, segmentStart, i - segmentStart)
            }
            if (replacement != null) {
                writer.write(replacement)
            } else {
                val code = ch.code
                writer.write("\\u00")
                writer.write(HEX_DIGITS[(code ushr HEX_SHIFT) and HEX_MASK].code)
                writer.write(HEX_DIGITS[code and HEX_MASK].code)
            }
            segmentStart = i + 1
        }
        if (segmentStart < len) {
            writer.write(value, segmentStart, len - segmentStart)
        }
        writer.write('"'.code)
    }

    companion object {
        inline fun writeTo(
            output: OutputStream,
            block: StreamingJsonWriter.() -> Unit,
        ) {
            val buffered = BufferedWriter(OutputStreamWriter(output, StandardCharsets.UTF_8), DEFAULT_JSON_BUFFER_CHARS)
            StreamingJsonWriter(buffered).block()
            buffered.flush()
        }
    }
}
