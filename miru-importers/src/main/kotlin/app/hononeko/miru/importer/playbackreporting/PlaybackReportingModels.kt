package app.hononeko.miru.importer.playbackreporting

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.MAX_CANONICAL_IMPORT_WARNINGS
import app.hononeko.miru.importer.port.PlaybackReportingFormat
import arrow.core.Either
import java.io.Closeable
import java.nio.file.Path

internal const val PLAYBACK_REPORTING_SOURCE_NAME = "jellyfin-playback-reporting"
internal const val PLAYBACK_REPORTING_QUERY_TIMEOUT_SECONDS = 120
internal const val MAX_PLAYBACK_REPORTING_FIELD_LENGTH = 4_096
internal const val MAX_PLAYBACK_REPORTING_TSV_LINE_LENGTH = 32_768
internal const val MAX_PLAYBACK_REPORTING_USERS = 10_000
internal const val MAX_PLAYBACK_REPORTING_DUPLICATE_KEYS = 500_000
internal const val PLAYBACK_REPORTING_COLUMN_COUNT = 9

data class PlaybackReportingRow(
    val rowNumber: Long,
    val dateCreated: String?,
    val userId: String?,
    val itemId: String?,
    val itemType: String?,
    val itemName: String?,
    val playbackMethod: String?,
    val clientName: String?,
    val deviceName: String?,
    val playDurationSec: Long?,
)

data class PlaybackReportingStreamSummary(
    val rowsRead: Int,
    val malformedRows: Int,
)

interface PlaybackReportingDataSession : Closeable {
    val format: PlaybackReportingFormat

    suspend fun streamRows(
        warnings: MutableList<String>,
        onRowProgress: (rowsRead: Int, parseMalformedRows: Int) -> Unit = { _, _ -> },
        onRow: suspend (PlaybackReportingRow) -> Either<MiruError, Unit>,
    ): Either<MiruError, PlaybackReportingStreamSummary>
}

interface PlaybackReportingDataSource {
    fun open(file: Path): Either<MiruError.ValidationError, PlaybackReportingDataSession>
}

internal fun MutableList<String>.addBoundedPlaybackWarning(message: String) {
    if (size < MAX_CANONICAL_IMPORT_WARNINGS) {
        add(message)
    }
}
