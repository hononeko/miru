package app.hononeko.miru.importer.streamystats

import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import java.io.Reader

internal const val MAX_JSON_KEY_LENGTH = 256
internal const val MAX_JSON_SCALAR_LENGTH = 128
internal const val MAX_HEADER_OBJECT_STRING_LENGTH = 4_096

private const val UTF8_BOM = '\uFEFF'
private const val CANCEL_CHECK_MASK = 0xFFFL
private const val NO_PEEK = -2
private const val SCRATCH_INITIAL_CAPACITY = 256

internal class StreamystatsFormatException(
    message: String,
) : RuntimeException(message)

internal class StreamystatsTooLargeException(
    val bytesRead: Long,
) : RuntimeException("Streamystats backup exceeded maximum uncompressed byte limit")

/**
 * Low-level bounded UTF-8 JSON token cursor with cooperative coroutine cancellation and iterative
 * O(1)-memory skipping for unknown subtrees.
 */
internal class StreamystatsJsonCursor(
    private val reader: Reader,
    private val job: Job? = null,
) {
    private var peeked: Int = NO_PEEK
    private var charBudgetRemaining: Int = Int.MAX_VALUE
    private var charsRead: Long = 0L
    private val scratch = StringBuilder(SCRATCH_INITIAL_CAPACITY)

    fun <T> withCharBudget(
        limit: Int,
        block: () -> T,
    ): T {
        val previous = charBudgetRemaining
        charBudgetRemaining = limit
        return try {
            block()
        } finally {
            charBudgetRemaining = previous
        }
    }

    fun consumeOptionalBom() {
        if (peekChar() == UTF8_BOM.code) {
            readChar()
        }
    }

    fun expectChar(
        expected: Char,
        context: String,
    ) {
        val ch = nextNonWhitespace()
        if (ch != expected.code) {
            throw StreamystatsFormatException("Expected '$expected' ($context), found ${describeChar(ch)}")
        }
    }

    fun tryConsumeEmptyObjectEnd(): Boolean = tryConsumeClosingChar('}')

    fun tryConsumeEmptyArrayEnd(): Boolean = tryConsumeClosingChar(']')

    fun readObjectSeparatorOrEnd(context: String): Boolean = readSeparatorOrEnd(',', '}', context)

    fun readArraySeparatorOrEnd(context: String): Boolean = readSeparatorOrEnd(',', ']', context)

    fun peekNonWhitespace(): Int {
        while (true) {
            val ch = peekChar()
            if (ch < 0 || !isJsonWhitespace(ch)) return ch
            readChar()
        }
    }

    fun tryConsumeNull(): Boolean {
        if (peekNonWhitespace() == 'n'.code) {
            consumeLiteral("null")
            return true
        }
        return false
    }

    fun countArrayItems(maxCount: Int): Int {
        if (tryConsumeNull()) return 0
        expectChar('[', "array count")
        if (tryConsumeEmptyArrayEnd()) return 0
        var count = 0
        while (true) {
            skipValue()
            if (count < maxCount) count++
            if (!readArraySeparatorOrEnd("array count")) break
        }
        return count
    }

    fun readStringArray(
        maxItems: Int,
        maxItemLen: Int,
    ): List<String> {
        if (tryConsumeNull()) return emptyList()
        if (peekNonWhitespace() != '['.code) {
            skipValue()
            return emptyList()
        }
        expectChar('[', "string array")
        if (tryConsumeEmptyArrayEnd()) return emptyList()
        val items = ArrayList<String>()
        while (true) {
            val value = readNullableScalarAsString(maxItemLen)
            if (value != null && items.size < maxItems) {
                items += value
            }
            if (!readArraySeparatorOrEnd("string array")) break
        }
        return items
    }

    fun readNullableString(maxLen: Int): String? =
        when (peekNonWhitespace()) {
            '"'.code -> readString(maxLen)
            'n'.code -> {
                consumeLiteral("null")
                null
            }
            else -> {
                skipValue()
                null
            }
        }

    fun readNullableScalarAsString(maxLen: Int): String? =
        when (peekNonWhitespace()) {
            '"'.code -> readString(maxLen)
            'n'.code -> {
                consumeLiteral("null")
                null
            }
            '{'.code, '['.code -> {
                skipValue()
                null
            }
            else -> readRawToken(maxLen)
        }

    fun readNullableLong(): Long? {
        val raw = readNullableScalarAsString(MAX_JSON_SCALAR_LENGTH) ?: return null
        raw.toLongOrNull()?.let { return it }
        val asDouble = raw.toDoubleOrNull() ?: return null
        return if (asDouble.isFinite()) asDouble.toLong() else null
    }

    fun readNullableInt(): Int? =
        readNullableLong()?.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())?.toInt()

    fun readNullableDouble(): Double? =
        readNullableScalarAsString(MAX_JSON_SCALAR_LENGTH)?.toDoubleOrNull()?.takeIf { it.isFinite() }

    fun readNullableBoolean(): Boolean? =
        when (readNullableScalarAsString(MAX_JSON_SCALAR_LENGTH)?.lowercase()) {
            "true", "1" -> true
            "false", "0" -> false
            else -> null
        }

    fun readString(maxLen: Int): String {
        expectChar('"', "string start")
        scratch.setLength(0)
        while (true) {
            val ch = readChar()
            if (ch < 0) throw StreamystatsFormatException("Unterminated JSON string")
            if (ch == '"'.code) return scratch.toString()
            val resolved =
                if (ch == '\\'.code) {
                    decodeEscape()
                } else {
                    if (ch < 0x20) throw StreamystatsFormatException("Unescaped control character in JSON string")
                    ch.toChar()
                }
            if (scratch.length < maxLen) {
                scratch.append(resolved)
            }
        }
    }

    /** Iteratively skips any JSON value with bounded nesting depth so huge subtrees use O(1) memory. */
    fun skipValue() {
        val first = peekNonWhitespace()
        if (first < 0) throw StreamystatsFormatException("Unexpected EOF while expecting JSON value")
        if (first != '{'.code && first != '['.code) {
            if (first == '"'.code) {
                readChar()
                skipStringAfterQuote()
            } else {
                readRawToken(MAX_JSON_SCALAR_LENGTH)
            }
            return
        }
        val stack = ArrayDeque<Char>()
        pushContainer(stack, readChar().toChar())
        while (stack.isNotEmpty()) {
            val ch = nextNonWhitespace()
            if (ch < 0) throw StreamystatsFormatException("Unexpected EOF inside JSON container")
            when (ch.toChar()) {
                '"' -> skipStringAfterQuote()
                '{' -> pushContainer(stack, '{')
                '[' -> pushContainer(stack, '[')
                '}' -> popContainer(stack, '{')
                ']' -> popContainer(stack, '[')
                ':', ',' -> Unit
                else -> skipBareTokenTail()
            }
        }
    }

    private fun tryConsumeClosingChar(closing: Char): Boolean {
        if (peekNonWhitespace() == closing.code) {
            readChar()
            return true
        }
        return false
    }

    private fun readSeparatorOrEnd(
        separator: Char,
        closing: Char,
        context: String,
    ): Boolean =
        when (val ch = nextNonWhitespace()) {
            separator.code -> true
            closing.code -> false
            else -> throw StreamystatsFormatException("Expected '$separator' or '$closing' in $context, found ${describeChar(ch)}")
        }

    private fun decodeEscape(): Char {
        val esc = readChar()
        if (esc < 0) throw StreamystatsFormatException("Unterminated escape sequence in JSON string")
        return when (esc.toChar()) {
            '"' -> '"'
            '\\' -> '\\'
            '/' -> '/'
            'b' -> '\b'
            'f' -> '\u000C'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'u' -> decodeUnicodeHex()
            else -> throw StreamystatsFormatException("Invalid JSON escape '\\${esc.toChar()}'")
        }
    }

    private fun decodeUnicodeHex(): Char {
        var code = 0
        repeat(4) {
            val hex = readChar()
            val digit =
                when (hex.toChar()) {
                    in '0'..'9' -> hex - '0'.code
                    in 'a'..'f' -> 10 + hex - 'a'.code
                    in 'A'..'F' -> 10 + hex - 'A'.code
                    else -> throw StreamystatsFormatException("Invalid hex digit in \\u escape")
                }
            code = (code shl 4) or digit
        }
        return code.toChar()
    }

    private fun pushContainer(
        stack: ArrayDeque<Char>,
        opener: Char,
    ) {
        if (stack.size >= MAX_STREAMYSTATS_NESTING_DEPTH) {
            throw StreamystatsFormatException("JSON nesting depth exceeded maximum ($MAX_STREAMYSTATS_NESTING_DEPTH)")
        }
        stack.addLast(opener)
    }

    private fun popContainer(
        stack: ArrayDeque<Char>,
        expectedOpener: Char,
    ) {
        if (stack.isEmpty() || stack.removeLast() != expectedOpener) {
            throw StreamystatsFormatException("Mismatched JSON closing delimiter")
        }
    }

    private fun skipStringAfterQuote() {
        while (true) {
            val ch = readChar()
            if (ch < 0) throw StreamystatsFormatException("Unterminated JSON string")
            if (ch == '"'.code) return
            if (ch == '\\'.code) {
                val esc = readChar()
                if (esc < 0) throw StreamystatsFormatException("Unterminated JSON string escape")
                if (esc == 'u'.code) {
                    repeat(4) {
                        if (readChar() < 0) throw StreamystatsFormatException("Unterminated \\u escape")
                    }
                }
            }
        }
    }

    private fun skipBareTokenTail() {
        while (true) {
            val ch = peekChar()
            if (ch < 0 || isTokenDelimiter(ch)) return
            readChar()
        }
    }

    private fun readRawToken(maxLen: Int): String {
        scratch.setLength(0)
        while (true) {
            val ch = peekChar()
            if (ch < 0 || isTokenDelimiter(ch)) break
            readChar()
            if (scratch.length < maxLen) {
                scratch.append(ch.toChar())
            }
        }
        if (scratch.isEmpty()) throw StreamystatsFormatException("Expected JSON scalar token")
        return scratch.toString()
    }

    private fun consumeLiteral(expected: String) {
        for (c in expected) {
            if (readChar() != c.code) {
                throw StreamystatsFormatException("Expected literal '$expected'")
            }
        }
    }

    private fun nextNonWhitespace(): Int {
        while (true) {
            val ch = readChar()
            if (ch < 0 || !isJsonWhitespace(ch)) return ch
        }
    }

    private fun peekChar(): Int {
        if (peeked == NO_PEEK) {
            peeked = reader.read()
        }
        return peeked
    }

    private fun readChar(): Int {
        val ch =
            if (peeked != NO_PEEK) {
                val tmp = peeked
                peeked = NO_PEEK
                tmp
            } else {
                reader.read()
            }
        if (ch >= 0) {
            if ((++charsRead and CANCEL_CHECK_MASK) == 0L) {
                job?.ensureActive()
            }
            charBudgetRemaining--
            if (charBudgetRemaining < 0) {
                throw StreamystatsFormatException(
                    "Streamystats session object exceeded maximum size ($MAX_STREAMYSTATS_SESSION_CHARS characters)",
                )
            }
        }
        return ch
    }
}

private fun isJsonWhitespace(ch: Int): Boolean =
    ch == ' '.code || ch == '\t'.code || ch == '\r'.code || ch == '\n'.code

private fun isTokenDelimiter(ch: Int): Boolean =
    isJsonWhitespace(ch) || ch == ','.code || ch == '}'.code || ch == ']'.code || ch == ':'.code

private fun describeChar(ch: Int): String = if (ch < 0) "EOF" else "'${ch.toChar()}'"
