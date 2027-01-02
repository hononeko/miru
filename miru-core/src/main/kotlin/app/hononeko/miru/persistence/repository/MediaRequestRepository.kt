package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaRequestCacheRecord
import app.hononeko.miru.persistence.model.MediaRequestContextRecord
import app.hononeko.miru.persistence.model.MediaRequestEntityMetadata
import app.hononeko.miru.persistence.model.MediaRequestSourceSettingsRecord
import app.hononeko.miru.persistence.model.MediaRequestSourceStatusRecord
import app.hononeko.miru.persistence.model.MediaSeerrLookupInput
import app.hononeko.miru.persistence.model.PersonalRequestFunnelFilter
import app.hononeko.miru.persistence.model.PersonalRequestFunnelReportRecord
import app.hononeko.miru.persistence.model.RequestFunnelFilter
import app.hononeko.miru.persistence.model.RequestFunnelReportRecord
import app.hononeko.miru.persistence.model.ZombieRequestFilter
import app.hononeko.miru.persistence.model.ZombieRequestReportRecord
import arrow.core.Either

/**
 * Provider-agnostic persistence port for unified `media_requests_cache` and
 * `media_request_source_status` tables (MRU-324).
 */
@Suppress("TooManyFunctions")
interface MediaRequestRepository {
    suspend fun findAll(): Either<MiruError.PersistenceError, List<MediaRequestCacheRecord>>

    /**
     * Loads a targeted candidate superset for cross-source mirror deduplication of [record]
     * (matching [record]'s own `id` or compatible `mediaType` + shared `mediaEntityId`/`tmdbId`/`tvdbId`).
     */
    suspend fun findMirrorCandidates(
        record: MediaRequestCacheRecord,
    ): Either<MiruError.PersistenceError, List<MediaRequestCacheRecord>> = findAll()

    suspend fun findById(id: String): Either<MiruError.PersistenceError, MediaRequestCacheRecord?>

    suspend fun findByExternalKey(
        sourceType: String,
        sourceInstanceId: String,
        externalRequestId: String,
    ): Either<MiruError.PersistenceError, MediaRequestCacheRecord?>

    /**
     * Upserts all [records] keyed by `(sourceType, sourceInstanceId, externalRequestId)`,
     * preserving existing `id` values on updates so request detail URLs stay stable across syncs.
     */
    suspend fun upsertBatch(records: Collection<MediaRequestCacheRecord>): Either<MiruError.PersistenceError, Int>

    /**
     * Upserts a single [record] keyed by `(sourceType, sourceInstanceId, externalRequestId)`,
     * returning the effective persisted record (including preserved `id`).
     */
    suspend fun upsertOne(record: MediaRequestCacheRecord): Either<MiruError.PersistenceError, MediaRequestCacheRecord>

    suspend fun deleteById(id: String): Either<MiruError.PersistenceError, Boolean>

    suspend fun pruneNotInForSource(
        sourceType: String,
        sourceInstanceId: String,
        activeExternalIds: Set<String>,
    ): Either<MiruError.PersistenceError, Int>

    suspend fun deleteBySourceType(sourceType: String): Either<MiruError.PersistenceError, Int>

    suspend fun count(): Either<MiruError.PersistenceError, Long>

    suspend fun countBySourceType(sourceType: String): Either<MiruError.PersistenceError, Long>

    suspend fun countBySource(): Either<MiruError.PersistenceError, Map<Pair<String, String>, Long>> =
        Either.Right(emptyMap())

    suspend fun findAllSourceStatuses(): Either<MiruError.PersistenceError, List<MediaRequestSourceStatusRecord>>

    suspend fun findSourceStatus(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, MediaRequestSourceStatusRecord?>

    suspend fun upsertSourceStatus(
        status: MediaRequestSourceStatusRecord,
    ): Either<MiruError.PersistenceError, MediaRequestSourceStatusRecord>

    suspend fun deleteSourceStatus(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Boolean>

    suspend fun deleteSourceStatusesByType(sourceType: String): Either<MiruError.PersistenceError, Int>

    suspend fun findAllSourceSettings(): Either<MiruError.PersistenceError, List<MediaRequestSourceSettingsRecord>> =
        Either.Right(emptyList())

    suspend fun findSourceSettings(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, MediaRequestSourceSettingsRecord?> = Either.Right(null)

    suspend fun upsertSourceSettings(
        settings: MediaRequestSourceSettingsRecord,
    ): Either<MiruError.PersistenceError, MediaRequestSourceSettingsRecord> = Either.Right(settings)

    suspend fun deleteSourceSettings(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Boolean> = Either.Right(false)

    suspend fun clearBaselineRequired(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Boolean> = Either.Right(false)

    suspend fun clearViewerExternalUrlByServerId(
        serverId: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, Int> = Either.Right(0)

    /**
     * Batch-loads lightweight title, year, live server/ratingKey, and thumbPath from `media_entities`
     * for [entityIds] with zero N+1 upstream calls.
     */
    suspend fun resolveMediaMetadataForEntities(
        entityIds: Collection<Long>,
    ): Either<MiruError.PersistenceError, Map<Long, MediaRequestEntityMetadata>>

    suspend fun findZombieRequests(filter: ZombieRequestFilter): Either<MiruError.PersistenceError, ZombieRequestReportRecord>

    suspend fun analyzeRequestFunnel(filter: RequestFunnelFilter): Either<MiruError.PersistenceError, RequestFunnelReportRecord>

    suspend fun analyzePersonalRequestFunnel(
        filter: PersonalRequestFunnelFilter,
    ): Either<MiruError.PersistenceError, PersonalRequestFunnelReportRecord>

    suspend fun findMediaRequestContext(
        input: MediaSeerrLookupInput,
    ): Either<MiruError.PersistenceError, MediaRequestContextRecord>
}
