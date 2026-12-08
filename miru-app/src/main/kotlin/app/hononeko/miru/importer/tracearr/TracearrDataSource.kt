package app.hononeko.miru.importer.tracearr

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either

/**
 * Abstraction for reading servers, user identities, and historical playback chains from a Tracearr
 * instance. Phase 1 implements this over Tracearr's Public API v2; future phases can implement it
 * over direct read-only PostgreSQL without changing [TracearrImporterService].
 */
interface TracearrDataSource : AutoCloseable {
    suspend fun inspect(): Either<MiruError, TracearrInspectSnapshot>

    suspend fun fetchUsers(
        onRateLimitWait: (Long) -> Unit = {},
    ): Either<MiruError, List<TracearrSourceUserIdentity>>

    suspend fun streamHistory(
        tracearrServerId: String,
        sinceMs: Long? = null,
        onRateLimitWait: (Long) -> Unit = {},
        onRow: suspend (TracearrSourceHistoryRow) -> Either<MiruError, Unit>,
    ): Either<MiruError, Unit>

    override fun close() = Unit
}

/** Factory creating a scoped [TracearrDataSource] for a single inspect call or import job. */
fun interface TracearrDataSourceFactory {
    fun create(
        baseUrl: String,
        apiToken: String,
    ): Either<MiruError, TracearrDataSource>
}
