package app.hononeko.miru.importer.playbackreporting

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.port.PlaybackReportingFormat
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path

private const val READER_BUFFER_SIZE = 16 * 1024
private const val CANCEL_CHECK_INTERVAL_MASK = 0xFFF
private const val MAX_DRAIN_MULTIPLIER = 4

internal class PlaybackReportingTsvSession(
    private val reader: BufferedReader,
    private val maxLineLength: Int = MAX_PLAYBACK_REPORTING_TSV_LINE_LENGTH,
    private val maxDrainLength: Int = maxLineLength * MAX_DRAIN_MULTIPLIER,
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
                    val lineResult =
                        withContext(Dispatchers.IO) {
                            readBoundedLine(reader, maxLineLength, maxDrainLength, job)
                        }
                    when (lineResult) {
                        is LineReadResult.Eof -> break
                        is LineReadResult.HardLimitExceeded -> {
                            lineNumber++
                            raise(
                                MiruError.ValidationError(
                                    message =
                                        "Playback Reporting TSV line #$lineNumber exceeds maximum allowed length " +
                                            "($maxDrainLength characters)",
                                ),
                            )
                        }
                        is LineReadResult.Line -> {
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
                                    "Skipped Playback Reporting TSV line #$lineNumber: expected $PLAYBACK_REPORTING_COLUMN_COUNT " +
                                        "columns, got ${cols.size}",
                                )
                                onRowProgress(rowsRead, malformedRows)
                                continue
                            }

                            val rawDuration = cols[8].trim()
                            val durationSec =
                                if (rawDuration.isEmpty()) {
                                    0L
                                } else {
                                    rawDuration.toLongOrNull() ?: rawDuration.toDoubleOrNull()?.takeIf { it.isFinite() }?.toLong()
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
                    }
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

private sealed interface LineReadResult {
    data object Eof : LineReadResult

    data class Line(
        val line: String,
        val truncated: Boolean,
    ) : LineReadResult

    data object HardLimitExceeded : LineReadResult
}

private fun readBoundedLine(
    reader: BufferedReader,
    maxLength: Int,
    maxDrainLength: Int,
    job: Job?,
): LineReadResult {
    val first = reader.read()
    if (first == -1) return LineReadResult.Eof
    val sb = StringBuilder()
    var truncated = false
    var charsRead = 0
    var ch = first
    while (ch != -1 && ch != '\n'.code) {
        charsRead++
        if ((charsRead and CANCEL_CHECK_INTERVAL_MASK) == 0) {
            job?.ensureActive()
        }
        if (charsRead > maxDrainLength) {
            return LineReadResult.HardLimitExceeded
        }
        if (ch != '\r'.code) {
            if (sb.length < maxLength) {
                sb.append(ch.toChar())
            } else {
                truncated = true
            }
        }
        ch = reader.read()
    }
    return LineReadResult.Line(line = sb.toString(), truncated = truncated)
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
