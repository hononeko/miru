package app.hononeko.miru.importer.playbackreporting

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.port.PlaybackReportingFormat
import app.hononeko.miru.importer.port.playbackReportingUploadTooLarge
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPInputStream

internal val SQLITE_MAGIC_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
private const val GZIP_MAGIC_BYTE_1: Byte = 0x1f
private const val GZIP_MAGIC_BYTE_2: Byte = 0x8b.toByte()
private const val PROBE_BUFFER_SIZE = 8_192
private const val DECOMPRESS_BUFFER_SIZE = 16 * 1024
private const val UTF8_MAX_CONTINUATION_TAIL = 3

/**
 * Sniffs Jellyfin Playback Reporting input files (gzip detection, SQLite magic header vs UTF-8 TSV)
 * and provides zip-bomb-safe gzip decompression shared by staging, direct upload, and CLI paths.
 */
object PlaybackReportingFormatDetector {
    fun isGzipFile(file: Path): Boolean {
        if (!Files.isRegularFile(file) || !Files.isReadable(file)) return false
        return Either
            .catch {
                Files.newInputStream(file).use { input ->
                    val header = input.readNBytes(2)
                    header.size == 2 && header[0] == GZIP_MAGIC_BYTE_1 && header[1] == GZIP_MAGIC_BYTE_2
                }
            }.getOrNull() == true
    }

    fun hasSqliteMagicHeader(file: Path): Boolean {
        if (!Files.isRegularFile(file) || !Files.isReadable(file)) return false
        return Either
            .catch {
                Files.newInputStream(file).use { input ->
                    input.readNBytes(SQLITE_MAGIC_HEADER.size).contentEquals(SQLITE_MAGIC_HEADER)
                }
            }.getOrNull() == true
    }

    fun detect(file: Path): Either<MiruError.ValidationError, PlaybackReportingFormat> =
        either {
            ensure(Files.exists(file) && Files.isRegularFile(file) && Files.isReadable(file)) {
                MiruError.ValidationError("Invalid Playback Reporting file")
            }
            val sample =
                Either
                    .catch {
                        Files.newInputStream(file).use { input ->
                            input.readNBytes(PROBE_BUFFER_SIZE)
                        }
                    }.getOrNull()
                    ?: raise(MiruError.ValidationError("Invalid Playback Reporting file"))

            ensure(sample.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Playback Reporting file is empty",
                    fieldErrors = mapOf("file" to "must not be empty"),
                )
            }

            if (sample.size >= SQLITE_MAGIC_HEADER.size &&
                sample.copyOfRange(0, SQLITE_MAGIC_HEADER.size).contentEquals(SQLITE_MAGIC_HEADER)
            ) {
                return@either PlaybackReportingFormat.SQLITE
            }

            ensure(sample.none { it == 0.toByte() }) {
                MiruError.ValidationError(
                    message = "Unrecognized Playback Reporting file: expected a SQLite database or UTF-8 TSV backup",
                    fieldErrors = mapOf("file" to "must be a SQLite .db or UTF-8 .tsv file"),
                )
            }

            val decoded = decodeUtf8Sample(sample, isFullFile = sample.size < PROBE_BUFFER_SIZE).bind()
            val firstNonBlankLine =
                decoded
                    .removePrefix("\uFEFF")
                    .lineSequence()
                    .firstOrNull { it.isNotBlank() }
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Playback Reporting TSV file contains no data rows",
                            fieldErrors = mapOf("file" to "must contain TSV playback rows"),
                        ),
                    )
            ensure(firstNonBlankLine.contains('\t')) {
                MiruError.ValidationError(
                    message = "Unrecognized Playback Reporting file: expected a SQLite database or tab-separated TSV backup",
                    fieldErrors = mapOf("file" to "must be a SQLite .db or tab-separated .tsv file"),
                )
            }
            PlaybackReportingFormat.TSV
        }

    private fun decodeUtf8Sample(
        sample: ByteArray,
        isFullFile: Boolean,
    ): Either<MiruError.ValidationError, String> {
        val trimLimit = if (isFullFile) 0 else UTF8_MAX_CONTINUATION_TAIL
        val decoder =
            Charsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        for (trim in 0..trimLimit) {
            val length = sample.size - trim
            if (length <= 0) break
            decoder.reset()
            try {
                return Either.Right(decoder.decode(ByteBuffer.wrap(sample, 0, length)).toString())
            } catch (_: CharacterCodingException) {
                // Retry with a shorter tail only when the sample may have split a trailing UTF-8 code point.
            }
        }
        return Either.Left(
            MiruError.ValidationError(
                message = "Playback Reporting TSV file is not valid UTF-8",
                fieldErrors = mapOf("file" to "must be valid UTF-8 text or a SQLite database"),
            ),
        )
    }

    internal suspend fun decompressGzipFile(
        source: Path,
        destination: Path,
        maxUncompressedBytes: Long,
        isCancelled: () -> Boolean = { false },
        onCancelledError: () -> MiruError = { MiruError.Conflict("Upload was cancelled") },
    ): Either<MiruError, Long> =
        withContext(Dispatchers.IO) {
            either {
                var totalUncompressed = 0L
                var cancelled = false
                var exceeded = false
                val buffer = ByteArray(DECOMPRESS_BUFFER_SIZE)
                Either
                    .catch {
                        Files.newInputStream(source).buffered().use { rawInput ->
                            GZIPInputStream(rawInput, DECOMPRESS_BUFFER_SIZE).use { gzipInput ->
                                Files.newOutputStream(destination).use { output ->
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        if (isCancelled()) {
                                            cancelled = true
                                            break
                                        }
                                        val read = gzipInput.read(buffer)
                                        if (read < 0) break
                                        if (read == 0) continue

                                        totalUncompressed += read
                                        if (totalUncompressed > maxUncompressedBytes) {
                                            exceeded = true
                                            break
                                        }
                                        output.write(buffer, 0, read)
                                    }
                                }
                            }
                        }
                    }.mapLeft { ex ->
                        if (ex is IOException) {
                            MiruError.ValidationError(
                                message = "Invalid gzip-compressed Playback Reporting upload: ${ex.message ?: "corrupt gzip stream"}",
                                fieldErrors = mapOf("file" to "must be a valid gzip stream"),
                            )
                        } else {
                            throw ex
                        }
                    }.bind()
                ensure(!cancelled) { onCancelledError() }
                ensure(!exceeded) {
                    playbackReportingUploadTooLarge(maxUncompressedBytes, receivedBytes = totalUncompressed)
                }
                ensure(totalUncompressed > 0L) {
                    MiruError.ValidationError(
                        message = "Uploaded Playback Reporting file is empty",
                        fieldErrors = mapOf("file" to "must not be empty"),
                    )
                }
                totalUncompressed
            }
        }
}
