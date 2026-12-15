package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaSeerrContextRecord
import app.hononeko.miru.persistence.model.MediaSeerrLookupInput
import app.hononeko.miru.persistence.model.PersonalRequestFunnelFilter
import app.hononeko.miru.persistence.model.PersonalRequestFunnelReportRecord
import app.hononeko.miru.persistence.model.RequestFunnelFilter
import app.hononeko.miru.persistence.model.RequestFunnelReportRecord
import app.hononeko.miru.persistence.model.SeerrRequestCacheRecord
import app.hononeko.miru.persistence.model.ZombieRequestFilter
import app.hononeko.miru.persistence.model.ZombieRequestReportRecord
import arrow.core.Either

/**
 * Persistence port for `seerr_requests_cache` (ADR-003 / MRU-263 / MRU-165 / MRU-167 / MRU-266).
 */
interface SeerrRequestRepository {
    suspend fun findAll(): Either<MiruError.PersistenceError, List<SeerrRequestCacheRecord>>

    suspend fun findByRequestId(requestId: Long): Either<MiruError.PersistenceError, SeerrRequestCacheRecord?>

    suspend fun upsertBatch(records: Collection<SeerrRequestCacheRecord>): Either<MiruError.PersistenceError, Int>

    suspend fun pruneNotIn(activeRequestIds: Set<Long>): Either<MiruError.PersistenceError, Int>

    suspend fun deleteAll(): Either<MiruError.PersistenceError, Int>

    suspend fun count(): Either<MiruError.PersistenceError, Long>

    suspend fun findZombieRequests(filter: ZombieRequestFilter): Either<MiruError.PersistenceError, ZombieRequestReportRecord>

    suspend fun analyzeRequestFunnel(filter: RequestFunnelFilter): Either<MiruError.PersistenceError, RequestFunnelReportRecord>

    suspend fun findMediaSeerrContext(input: MediaSeerrLookupInput): Either<MiruError.PersistenceError, MediaSeerrContextRecord> =
        Either.Right(MediaSeerrContextRecord.EMPTY)

    suspend fun analyzePersonalRequestFunnel(
        filter: PersonalRequestFunnelFilter,
    ): Either<MiruError.PersistenceError, PersonalRequestFunnelReportRecord> = Either.Right(PersonalRequestFunnelReportRecord.EMPTY)
}
