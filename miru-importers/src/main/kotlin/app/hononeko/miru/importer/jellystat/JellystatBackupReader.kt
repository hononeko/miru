package app.hononeko.miru.importer.jellystat

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.port.DEFAULT_JELLYSTAT_MAX_UPLOAD_BYTES
import app.hononeko.miru.importer.port.JellystatBackupFormat
import app.hononeko.miru.importer.port.jellystatUploadTooLarge
import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

private const val GZIP_MAGIC_BYTE_0 = 0x1F
private const val GZIP_MAGIC_BYTE_1 = 0x8B
private const val UTF8_BOM = '\uFEFF'
internal const val MAX_JELLYSTAT_RECORD_CHARS = 256 * 1024
private const val MAX_OVERSIZED_DRAIN_CHARS = 16 * 1024 * 1024
private const val DEFAULT_PEEK_MAX_BYTES = 2L * 1024L * 1024L
private const val SNIFF_BUFFER_BYTES = 4 * 1024
private const val MAX_JSON_ESCAPE_HEX_DIGITS = 4
private const val RADIX_HEX = 16
private const val MAX_JELLYSTAT_KEY_CHARS = 1_024
private const val CANCELLATION_CHECK_INTERVAL = 4_096

private class UncompressedLimitExceededException(
    val maxBytes: Long,
    val bytesRead: Long,
) : IOException("Decompressed Jellystat backup exceeded limit of $maxBytes bytes")

internal data class JellystatStreamStats(
    val format: JellystatBackupFormat,
    val malformedRecords: Int,
)

/**
 * Pure `kotlinx-serialization-json` streaming reader for Jellystat built-in backups in both modern
 * `.jsonl` (`{"type":"row","table":"...","data":{...}}`) and legacy `.json` array
 * (`[{"jf_users":[...]}, {"jf_playback_activity":[...]}]`) formats, with optional `.gz` support.
 */
object JellystatBackupReader {
    /**
     * Detects the backup format at [path] by sniffing the first non-whitespace byte after optional
     * UTF-8 BOM. When [allowGzip] is `false`, rejects raw gzip streams (used after stager gunzip).
     */
    suspend fun detectFormat(
        path: Path,
        allowGzip: Boolean = true,
    ): Either<MiruError, JellystatBackupFormat> =
        withContext(Dispatchers.IO) {
            either {
                catchBackupIoErrors {
                    openBufferedInput(path, allowGzip = allowGzip).bind().use { input ->
                        sniffFormat(input).bind()
                    }
                }
            }
        }

    /**
     * Scans up to [maxBytes] (uncompressed) of [path] to extract the first `jf_playback_activity`
     * `ServerId` hint without reading an entire large backup during upload finalization.
     */
    suspend fun peekFirstServerId(
        path: Path,
        maxBytes: Long = DEFAULT_PEEK_MAX_BYTES,
        allowGzip: Boolean = true,
    ): String? =
        withContext(Dispatchers.IO) {
            var foundServerId: String? = null
            streamRowsInternal(
                path = path,
                allowGzip = allowGzip,
                maxUncompressedBytes = maxBytes,
                truncateAtLimit = true,
                warnings = mutableListOf(),
                onRow = { table, row ->
                    if (table == "jf_playback_activity") {
                        val candidate = normalizeJellyfinId(row.stringOrNull("ServerId"))
                        if (candidate != null) {
                            foundServerId = candidate
                            return@streamRowsInternal Either.Right(false)
                        }
                    }
                    Either.Right(true)
                },
            )
            foundServerId
        }

    /**
     * Streams table rows one object at a time in O(1) memory, invoking [onRow] with `(tableName, dataObject)`.
     * Returning `false` from [onRow] stops streaming cleanly without error.
     */
    internal suspend fun streamRows(
        path: Path,
        warnings: MutableList<String>,
        allowGzip: Boolean = true,
        maxUncompressedBytes: Long = DEFAULT_JELLYSTAT_MAX_UPLOAD_BYTES,
        onRow: suspend (tableName: String, row: JsonObject) -> Either<MiruError, Boolean>,
    ): Either<MiruError, JellystatStreamStats> =
        withContext(Dispatchers.IO) {
            streamRowsInternal(
                path = path,
                allowGzip = allowGzip,
                maxUncompressedBytes = maxUncompressedBytes,
                truncateAtLimit = false,
                warnings = warnings,
                onRow = onRow,
            )
        }

