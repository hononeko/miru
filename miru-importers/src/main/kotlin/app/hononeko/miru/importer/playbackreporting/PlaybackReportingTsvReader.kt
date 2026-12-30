package app.hononeko.miru.importer.playbackreporting

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.port.PlaybackReportingFormat
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path

private const val READER_BUFFER_SIZE = 16 * 1024

internal class PlaybackReportingTsvSession(
    private val reader: BufferedReader,
    private val maxLineLength: Int = MAX_PLAYBACK_REPORTING_TSV_LINE_LENGTH,
) : PlaybackReportingDataSession {
    override val format: PlaybackReportingFormat = PlaybackReportingFormat.TSV

    override suspend fun streamRows(
        warnings: MutableList<String>,
        onRowProgress: (rowsRead: Int, parseMalformedRows: Int) -> Unit,
        onRow: suspend (PlaybackReportingRow) -> Either<MiruError, Unit>,
    ): Either<MiruError, PlaybackReportingStreamSummary> =
        either {
            val job = currentCoroutineContext()[Job]
            var lineNumber = 0L
            var rowsRead = 0
            var malformedRows = 0
            var checkedHeader = false

            try {
                while (true) {
                    job?.ensureActive()
                    val lineResult = readBoundedLine(reader, maxLineLength) ?: break
                    lineNumber++
                    val rawLine = if (lineNumber == 1L) lineResult.line.removePrefix("\uFEFF") else lineResult.line

                    if (lineResult.truncated) {
                        rowsRead++
                        malformedRows++
                        warnings.addBoundedPlaybackWarning(
                            "Skipped Playback Reporting TSV line #$lineNumber: exceeds $maxLineLength character limit",
                        )
                        onRowProgress(rowsRead, malformedRows)
                        continue
                    }

                    if (rawLine.isBlank()) continue

                    val cols = rawLine.split('\t')
                    if (!checkedHeader) {
                        checkedHeader = true
                        if (isHeaderLine(cols)) continue
                    }

                    rowsRead++
                    if (cols.size != PLAYBACK_REPORTING_COLUMN_COUNT) {
                        malformedRows++
                        warnings.addBoundedPlaybackWarning(
                            "Skipped Playback Reporting TSV line #$lineNumber: expected $PLAYBACK_REPORTING_COLUMN_COUNT columns, " +
                                "got ${cols.size}",
                        )
                        onRowProgress(rowsRead, malformedRows)
                        continue
                    }

                    val rawDuration = cols[8].trim()
                    val durationSec =
                        if (rawDuration.isEmpty()) {
                            0L
                        } else {
                            rawDuration.toLongOrNull() ?: rawDuration.toDoubleOrNull()?.toLong()
                        }
                    if (durationSec == null) {
                        malformedRows++
                        warnings.addBoundedPlaybackWarning(
                            "Skipped Playback Reporting TSV line #$lineNumber: invalid PlayDuration '$rawDuration'",
                        )
                        onRowProgress(rowsRead, malformedRows)
                        continue
                    }

                    val row =
                        PlaybackReportingRow(
                            rowNumber = lineNumber,
                            dateCreated = PlaybackReportingParsers.boundedText(cols[0]),
                            userId = PlaybackReportingParsers.boundedText(cols[1]),
                            itemId = PlaybackReportingParsers.boundedText(cols[2]),
                            itemType = PlaybackReportingParsers.boundedText(cols[3]),
                            itemName = PlaybackReportingParsers.boundedText(cols[4]),
                            playbackMethod = PlaybackReportingParsers.boundedText(cols[5]),
                            clientName = PlaybackReportingParsers.boundedText(cols[6]),
                            deviceName = PlaybackReportingParsers.boundedText(cols[7]),
                            playDurationSec = durationSec,
                        )
                    onRowProgress(rowsRead, malformedRows)
                    onRow(row).bind()
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: CharacterCodingException) {
                raise(
                    MiruError.ValidationError(
                        message = "Playback Reporting TSV file contains invalid UTF-8 bytes at line ${lineNumber + 1}",
                    ),
                )
            } catch (ex: IOException) {
                raise(
                    MiruError.ValidationError(
                        message = "Failed to read Playback Reporting TSV file: ${ex.message ?: "I/O error"}",
                    ),
                )
            }

            PlaybackReportingStreamSummary(rowsRead = rowsRead, malformedRows = malformedRows)
        }

    override fun close() {
        Either.catch { reader.close() }.fold(ifLeft = {}, ifRight = {})
    }
}

private data class BoundedLine(
    val line: String,
    val truncated: Boolean,
)

private fun readBoundedLine(
    reader: BufferedReader,
    maxLength: Int,
): BoundedLine? {
    val first = reader.read()
    if (first == -1) return null
    val sb = StringBuilder()
    var truncated = false
    var ch = first
    while (ch != -1 && ch != '\n'.code) {
        if (ch != '\r'.code) {
            if (sb.length < maxLength) {
                sb.append(ch.toChar())
            } else {
                truncated = true
            }
        }
        ch = reader.read()
    }
    return BoundedLine(line = sb.toString(), truncated = truncated)
}

private fun isHeaderLine(cols: List<String>): Boolean =
    cols.size == PLAYBACK_REPORTING_COLUMN_COUNT &&
        cols[0].trim().equals("DateCreated", ignoreCase = true) &&
        cols[1].trim().equals("UserId", ignoreCase = true)

/** Streaming, bounded-memory UTF-8 reader for Jellyfin Playback Reporting Plugin `.tsv` backups. */
object PlaybackReportingTsvReader : PlaybackReportingDataSource {
    override fun open(file: Path): Either<MiruError.ValidationError, PlaybackReportingDataSession> =
        if (!Files.exists(file) || !Files.isRegularFile(file) || !Files.isReadable(file)) {
            Either.Left(MiruError.ValidationError("Invalid Playback Reporting TSV file"))
        } else {
            Either
                .catch {
                    val decoder =
                        Charsets.UTF_8
                            .newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                    val input = Files.newInputStream(file)
                    val buffered = BufferedReader(InputStreamReader(input, decoder), READER_BUFFER_SIZE)
                    PlaybackReportingTsvSession(reader = buffered)
                }.mapLeft { ex ->
                    MiruError.ValidationError("Failed to open Playback Reporting TSV file: ${ex.message ?: "I/O error"}")
                }
        }
}
