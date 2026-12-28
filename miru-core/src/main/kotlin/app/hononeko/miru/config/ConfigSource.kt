package app.hononeko.miru.config

import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

/**
 * Framework-agnostic configuration lookup abstraction used by [AppConfigLoader] and CLI entrypoints
 * so core configuration loading does not depend on Ktor Server's `ApplicationConfig`.
 */
fun interface ConfigSource {
    fun stringOrNull(path: String): String?

    companion object {
        val Empty: ConfigSource = ConfigSource { null }

        fun fromMap(values: Map<String, String>): ConfigSource = MapConfigSource(values)

        fun of(vararg pairs: Pair<String, String>): ConfigSource = MapConfigSource(pairs.toMap())

        fun fromHoconString(content: String): ConfigSource = MapConfigSource(parseSimpleHocon(content))

        fun fromClasspathResource(
            resourceName: String = "application.conf",
            classLoader: ClassLoader = ConfigSource::class.java.classLoader,
        ): ConfigSource? {
            val stream = classLoader.getResourceAsStream(resourceName) ?: return null
            val text =
                stream.use { input ->
                    BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8)).readText()
                }
            return fromHoconString(text)
        }
    }
}

private class MapConfigSource(
    private val values: Map<String, String>,
) : ConfigSource {
    override fun stringOrNull(path: String): String? = values[path]
}

/**
 * Lightweight, zero-dependency character-stream recursive-descent parser for the HOCON subset used
 * by Miru's `application.conf`: nested `key { ... }` / `key = { ... }` / Allman-style blocks,
 * comma- or newline-separated `key = value` / `key: value` scalar entries, double-quoted strings
 * with standard escapes, `#` and `//` comments outside quotes (preserving unquoted URI schemes such
 * as `https://`, `jdbc:postgresql://`, and `file:///`), and balanced `{...}` inside unquoted scalars
 * (such as `${?MIRU_HOST}` or `https://example.com/{id}/hook`).
 */
internal fun parseSimpleHocon(content: String): Map<String, String> = SimpleHoconParser(content).parse()

