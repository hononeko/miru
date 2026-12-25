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
 * Lightweight, zero-dependency parser for the HOCON subset used by Miru's `application.conf`:
 * nested `key { ... }` blocks, `key = value` (or `key: value`) scalar entries, double-quoted
 * strings with standard escapes, and `#` / `//` comments outside quotes.
 */
@Suppress("CyclomaticComplexMethod", "NestedBlockDepth")
internal fun parseSimpleHocon(content: String): Map<String, String> {
    val result = linkedMapOf<String, String>()
    val pathStack = ArrayDeque<String>()

    for (rawLine in content.lineSequence()) {
        var line = stripCommentsOutsideQuotes(rawLine).trim()
        while (line.isNotEmpty()) {
            if (line.startsWith("}")) {
                if (pathStack.isNotEmpty()) {
                    pathStack.removeLast()
                }
                line = line.substring(1).trimStart()
                continue
            }

            val openBraceIdx = findOutsideQuotes(line, '{')
            val assignIdx = findAssignmentIndex(line)
            val isBlockStart =
                openBraceIdx >= 0 && (assignIdx < 0 || openBraceIdx < assignIdx || line.substring(assignIdx + 1, openBraceIdx).isBlank())

            if (isBlockStart) {
                val rawKey =
                    if (assignIdx in 0 until openBraceIdx) {
                        line.substring(0, assignIdx).trim()
                    } else {
                        line.substring(0, openBraceIdx).trim()
                    }
                val key = unquoteIfQuoted(rawKey)
                if (key.isNotEmpty()) {
                    pathStack.addLast(key)
                }
                line = line.substring(openBraceIdx + 1).trimStart()
                continue
            }

            if (assignIdx > 0) {
                val rawKey = unquoteIfQuoted(line.substring(0, assignIdx).trim())
                val rawValuePart = line.substring(assignIdx + 1).trim()
                val closeBraceIdx = findOutsideQuotes(rawValuePart, '}')
                val valueSlice =
                    if (closeBraceIdx >= 0) {
                        rawValuePart.substring(0, closeBraceIdx).trim()
                    } else {
                        rawValuePart
                    }
                val cleanedValue = unquoteIfQuoted(valueSlice.trimEnd(',').trim())
                if (rawKey.isNotEmpty()) {
                    val fullKey =
                        if (pathStack.isEmpty()) {
                            rawKey
                        } else {
                            pathStack.joinToString(".") + "." + rawKey
                        }
                    result[fullKey] = cleanedValue
                }
                line =
                    if (closeBraceIdx >= 0) {
                        rawValuePart.substring(closeBraceIdx).trimStart()
                    } else {
                        ""
                    }
                continue
            }

            // Unrecognized standalone token (e.g. blank after trimming) — stop processing this line.
            break
        }
    }

    return result
}

private fun stripCommentsOutsideQuotes(line: String): String {
    var inQuotes = false
    var escaped = false
    var i = 0
    while (i < line.length) {
        val ch = line[i]
        when {
            escaped -> escaped = false
            ch == '\\' && inQuotes -> escaped = true
            ch == '"' -> inQuotes = !inQuotes
            !inQuotes && ch == '#' -> return line.substring(0, i)
            !inQuotes && isDoubleSlashAt(line, i) -> {
                if (i > 0 && line[i - 1] == ':') {
                    // Preserve unquoted URI scheme slashes (e.g. https://, jdbc:postgresql://, file:///).
                    i = skipConsecutiveSlashes(line, i)
                    continue
                }
                return line.substring(0, i)
            }
        }
        i++
    }
    return line
}

private fun isDoubleSlashAt(
    line: String,
    index: Int,
): Boolean = line[index] == '/' && index + 1 < line.length && line[index + 1] == '/'

private fun skipConsecutiveSlashes(
    line: String,
    startIndex: Int,
): Int {
    var idx = startIndex
    while (idx < line.length && line[idx] == '/') {
        idx++
    }
    return idx
}

private fun findOutsideQuotes(
    text: String,
    target: Char,
): Int {
    var inQuotes = false
    var escaped = false
    for (i in text.indices) {
        val ch = text[i]
        if (escaped) {
            escaped = false
        } else if (ch == '\\' && inQuotes) {
            escaped = true
        } else if (ch == '"') {
            inQuotes = !inQuotes
        } else if (!inQuotes && ch == target) {
            return i
        }
    }
    return -1
}

private fun findAssignmentIndex(text: String): Int {
    var inQuotes = false
    var escaped = false
    for (i in text.indices) {
        val ch = text[i]
        if (escaped) {
            escaped = false
        } else if (ch == '\\' && inQuotes) {
            escaped = true
        } else if (ch == '"') {
            inQuotes = !inQuotes
        } else if (!inQuotes && (ch == '=' || ch == ':')) {
            return i
        }
    }
    return -1
}

private fun unquoteIfQuoted(raw: String): String {
    if (raw.length >= 2 && raw.first() == '"' && raw.last() == '"') {
        val inner = raw.substring(1, raw.length - 1)
        val sb = StringBuilder(inner.length)
        var i = 0
        while (i < inner.length) {
            val ch = inner[i]
            if (ch == '\\' && i + 1 < inner.length) {
                val next = inner[i + 1]
                when (next) {
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    else -> {
                        sb.append(ch)
                        sb.append(next)
                    }
                }
                i += 2
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }
    return raw
}