    private suspend fun streamRowsInternal(
        path: Path,
        allowGzip: Boolean,
        maxUncompressedBytes: Long,
        truncateAtLimit: Boolean,
        warnings: MutableList<String>,
        onRow: suspend (tableName: String, row: JsonObject) -> Either<MiruError, Boolean>,
    ): Either<MiruError, JellystatStreamStats> =
        either {
            catchBackupIoErrors {
                openBufferedInput(
                    path = path,
                    allowGzip = allowGzip,
                    maxUncompressedBytes = maxUncompressedBytes,
                    truncateAtLimit = truncateAtLimit,
                ).bind().use { input ->
                    val format = sniffFormat(input).bind()
                    val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
                    val job = currentCoroutineContext()[Job]
                    val malformed =
                        when (format) {
                            JellystatBackupFormat.JSONL -> streamJsonl(reader, warnings, job, onRow).bind()
                            JellystatBackupFormat.LEGACY_JSON ->
                                LegacyJsonArrayStreamer(
                                    reader = reader,
                                    warnings = warnings,
                                    job = job,
                                    allowTruncatedEof = truncateAtLimit,
                                ).stream(onRow).bind()
                        }
                    JellystatStreamStats(format = format, malformedRecords = malformed)
                }
            }
        }

    private inline fun <T> Raise<MiruError>.catchBackupIoErrors(block: () -> T): T =
        try {
            block()
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: UncompressedLimitExceededException) {
            raise(jellystatUploadTooLarge(ex.maxBytes, receivedBytes = ex.bytesRead))
        } catch (ex: ZipException) {
            raise(
                MiruError.ValidationError(
                    message = "Invalid gzip-compressed Jellystat backup: ${ex.message ?: "corrupt gzip stream"}",
                    fieldErrors = mapOf("file" to "must be a valid gzip stream"),
                ),
            )
        } catch (ex: EOFException) {
            raise(
                MiruError.ValidationError(
                    message = "Unexpected end of Jellystat backup: ${ex.message ?: "truncated stream"}",
                    fieldErrors = mapOf("file" to "must not be truncated"),
                ),
            )
        } catch (ex: IOException) {
            raise(
                MiruError.ValidationError(
                    message = "Failed to read Jellystat backup: ${ex.message ?: "I/O error"}",
                    fieldErrors = mapOf("file" to "must be a readable Jellystat backup"),
                ),
            )
        }

    private fun openBufferedInput(
        path: Path,
        allowGzip: Boolean,
        maxUncompressedBytes: Long? = DEFAULT_JELLYSTAT_MAX_UPLOAD_BYTES,
        truncateAtLimit: Boolean = false,
    ): Either<MiruError, BufferedInputStream> =
        either {
            val exists = Files.isRegularFile(path)
            ensure(exists) {
                MiruError.NotFound("JellystatBackup", path.fileName?.toString() ?: path.toString())
            }
            val raw =
                Either
                    .catch { BufferedInputStream(Files.newInputStream(path), SNIFF_BUFFER_BYTES) }
                    .mapLeft { ex ->
                        MiruError.ValidationError(
                            message = "Unable to open Jellystat backup: ${ex.message ?: "I/O error"}",
                            fieldErrors = mapOf("file" to "must be readable"),
                        )
                    }.bind()
            val isGzip =
                try {
                    hasGzipMagic(raw)
                } catch (ex: IOException) {
                    Either.catch { raw.close() }.fold(ifLeft = {}, ifRight = {})
                    throw ex
                }
            if (isGzip && !allowGzip) {
                Either.catch { raw.close() }.fold(ifLeft = {}, ifRight = {})
                raise(
                    MiruError.ValidationError(
                        message = "Jellystat backup appears to be gzip-compressed; upload it with contentEncoding 'gzip'",
                        fieldErrors = mapOf("contentEncoding" to "must be 'gzip' for compressed backups"),
                    ),
                )
            }
            val decoded: InputStream =
                if (isGzip) {
                    Either
                        .catch { GZIPInputStream(raw, SNIFF_BUFFER_BYTES) }
                        .mapLeft { ex ->
                            Either.catch { raw.close() }.fold(ifLeft = {}, ifRight = {})
                            MiruError.ValidationError(
                                message = "Invalid gzip-compressed Jellystat backup: ${ex.message ?: "corrupt gzip stream"}",
                                fieldErrors = mapOf("file" to "must be a valid gzip stream"),
                            )
                        }.bind()
                } else {
                    raw
                }
            val bounded =
                maxUncompressedBytes?.let { BoundedInputStream(decoded, it, truncateAtLimit = truncateAtLimit) }
                    ?: decoded
            BufferedInputStream(bounded, SNIFF_BUFFER_BYTES)
        }

