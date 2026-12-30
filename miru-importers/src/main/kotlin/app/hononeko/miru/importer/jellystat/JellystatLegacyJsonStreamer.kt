package app.hononeko.miru.importer.jellystat

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import java.io.Reader

/**
 * Character-level streaming parser for legacy Jellystat JSON backups shaped as
 * `[{"jf_users": [{...}, ...]}, {"jf_playback_activity": [{...}, ...]}]`.
 * Parses only one row object at a time through `kotlinx-serialization-json`.
 */
internal class JellystatLegacyJsonStreamer(
    private val reader: Reader,
    private val warnings: MutableList<String>,
    private val job: Job?,
    private val allowTruncatedEof: Boolean = false,
) {
    private var pushback: Int = -1
    private var malformed: Int = 0
    private var charsSinceCheck: Int = 0
    private val objectBuf = StringBuilder()

    suspend fun stream(
        onRow: suspend (tableName: String, row: JsonObject) -> Either<MiruError, Boolean>,
    ): Either<MiruError, Int> =
        either {
            skipBomAndWhitespace()
            val rootOpen = nextChar()
            ensure(rootOpen == '['.code) {
                MiruError.ValidationError(
                    message = "Expected '[' at start of legacy Jellystat JSON backup",
                    fieldErrors = mapOf("file" to "must start with a JSON array"),
                )
            }

            var keepGoing = true
            while (keepGoing) {
                currentCoroutineContext().ensureActive()
                skipWhitespace()
                when (val ch = nextChar()) {
                    ']'.code -> break
                    -1 -> {
                        ensure(allowTruncatedEof) {
                            truncatedError("Unexpected end of legacy Jellystat JSON backup; expected ']'", "truncated JSON array")
                        }
                        break
                    }
                    ','.code -> continue
                    '{'.code -> keepGoing = streamWrapperObject(onRow).bind()
                    else ->
                        raise(
                            MiruError.ValidationError(
                                message = "Unexpected token '${ch.toChar()}' inside legacy Jellystat JSON array",
                                fieldErrors = mapOf("file" to "must be a valid legacy Jellystat JSON array"),
                            ),
                        )
                }
            }
            malformed
        }

    private suspend fun streamWrapperObject(
        onRow: suspend (tableName: String, row: JsonObject) -> Either<MiruError, Boolean>,
    ): Either<MiruError, Boolean> =
        either {
            var keepGoing = true
            while (keepGoing) {
                currentCoroutineContext().ensureActive()
                skipWhitespace()
                when (nextChar()) {
                    '}'.code -> break
                    -1 -> {
                        ensure(allowTruncatedEof) {
                            truncatedError("Unexpected end of legacy Jellystat JSON backup; expected '}'", "truncated JSON object")
                        }
                        break
                    }
                    ','.code -> continue
                    '"'.code -> keepGoing = streamWrapperEntry(onRow).bind()
                    else ->
                        raise(
                            MiruError.ValidationError(
                                message = "Expected table name string inside legacy Jellystat JSON object",
                                fieldErrors = mapOf("file" to "must be valid JSON"),
                            ),
                        )
                }
            }
            keepGoing
        }

    private suspend fun streamWrapperEntry(
        onRow: suspend (tableName: String, row: JsonObject) -> Either<MiruError, Boolean>,
    ): Either<MiruError, Boolean> =
        either {
            val tableName = readJsonString(maxChars = MAX_JELLYSTAT_KEY_CHARS).bind()
            skipWhitespace()
            val colon = nextChar()
            ensure(colon == ':'.code) {
                MiruError.ValidationError(
                    message = "Expected ':' after key '$tableName' in legacy Jellystat JSON backup",
                    fieldErrors = mapOf("file" to "must be valid JSON"),
                )
            }
            skipWhitespace()
            val valueStart = nextChar()
            when {
                valueStart == '['.code -> streamTableArray(tableName, onRow).bind()
                valueStart >= 0 -> {
                    unread(valueStart)
                    skipJsonValue().bind()
                    true
                }
                else -> {
                    ensure(allowTruncatedEof) {
                        truncatedError(
                            "Unexpected end of legacy Jellystat JSON backup after key '$tableName'",
                            "truncated JSON object",
                        )
                    }
                    true
                }
            }
        }

    private suspend fun streamTableArray(
        tableName: String,
        onRow: suspend (tableName: String, row: JsonObject) -> Either<MiruError, Boolean>,
    ): Either<MiruError, Boolean> =
        either {
            var rowIndex = 0
            var result: Boolean? = null
            while (result == null) {
                currentCoroutineContext().ensureActive()
                skipWhitespace()
                when (val ch = nextChar()) {
                    ']'.code -> result = true
                    -1 -> {
                        ensure(allowTruncatedEof) {
                            truncatedError(
                                "Unexpected end of legacy Jellystat JSON backup inside table '$tableName'; expected ']'",
                                "truncated JSON array",
                            )
                        }
                        result = true
                    }
                    ','.code -> continue
                    '{'.code -> {
                        rowIndex++
                        result = streamTableRow(tableName, rowIndex, onRow).bind()
                    }
                    else -> {
                        unread(ch)
                        skipJsonValue().bind()
                    }
                }
            }
            result
        }

    private suspend fun streamTableRow(
        tableName: String,
        rowIndex: Int,
        onRow: suspend (tableName: String, row: JsonObject) -> Either<MiruError, Boolean>,
    ): Either<MiruError, Boolean?> =
        either {
            val captured = readBalancedObject(firstBrace = '{').bind()
            if (captured == null) {
                malformed++
                warnings.addJellystatWarning(
                    "Skipped oversized row #$rowIndex in Jellystat table '$tableName' " +
                        "(exceeds $MAX_JELLYSTAT_RECORD_CHARS chars)",
                )
                return@either null
            }
            val parsed = parseJellystatJsonObjectOrNull(captured)
            if (parsed == null) {
                malformed++
                warnings.addJellystatWarning("Skipped malformed row #$rowIndex in Jellystat table '$tableName'")
                return@either null
            }
            if (onRow(tableName, parsed).bind()) null else false
        }

    private fun readBalancedObject(firstBrace: Char): Either<MiruError, String?> =
        either {
            objectBuf.setLength(0)
            objectBuf.append(firstBrace)
            var depth = 1
            var inString = false
            var escaped = false
            var overflowed = false
            var drained = 0

            while (depth > 0) {
                val chInt = nextChar()
                ensure(chInt >= 0) {
                    truncatedError("Unexpected end of legacy Jellystat JSON backup inside object", "truncated JSON object")
                }
                val ch = chInt.toChar()
                if (!overflowed) {
                    if (objectBuf.length < MAX_JELLYSTAT_RECORD_CHARS) {
                        objectBuf.append(ch)
                    } else {
                        overflowed = true
                        objectBuf.setLength(0)
                    }
                } else {
                    drained++
                    ensure(drained <= MAX_OVERSIZED_DRAIN_CHARS) {
                        MiruError.ValidationError(
                            message = "Jellystat backup contains an unbounded JSON object exceeding $MAX_OVERSIZED_DRAIN_CHARS chars",
                            fieldErrors = mapOf("file" to "must contain valid JSON objects"),
                        )
                    }
                }

                if (inString) {
                    when {
                        escaped -> escaped = false
                        ch == '\\' -> escaped = true
                        ch == '"' -> inString = false
                    }
                } else {
                    when (ch) {
                        '"' -> inString = true
                        '{' -> depth++
                        '}' -> depth--
                    }
                }
            }
            if (overflowed) null else objectBuf.toString()
        }

    private fun skipJsonValue(): Either<MiruError, Unit> =
        either {
            skipWhitespace()
            val first = nextChar()
            if (first < 0) {
                ensure(allowTruncatedEof) {
                    truncatedError("Unexpected end of legacy Jellystat JSON backup inside value", "truncated JSON value")
                }
                return@either
            }
            when (first.toChar()) {
                '"' -> readJsonString(maxChars = MAX_OVERSIZED_DRAIN_CHARS, discard = true).map {}.bind()
                '{' -> skipComposite(open = '{', close = '}').bind()
                '[' -> skipComposite(open = '[', close = ']').bind()
                else -> skipScalar()
            }
        }

    private fun skipScalar() {
        while (true) {
            val ch = nextChar()
            if (ch < 0) break
            if (isScalarTerminator(ch.toChar())) {
                unread(ch)
                break
            }
        }
    }

    private fun isScalarTerminator(c: Char): Boolean = c == ',' || c == ']' || c == '}' || c.isWhitespace()

    private fun skipComposite(
        open: Char,
        close: Char,
    ): Either<MiruError, Unit> =
        either {
            var depth = 1
            var inString = false
            var escaped = false
            var drained = 0
            while (depth > 0) {
                val chInt = nextChar()
                if (chInt < 0) {
                    ensure(allowTruncatedEof) {
                        truncatedError("Unexpected end of legacy Jellystat JSON backup; expected '$close'", "truncated JSON value")
                    }
                    return@either
                }
                drained++
                ensure(drained <= MAX_OVERSIZED_DRAIN_CHARS) {
                    MiruError.ValidationError(
                        message = "Jellystat backup contains an oversized skipped JSON value",
                        fieldErrors = mapOf("file" to "must be valid JSON"),
                    )
                }
                val ch = chInt.toChar()
                if (inString) {
                    when {
                        escaped -> escaped = false
                        ch == '\\' -> escaped = true
                        ch == '"' -> inString = false
                    }
                } else {
                    when (ch) {
                        '"' -> inString = true
                        open -> depth++
                        close -> depth--
                    }
                }
            }
        }

    private fun readJsonString(
        maxChars: Int,
        discard: Boolean = false,
    ): Either<MiruError, String> =
        either {
            val out = if (discard) null else StringBuilder()
            var count = 0
            var result: String? = null
            while (result == null) {
                val chInt = nextChar()
                ensure(chInt >= 0) {
                    MiruError.ValidationError(
                        message = "Unterminated string literal in legacy Jellystat JSON backup",
                        fieldErrors = mapOf("file" to "must be valid JSON"),
                    )
                }
                val ch = chInt.toChar()
                if (ch == '"') {
                    result = out?.toString().orEmpty()
                } else {
                    val decoded = if (ch == '\\') decodeEscape().bind() else ch
                    count++
                    ensure(count <= maxChars) {
                        MiruError.ValidationError(
                            message = "JSON string literal exceeds maximum supported length ($maxChars chars)",
                            fieldErrors = mapOf("file" to "must be valid Jellystat JSON"),
                        )
                    }
                    out?.append(decoded)
                }
            }
            result
        }

    private fun decodeEscape(): Either<MiruError, Char> =
        either {
            val esc = nextChar()
            ensure(esc >= 0) {
                MiruError.ValidationError("Unterminated escape sequence in legacy Jellystat JSON backup")
            }
            when (val c = esc.toChar()) {
                '"', '\\', '/' -> c
                'b' -> '\b'
                'f' -> '\u000C'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    val hex = CharArray(MAX_JSON_ESCAPE_HEX_DIGITS)
                    for (i in 0 until MAX_JSON_ESCAPE_HEX_DIGITS) {
                        val h = nextChar()
                        ensure(h >= 0) {
                            MiruError.ValidationError("Truncated unicode escape in legacy Jellystat JSON backup")
                        }
                        hex[i] = h.toChar()
                    }
                    String(hex).toIntOrNull(RADIX_HEX)?.toChar()
                        ?: raise(MiruError.ValidationError("Invalid unicode escape in legacy Jellystat JSON backup"))
                }
                else -> c
            }
        }

    private fun truncatedError(
        message: String,
        fieldError: String,
    ): MiruError.ValidationError = MiruError.ValidationError(message = message, fieldErrors = mapOf("file" to fieldError))

    private fun skipBomAndWhitespace() {
        val first = nextChar()
        if (first >= 0 && first.toChar() != UTF8_BOM) {
            unread(first)
        }
        skipWhitespace()
    }

    private fun skipWhitespace() {
        while (true) {
            val ch = nextChar()
            if (ch < 0) return
            if (!ch.toChar().isWhitespace()) {
                unread(ch)
                return
            }
        }
    }

    private fun nextChar(): Int {
        if (pushback >= 0) {
            val ch = pushback
            pushback = -1
            return ch
        }
        if (++charsSinceCheck >= CANCELLATION_CHECK_INTERVAL) {
            charsSinceCheck = 0
            job?.ensureActive()
        }
        return reader.read()
    }

    private fun unread(ch: Int) {
        pushback = ch
    }
}
