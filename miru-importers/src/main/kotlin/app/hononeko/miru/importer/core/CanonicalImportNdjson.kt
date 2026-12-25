@file:OptIn(ExperimentalSerializationApi::class)

package app.hononeko.miru.importer.core

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private const val GZIP_MAGIC_BYTE_0 = 0x1F
private const val GZIP_MAGIC_BYTE_1 = 0x8B

/**
 * Dedicated streaming NDJSON codec for [CanonicalImportRecord] streams (`.ndjson` / `.ndjson.gz`).
 *
 * Built-in importers pass [CanonicalImportRecord] objects directly in memory to
 * [CanonicalHistoryImportPort] with zero JSON serialization overhead; this codec powers golden-file
 * contract tests and future CLI/HTTP canonical transport.
 */
object CanonicalImportNdjson {
    val json: Json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
            classDiscriminator = "type"
        }

    fun encodeLine(record: CanonicalImportRecord): String = json.encodeToString<CanonicalImportRecord>(record)

    fun encodeToString(records: Iterable<CanonicalImportRecord>): String =
        buildString {
            for (record in records) {
                append(encodeLine(record))
                append('\n')
            }
        }

    fun encodeToStream(
        records: Sequence<CanonicalImportRecord>,
        output: OutputStream,
        gzip: Boolean = false,
    ) {
        val targetStream = if (gzip) GZIPOutputStream(output) else output
        val writer = BufferedWriter(OutputStreamWriter(targetStream, Charsets.UTF_8))
        try {
            for (record in records) {
                writer.write(encodeLine(record))
                writer.newLine()
            }
            writer.flush()
            if (targetStream is GZIPOutputStream) {
                targetStream.finish()
            }
        } finally {
            if (gzip) {
                targetStream.close()
            }
        }
    }

    suspend fun decodeFromString(raw: String): Either<MiruError, List<CanonicalImportRecord>> =
        either {
            val decoded = mutableListOf<CanonicalImportRecord>()
            decodeFromStream(ByteArrayInputStream(raw.toByteArray(Charsets.UTF_8)), gzip = false) { record ->
                decoded += record
                Either.Right(Unit)
            }.map {}.bind()
            decoded
        }

    /**
     * Streams line-delimited [CanonicalImportRecord] entries in O(1) memory, enforcing that the first
     * non-blank record is a valid [CanonicalImportRecord.Manifest] with a supported `schemaVersion`.
     *
     * When [gzip] is `null`, gzipped streams (`.ndjson.gz`) are detected automatically via magic bytes.
     */
    suspend fun decodeFromStream(
        input: InputStream,
        gzip: Boolean? = null,
        onRecord: suspend (CanonicalImportRecord) -> Either<MiruError, Unit>,
    ): Either<MiruError, CanonicalImportRecord.Manifest> =
        either {
            val buffered = if (input is BufferedInputStream) input else BufferedInputStream(input)
            val isGzip = gzip ?: isGzipStream(buffered)
            val decodedStream =
                if (isGzip) {
                    Either
                        .catch { GZIPInputStream(buffered) }
                        .mapLeft { ex ->
                            MiruError.ValidationError(
                                message = "Invalid gzipped canonical NDJSON stream: ${ex.message ?: "corrupt gzip"}",
                            )
                        }.bind()
                } else {
                    buffered
                }

            var manifest: CanonicalImportRecord.Manifest? = null
            var lineNumber = 0

            BufferedReader(InputStreamReader(decodedStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val rawLine =
                        Either
                            .catch { reader.readLine() }
                            .mapLeft { ex ->
                                MiruError.ValidationError(
                                    message = "Failed to read canonical NDJSON at line ${lineNumber + 1}: ${ex.message ?: "I/O error"}",
                                )
                            }.bind()
                            ?: break
                    lineNumber++
                    val trimmed = rawLine.trim()
                    if (trimmed.isEmpty()) continue

                    val record = decodeLine(trimmed, lineNumber).bind()
                    if (manifest == null) {
                        ensure(record is CanonicalImportRecord.Manifest) {
                            MiruError.ValidationError(
                                message =
                                    "Canonical import stream must begin with a 'manifest' record (found at line $lineNumber)",
                            )
                        }
                        validateManifest(record).bind()
                        manifest = record
                        onRecord(record).bind()
                    } else {
                        ensure(record !is CanonicalImportRecord.Manifest) {
                            MiruError.ValidationError(
                                message = "Unexpected duplicate 'manifest' record at line $lineNumber",
                            )
                        }
                        onRecord(record).bind()
                    }
                }
            }

            manifest ?: raise(MiruError.ValidationError("Canonical import stream is empty (missing manifest record)"))
        }

    fun validateManifest(manifest: CanonicalImportRecord.Manifest): Either<MiruError.ValidationError, Unit> =
        either {
            ensure(manifest.schemaVersion == CANONICAL_IMPORT_SCHEMA_VERSION) {
                MiruError.ValidationError(
                    message =
                        "Unsupported canonical import schemaVersion ${manifest.schemaVersion}; " +
                            "expected $CANONICAL_IMPORT_SCHEMA_VERSION",
                    fieldErrors = mapOf("schemaVersion" to "unsupported schema version ${manifest.schemaVersion}"),
                )
            }
            ensure(manifest.source.trim().isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Canonical import manifest source must not be blank",
                    fieldErrors = mapOf("source" to "must not be blank"),
                )
            }
        }

    private fun decodeLine(
        line: String,
        lineNumber: Int,
    ): Either<MiruError.ValidationError, CanonicalImportRecord> =
        Either
            .catch { json.decodeFromString<CanonicalImportRecord>(line) }
            .mapLeft { ex ->
                val detail =
                    when (ex) {
                        is SerializationException -> ex.message ?: "invalid JSON"
                        else -> ex.message ?: ex::class.simpleName.orEmpty()
                    }
                MiruError.ValidationError(
                    message = "Malformed canonical NDJSON record at line $lineNumber: $detail",
                )
            }

    private fun isGzipStream(stream: BufferedInputStream): Boolean {
        stream.mark(2)
        val b0 = stream.read()
        val b1 = stream.read()
        stream.reset()
        return b0 == GZIP_MAGIC_BYTE_0 && b1 == GZIP_MAGIC_BYTE_1
    }
}