    private fun isAsciiWhitespace(b: Int): Boolean =
        b == ' '.code || b == '\t'.code || b == '\r'.code || b == '\n'.code

    private fun hasGzipMagic(input: BufferedInputStream): Boolean {
        input.mark(2)
        val b0 = input.read()
        val b1 = input.read()
        input.reset()
        return b0 == GZIP_MAGIC_BYTE_0 && b1 == GZIP_MAGIC_BYTE_1
    }

    private fun sniffFormat(input: BufferedInputStream): Either<MiruError, JellystatBackupFormat> =
        either {
            input.mark(SNIFF_BUFFER_BYTES)
            var bytesScanned = 0
            // Skip optional UTF-8 BOM (EF BB BF)
            val b0 = input.read()
            val b1 = if (b0 == 0xEF) input.read() else -1
            val b2 = if (b0 == 0xEF && b1 == 0xBB) input.read() else -1
            val hasBom = b0 == 0xEF && b1 == 0xBB && b2 == 0xBF
            input.reset()
            if (hasBom) {
                repeat(3) { input.read() }
                bytesScanned += 3
            }

            var firstNonWs = -1
            while (bytesScanned < SNIFF_BUFFER_BYTES) {
                val b = input.read()
                if (b < 0) break
                bytesScanned++
                if (!isAsciiWhitespace(b)) {
                    firstNonWs = b
                    break
                }
            }
            input.reset()
            when (firstNonWs) {
                '{'.code -> JellystatBackupFormat.JSONL
                '['.code -> JellystatBackupFormat.LEGACY_JSON
                -1 ->
                    raise(
                        MiruError.ValidationError(
                            message = "Jellystat backup file is empty or contains only whitespace",
                            fieldErrors = mapOf("file" to "must not be empty"),
                        ),
                    )
                else ->
                    raise(
                        MiruError.ValidationError(
                            message =
                                "Unrecognized Jellystat backup format; expected JSONL ('{...}') or legacy JSON array ('[...]')",
                            fieldErrors = mapOf("file" to "must be a Jellystat .jsonl, .json, or .gz backup"),
                        ),
                    )
            }
        }

    private suspend fun streamJsonl(
        reader: BufferedReader,
        warnings: MutableList<String>,
        job: Job?,
        onRow: suspend (tableName: String, row: JsonObject) -> Either<MiruError, Boolean>,
    ): Either<MiruError, Int> =
        either {
            var lineNumber = 0
            var malformed = 0
            val lineBuf = StringBuilder()

            while (true) {
                currentCoroutineContext().ensureActive()
                val readResult = readBoundedLine(reader, lineBuf, MAX_JELLYSTAT_RECORD_CHARS, job).bind()
                if (readResult == BoundedLineResult.EOF) break
                lineNumber++
                if (readResult == BoundedLineResult.OVERFLOW) {
                    malformed++
                    warnings.addJellystatWarning(
                        "Skipped Jellystat JSONL line $lineNumber: exceeds maximum record size ($MAX_JELLYSTAT_RECORD_CHARS chars)",
                    )
                    continue
                }
                val trimmed = lineBuf.toString().trim().let { if (lineNumber == 1) it.removePrefix(UTF8_BOM.toString()) else it }
                if (trimmed.isEmpty()) continue

                val obj =
                    Either
                        .catch { JELLYSTAT_JSON.parseToJsonElement(trimmed) as? JsonObject }
                        .fold(
                            ifLeft = { ex ->
                                if (ex is SerializationException || ex is IllegalArgumentException) {
                                    null
                                } else {
                                    throw ex
                                }
                            },
                            ifRight = { it },
                        )
                if (obj == null) {
                    malformed++
                    warnings.addJellystatWarning("Skipped malformed Jellystat JSONL line $lineNumber")
                    continue
                }

                val recordType = (obj["type"] as? JsonPrimitive)?.content?.trim()?.lowercase()
                if (recordType != "row") continue
                val table = obj.stringOrNull("table")
                val data = obj["data"] as? JsonObject
                if (table == null || data == null) continue

                val keepGoing = onRow(table, data).bind()
                if (!keepGoing) break
            }
            malformed
        }

