package app.hononeko.miru.importer

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import java.nio.file.Path

/**
 * Streaming read session port over a Tautulli / PlexPy historical source.
 */
interface TautulliDataSession : AutoCloseable {
    suspend fun readUsers(
        warnings: MutableList<String>,
    ): Either<MiruError.ValidationError, Pair<List<TautulliUserRow>, Int>>

    suspend fun aggregateHistoryUsers(): Either<MiruError.ValidationError, List<TautulliHistoryUserSummary>>

    suspend fun streamHistoryGrouped(
        warnings: MutableList<String>,
        onRowProgress: (rowsRead: Int, malformedRows: Int) -> Unit = { _, _ -> },
        onRow: suspend (TautulliHistoryRow) -> Either<MiruError, Unit>,
    ): Either<MiruError, HistoryStreamSummary>
}

/**
 * Source port opening a [TautulliDataSession] for a Tautulli database file. Implemented by
 * [TautulliSqliteReader] in production and replaceable with fakes in unit tests.
 */
fun interface TautulliDataSource {
    fun open(file: Path): Either<MiruError.ValidationError, TautulliDataSession>
}