private class SimpleHoconParser(
    private val content: String,
) {
    private val len: Int = content.length
    private var pos: Int = 0
    private val result = linkedMapOf<String, String>()

    fun parse(): Map<String, String> {
        parseObject(prefix = "", expectClosingBrace = false)
        return result
    }

    private fun parseObject(
        prefix: String,
        expectClosingBrace: Boolean,
    ) {
        while (true) {
            skipObjectSeparators()
            if (pos >= len) return
            if (content[pos] == '}') {
                pos++
                if (expectClosingBrace) return
                continue
            }

            val key = readKey()
            if (key.isEmpty()) {
                skipToEndOfLine()
                continue
            }
            val fullKey = if (prefix.isEmpty()) key else "$prefix.$key"
            skipHorizontalWhitespace()

            if (pos < len && (content[pos] == '=' || content[pos] == ':')) {
                pos++
                parseAssignedValue(fullKey)
                continue
            }

            val savedPos = pos
            skipWhitespaceAndComments()
            if (pos < len && content[pos] == '{') {
                pos++
                parseObject(prefix = fullKey, expectClosingBrace = true)
            } else {
                pos = savedPos
                skipToEndOfLine()
            }
        }
    }

    private fun parseAssignedValue(fullKey: String) {
        skipHorizontalWhitespace()
        if (pos >= len || isValueTerminatorAt(pos)) {
            val savedPos = pos
            skipWhitespaceAndComments()
            if (pos < len && content[pos] == '{') {
                pos++
                parseObject(prefix = fullKey, expectClosingBrace = true)
                return
            }
            pos = savedPos
            consumeTrailingSeparator()
            result[fullKey] = ""
            return
        }

        if (content[pos] == '{' && isNestedBlockAt(pos)) {
            pos++
            parseObject(prefix = fullKey, expectClosingBrace = true)
            return
        }

        if (content[pos] == '"') {
            result[fullKey] = readQuotedString()
            consumeTrailingSeparator()
            return
        }

        result[fullKey] = readUnquotedValue()
    }

    private fun isValueTerminatorAt(index: Int): Boolean =
        content[index] in VALUE_STOP_CHARS || isDoubleSlashAt(index)

    private fun consumeTrailingSeparator() {
        skipHorizontalWhitespace()
        if (pos >= len) return
        when {
            content[pos] == ',' -> pos++
            content[pos] == '#' || isDoubleSlashAt(pos) -> skipToEndOfLine()
        }
    }

    /**
     * Distinguishes a nested HOCON object block (`key = { a = 1 }`, `key = {}`) from an unquoted
     * scalar that begins with `{` (e.g. `password = {secret}123` or `template = {id}`).
     */
    private fun isNestedBlockAt(openBracePos: Int): Boolean {
        var idx = openBracePos + 1
        var depth = 1
        var inQuotes = false
        var escaped = false
        var hasContent = false
        var hasBlockStructure = false
        while (idx < len && depth > 0) {
            val ch = content[idx]
            if (inQuotes) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inQuotes = false
                }
                idx++
                continue
            }
            when {
                ch == '#' || isDoubleSlashAt(idx) -> {
                    idx = skipCommentIndex(idx)
                    continue
                }
                ch == '"' -> {
                    hasContent = true
                    inQuotes = true
                }
                ch == '{' -> {
                    hasContent = true
                    hasBlockStructure = true
                    depth++
                }
                ch == '}' -> depth--
                ch == '=' || ch == ':' -> {
                    if (ch == ':' && isDoubleSlashAt(idx + 1)) {
                        hasContent = true
                        idx += URI_SCHEME_MARKER_LENGTH
                        continue
                    }
                    hasContent = true
                    if (depth == 1) hasBlockStructure = true
                }
                !ch.isWhitespace() -> hasContent = true
            }
            idx++
        }
        if (depth != 0) return hasBlockStructure
        if (idx < len && !isBlockFollowChar(idx)) return false
        return hasBlockStructure || !hasContent
    }

    private fun isBlockFollowChar(index: Int): Boolean {
        val ch = content[index]
        return ch.isWhitespace() || ch in BLOCK_FOLLOW_CHARS || isDoubleSlashAt(index)
    }

    private fun readKey(): String {
        if (content[pos] == '"') {
            return readQuotedString()
        }
        val start = pos
        while (pos < len && !isKeyTerminatorAt(pos)) {
            pos++
        }
        return content.substring(start, pos)
    }

    private fun isKeyTerminatorAt(index: Int): Boolean {
        val ch = content[index]
        return ch.isWhitespace() || ch in KEY_STOP_CHARS || isDoubleSlashAt(index)
    }

    private fun readQuotedString(): String {
        pos++ // consume opening '"'
        val sb = StringBuilder()
        while (pos < len) {
            val ch = content[pos++]
            if (ch == '"') break
            if (ch == '\\' && pos < len) {
                when (val escaped = content[pos++]) {
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    '/' -> sb.append('/')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'u' -> appendUnicodeEscape(sb)
                    else -> {
                        sb.append('\\')
                        sb.append(escaped)
                    }
                }
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun appendUnicodeEscape(sb: StringBuilder) {
        if (pos + UNICODE_ESCAPE_HEX_LENGTH <= len) {
            val hex = content.substring(pos, pos + UNICODE_ESCAPE_HEX_LENGTH)
            if (hex.all(::isHexDigit)) {
                sb.append(hex.toInt(HEX_RADIX).toChar())
                pos += UNICODE_ESCAPE_HEX_LENGTH
                return
            }
        }
        sb.append("\\u")
    }

    private fun isHexDigit(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

    private fun isUriSchemeSlashesAt(
        buffer: StringBuilder,
        index: Int,
    ): Boolean =
        index > 0 &&
            content[index - 1] == ':' &&
            buffer.length >= 2 &&
            buffer[buffer.length - 1] == ':' &&
            isSchemeChar(buffer[buffer.length - 2])

    private fun isSchemeChar(ch: Char): Boolean = ch.isLetterOrDigit() || ch == '+' || ch == '-' || ch == '.'

    private fun readUnquotedValue(): String {
        val sb = StringBuilder()
        var braceDepth = 0
        while (pos < len) {
            val ch = content[pos]
            when {
                ch == '\n' || ch == '\r' -> break
                ch == ',' && braceDepth == 0 -> {
                    pos++
                    break
                }
                ch == '}' -> {
                    if (braceDepth == 0) break
                    braceDepth--
                    sb.append(ch)
                    pos++
                }
                ch == '{' -> {
                    braceDepth++
                    sb.append(ch)
                    pos++
                }
                ch == '#' -> {
                    skipToEndOfLine()
                    break
                }
                isDoubleSlashAt(pos) -> {
                    if (isUriSchemeSlashesAt(sb, pos)) {
                        // Preserve unquoted URI scheme slashes (e.g. https://, jdbc:postgresql://, file:///).
                        while (pos < len && content[pos] == '/') {
                            sb.append('/')
                            pos++
                        }
                    } else {
                        skipToEndOfLine()
                        break
                    }
                }
                else -> {
                    sb.append(ch)
                    pos++
                }
            }
        }
        return sb.toString().trim()
    }

    private fun skipObjectSeparators() {
        while (pos < len) {
            val ch = content[pos]
            when {
                ch.isWhitespace() || ch == ',' -> pos++
                ch == '#' || isDoubleSlashAt(pos) -> skipToEndOfLine()
                else -> return
            }
        }
    }

    private fun skipWhitespaceAndComments() {
        while (pos < len) {
            val ch = content[pos]
            when {
                ch.isWhitespace() -> pos++
                ch == '#' || isDoubleSlashAt(pos) -> skipToEndOfLine()
                else -> return
            }
        }
    }

    private fun skipHorizontalWhitespace() {
        while (pos < len && (content[pos] == ' ' || content[pos] == '\t')) {
            pos++
        }
    }

    private fun skipToEndOfLine() {
        pos = skipCommentIndex(pos)
    }

    private fun skipCommentIndex(startIndex: Int): Int {
        var idx = startIndex
        while (idx < len && content[idx] != '\n' && content[idx] != '\r') {
            idx++
        }
        return idx
    }

    private fun isDoubleSlashAt(index: Int): Boolean =
        index in 0 until len - 1 && content[index] == '/' && content[index + 1] == '/'

    private companion object {
        const val URI_SCHEME_MARKER_LENGTH = 3
        const val UNICODE_ESCAPE_HEX_LENGTH = 4
        const val HEX_RADIX = 16
        val VALUE_STOP_CHARS: Set<Char> = setOf('\n', '\r', ',', '}', '#')
        val BLOCK_FOLLOW_CHARS: Set<Char> = setOf(',', '}', '#')
        val KEY_STOP_CHARS: Set<Char> = setOf('=', ':', '{', '}', ',', '#')
    }
}