    private enum class BoundedLineResult { OK, OVERFLOW, EOF }

    private fun readBoundedLine(
        reader: Reader,
        dest: StringBuilder,
        maxChars: Int,
        job: Job?,
    ): Either<MiruError, BoundedLineResult> =
        either {
            dest.setLength(0)
            var overflowed = false
            var drained = 0
            var charsSinceCheck = 0
            var readAny = false
            while (true) {
                if (++charsSinceCheck >= CANCELLATION_CHECK_INTERVAL) {
                    charsSinceCheck = 0
                    job?.ensureActive()
                }
                val chInt = reader.read()
                if (chInt < 0) {
                    return@either when {
                        !readAny -> BoundedLineResult.EOF
                        overflowed -> BoundedLineResult.OVERFLOW
                        else -> BoundedLineResult.OK
                    }
                }
                readAny = true
                val ch = chInt.toChar()
                if (ch == '\n') {
                    return@either if (overflowed) BoundedLineResult.OVERFLOW else BoundedLineResult.OK
                }
                if (ch == '\r') continue
                if (!overflowed) {
                    if (dest.length < maxChars) {
                        dest.append(ch)
                    } else {
                        overflowed = true
                        dest.setLength(0)
                    }
                } else {
                    drained++
                    ensure(drained <= MAX_OVERSIZED_DRAIN_CHARS) {
                        MiruError.ValidationError(
                            message = "Jellystat backup contains an unbounded line exceeding $MAX_OVERSIZED_DRAIN_CHARS characters",
                            fieldErrors = mapOf("file" to "must contain valid newline-delimited JSON records"),
                        )
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            BoundedLineResult.EOF
        }
}

private class BoundedInputStream(
    private val delegate: InputStream,
    private val maxBytes: Long,
    private val truncateAtLimit: Boolean,
) : InputStream() {
    private var bytesRead: Long = 0L

    override fun read(): Int {
        if (bytesRead >= maxBytes) {
            if (truncateAtLimit) return -1
            val probe = delegate.read()
            if (probe < 0) return -1
            bytesRead++
            throw UncompressedLimitExceededException(maxBytes = maxBytes, bytesRead = bytesRead)
        }
        val b = delegate.read()
        if (b >= 0) bytesRead++
        return b
    }

    override fun read(
        b: ByteArray,
        off: Int,
        len: Int,
    ): Int {
        val remaining = maxBytes - bytesRead
        if (remaining <= 0L) {
            if (truncateAtLimit) return -1
            val probe = delegate.read()
            if (probe < 0) return -1
            bytesRead++
            throw UncompressedLimitExceededException(maxBytes = maxBytes, bytesRead = bytesRead)
        }
        val read = delegate.read(b, off, minOf(len.toLong(), remaining).toInt())
        if (read > 0) bytesRead += read
        return read
    }

    override fun close() {
        delegate.close()
    }
}

/**
 * Character-level streaming parser for legacy Jellystat JSON backups shaped as
 * `[{"jf_users": [{...}, ...]}, {"jf_playback_activity": [{...}, ...]}]`.
 * Parses only one row object at a time through `kotlinx-serialization-json`.
 */
private class LegacyJsonArrayStreamer(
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
                    -1 ->
                        if (allowTruncatedEof) {
                            break
                        } else {
                            raise(
                                MiruError.ValidationError(
                                    message = "Unexpected end of legacy Jellystat JSON backup; expected ']'",
                                    fieldErrors = mapOf("file" to "truncated JSON array"),
                                ),
                            )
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
                    -1 ->
                        if (allowTruncatedEof) {
                            break
                        } else {
                            raise(
                                MiruError.ValidationError(
                                    message = "Unexpected end of legacy Jellystat JSON backup; expected '}'",
                                    fieldErrors = mapOf("file" to "truncated JSON object"),
                                ),
                            )
                        }
                    ','.code -> continue
                    '"'.code -> {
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
                        if (valueStart == '['.code) {
                            keepGoing = streamTableArray(tableName, onRow).bind()
                        } else if (valueStart >= 0) {
                            unread(valueStart)
                            skipJsonValue().bind()
                        } else if (!allowTruncatedEof) {
                            raise(
                                MiruError.ValidationError(
                                    message = "Unexpected end of legacy Jellystat JSON backup after key '$tableName'",
                                    fieldErrors = mapOf("file" to "truncated JSON object"),
                                ),
                            )
                        }
                    }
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

    private suspend fun streamTableArray(
        tableName: String,
        onRow: suspend (tableName: String, row: JsonObject) -> Either<MiruError, Boolean>,
    ): Either<MiruError, Boolean> =
        either {
            var rowIndex = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                skipWhitespace()
                when (val ch = nextChar()) {
                    ']'.code -> return@either true
                    -1 ->
                        if (allowTruncatedEof) {
                            return@either true
                        } else {
                            raise(
                                MiruError.ValidationError(
                                    message = "Unexpected end of legacy Jellystat JSON backup inside table '$tableName'; expected ']'",
                                    fieldErrors = mapOf("file" to "truncated JSON array"),
                                ),
                            )
                        }
                    ','.code -> continue
                    '{'.code -> {
                        rowIndex++
                        val captured = readBalancedObject(firstBrace = '{').bind()
                        if (captured == null) {
                            malformed++
                            warnings.addJellystatWarning(
                                "Skipped oversized row #$rowIndex in Jellystat table '$tableName' " +
                                    "(exceeds $MAX_JELLYSTAT_RECORD_CHARS chars)",
                            )
                            continue
                        }
                        val parsed =
                            Either
                                .catch { JELLYSTAT_JSON.parseToJsonElement(captured) as? JsonObject }
                                .fold(
                                    ifLeft = { ex ->
                                        if (ex is SerializationException || ex is IllegalArgumentException) {
                                            null
                                        } else {
                                            throw ex
                                        }
                                    },
                                    ifRight = { it },
                                )
                        if (parsed == null) {
                            malformed++
                            warnings.addJellystatWarning(
                                "Skipped malformed row #$rowIndex in Jellystat table '$tableName'",
                            )
                            continue
                        }
                        val keepGoing = onRow(tableName, parsed).bind()
                        if (!keepGoing) return@either false
                    }
                    else -> {
                        unread(ch)
                        skipJsonValue().bind()
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            true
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
                    MiruError.ValidationError(
                        message = "Unexpected end of legacy Jellystat JSON backup inside object",
                        fieldErrors = mapOf("file" to "truncated JSON object"),
                    )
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
                    MiruError.ValidationError(
                        message = "Unexpected end of legacy Jellystat JSON backup inside value",
                        fieldErrors = mapOf("file" to "truncated JSON value"),
                    )
                }
                return@either
            }
            when (first.toChar()) {
                '"' -> {
                    readJsonString(maxChars = MAX_OVERSIZED_DRAIN_CHARS, discard = true).map {}.bind()
                }
                '{' -> {
                    skipComposite(open = '{', close = '}').bind()
                }
                '[' -> {
                    skipComposite(open = '[', close = ']').bind()
                }
                else -> {
                    while (true) {
                        val ch = nextChar()
                        if (ch < 0) break
                        if (isScalarTerminator(ch.toChar())) {
                            unread(ch)
                            break
                        }
                    }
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
                        MiruError.ValidationError(
                            message = "Unexpected end of legacy Jellystat JSON backup; expected '$close'",
                            fieldErrors = mapOf("file" to "truncated JSON value"),
                        )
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
            while (true) {
                val chInt = nextChar()
                ensure(chInt >= 0) {
                    MiruError.ValidationError(
                        message = "Unterminated string literal in legacy Jellystat JSON backup",
                        fieldErrors = mapOf("file" to "must be valid JSON"),
                    )
                }
                val ch = chInt.toChar()
                if (ch == '"') return@either out?.toString().orEmpty()
                val decoded =
                    if (ch == '\\') {
                        decodeEscape().bind()
                    } else {
                        ch
                    }
                count++
                ensure(count <= maxChars) {
                    MiruError.ValidationError(
                        message = "JSON string literal exceeds maximum supported length ($maxChars chars)",
                        fieldErrors = mapOf("file" to "must be valid Jellystat JSON"),
                    )
                }
                out?.append(decoded)
            }
            @Suppress("UNREACHABLE_CODE")
            ""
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
