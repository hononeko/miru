package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalMediaAvailabilityStatus
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.ExternalRequestStatus
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.MediaSeerrContextRecord
import app.hononeko.miru.persistence.model.MediaSeerrLookupInput
import app.hononeko.miru.persistence.model.PersonalRequestFunnelFilter
import app.hononeko.miru.persistence.model.PersonalRequestFunnelReportRecord
import app.hononeko.miru.persistence.model.RequestFunnelFilter
import app.hononeko.miru.persistence.model.RequestFunnelReportRecord
import app.hononeko.miru.persistence.model.SeerrRequestCacheRecord
import app.hononeko.miru.persistence.model.ZombieRequestFilter
import app.hononeko.miru.persistence.model.ZombieRequestReportRecord
import app.hononeko.miru.persistence.table.SeerrRequestsCacheTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import app.hononeko.miru.persistence.repository.SeerrRequestRepository

private const val PRUNE_DELETE_CHUNK_SIZE = 500

class ExposedSeerrRequestRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : SeerrRequestRepository {
    private val zombieQueries = ExposedZombieRequestQueries(readDatabase)
    private val funnelQueries = ExposedRequestFunnelQueries(readDatabase)
    private val mediaContextQueries = ExposedMediaSeerrContextQueries(readDatabase)

    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<SeerrRequestCacheRecord>> =
        readDatabase.exposedReadQuery("seerr_requests_find_all") {
            SeerrRequestsCacheTable
                .selectAll()
                .orderBy(SeerrRequestsCacheTable.requestedAtMs to SortOrder.DESC, SeerrRequestsCacheTable.requestId to SortOrder.DESC)
                .map { it.toSeerrRequestCacheRecord() }
        }

    override suspend fun findByRequestId(requestId: Long): Either<MiruError.PersistenceError, SeerrRequestCacheRecord?> =
        readDatabase.exposedReadQuery("seerr_requests_find_by_id") {
            SeerrRequestsCacheTable
                .selectAll()
                .where { SeerrRequestsCacheTable.requestId eq requestId }
                .singleOrNull()
                ?.toSeerrRequestCacheRecord()
        }

    override suspend fun upsertBatch(records: Collection<SeerrRequestCacheRecord>): Either<MiruError.PersistenceError, Int> {
        if (records.isEmpty()) return Either.Right(0)
        return database.exposedQuery("seerr_requests_upsert_batch") {
            var count = 0
            for (record in records) {
                val updated =
                    SeerrRequestsCacheTable.update({ SeerrRequestsCacheTable.requestId eq record.requestId }) {
                        it[requestStatus] = record.requestStatus.wireValue
                        it[mediaStatus] = record.mediaStatus.wireValue
                        it[is4k] = record.is4k
                        it[mediaType] = record.mediaType.wireValue
                        it[tmdbId] = record.tmdbId
                        it[tvdbId] = record.tvdbId
                        it[ratingKey] = record.ratingKey
                        it[ratingKey4k] = record.ratingKey4k
                        it[jellyfinMediaId] = record.jellyfinMediaId
                        it[jellyfinMediaId4k] = record.jellyfinMediaId4k
                        it[mediaEntityId] = record.mediaEntityId
                        it[seerrUserId] = record.seerrUserId
                        it[requesterPlexId] = record.requesterPlexId
                        it[requesterJellyfinUserId] = record.requesterJellyfinUserId
                        it[requesterEmail] = record.requesterEmail
                        it[requesterDisplayName] = record.requesterDisplayName
                        it[miruUserId] = record.miruUserId
                        it[miruAccountId] = record.miruAccountId
                        it[requestedAtMs] = record.requestedAtMs
                        it[availableAtMs] = record.availableAtMs
                        it[syncedAtMs] = record.syncedAtMs
                    }
                if (updated == 0) {
                    SeerrRequestsCacheTable.insert {
                        it[requestId] = record.requestId
                        it[requestStatus] = record.requestStatus.wireValue
                        it[mediaStatus] = record.mediaStatus.wireValue
                        it[is4k] = record.is4k
                        it[mediaType] = record.mediaType.wireValue
                        it[tmdbId] = record.tmdbId
                        it[tvdbId] = record.tvdbId
                        it[ratingKey] = record.ratingKey
                        it[ratingKey4k] = record.ratingKey4k
                        it[jellyfinMediaId] = record.jellyfinMediaId
                        it[jellyfinMediaId4k] = record.jellyfinMediaId4k
                        it[mediaEntityId] = record.mediaEntityId
                        it[seerrUserId] = record.seerrUserId
                        it[requesterPlexId] = record.requesterPlexId
                        it[requesterJellyfinUserId] = record.requesterJellyfinUserId
                        it[requesterEmail] = record.requesterEmail
                        it[requesterDisplayName] = record.requesterDisplayName
                        it[miruUserId] = record.miruUserId
                        it[miruAccountId] = record.miruAccountId
                        it[requestedAtMs] = record.requestedAtMs
                        it[availableAtMs] = record.availableAtMs
                        it[syncedAtMs] = record.syncedAtMs
                    }
                }
                count += 1
            }
            count
        }
    }

    override suspend fun pruneNotIn(activeRequestIds: Set<Long>): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("seerr_requests_prune_not_in") {
            if (activeRequestIds.isEmpty()) {
                SeerrRequestsCacheTable.deleteAll()
            } else {
                val staleIds =
                    SeerrRequestsCacheTable
                        .select(SeerrRequestsCacheTable.requestId)
                        .map { it[SeerrRequestsCacheTable.requestId] }
                        .filter { it !in activeRequestIds }
                var deleted = 0
                for (chunk in staleIds.chunked(PRUNE_DELETE_CHUNK_SIZE)) {
                    deleted += SeerrRequestsCacheTable.deleteWhere { SeerrRequestsCacheTable.requestId inList chunk }
                }
                deleted
            }
        }

    override suspend fun deleteAll(): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("seerr_requests_delete_all") {
            SeerrRequestsCacheTable.deleteAll()
        }

    override suspend fun count(): Either<MiruError.PersistenceError, Long> =
        readDatabase.exposedReadQuery("seerr_requests_count") {
            SeerrRequestsCacheTable.selectAll().count()
        }

    override suspend fun findZombieRequests(filter: ZombieRequestFilter): Either<MiruError.PersistenceError, ZombieRequestReportRecord> =
        zombieQueries.findZombieRequests(filter)

    override suspend fun analyzeRequestFunnel(filter: RequestFunnelFilter): Either<MiruError.PersistenceError, RequestFunnelReportRecord> =
        funnelQueries.analyzeRequestFunnel(filter)

    override suspend fun findMediaSeerrContext(input: MediaSeerrLookupInput): Either<MiruError.PersistenceError, MediaSeerrContextRecord> =
        mediaContextQueries.findMediaSeerrContext(input)

    override suspend fun analyzePersonalRequestFunnel(
        filter: PersonalRequestFunnelFilter,
    ): Either<MiruError.PersistenceError, PersonalRequestFunnelReportRecord> =
        funnelQueries.analyzePersonalRequestFunnel(filter)
}

private fun ResultRow.toSeerrRequestCacheRecord(): SeerrRequestCacheRecord {
    val rawType = this[SeerrRequestsCacheTable.mediaType]
    val mediaType =
        ExternalMediaType.parse(rawType)
            ?: throw IllegalStateException("Unknown Seerr media type '$rawType'")
    return SeerrRequestCacheRecord(
        requestId = this[SeerrRequestsCacheTable.requestId],
        requestStatus = ExternalRequestStatus.parse(this[SeerrRequestsCacheTable.requestStatus]),
        mediaStatus = ExternalMediaAvailabilityStatus.parse(this[SeerrRequestsCacheTable.mediaStatus]),
        is4k = this[SeerrRequestsCacheTable.is4k],
        mediaType = mediaType,
        tmdbId = this[SeerrRequestsCacheTable.tmdbId],
        tvdbId = this[SeerrRequestsCacheTable.tvdbId],
        ratingKey = this[SeerrRequestsCacheTable.ratingKey],
        ratingKey4k = this[SeerrRequestsCacheTable.ratingKey4k],
        jellyfinMediaId = this[SeerrRequestsCacheTable.jellyfinMediaId],
        jellyfinMediaId4k = this[SeerrRequestsCacheTable.jellyfinMediaId4k],
        mediaEntityId = this[SeerrRequestsCacheTable.mediaEntityId],
        seerrUserId = this[SeerrRequestsCacheTable.seerrUserId],
        requesterPlexId = this[SeerrRequestsCacheTable.requesterPlexId],
        requesterJellyfinUserId = this[SeerrRequestsCacheTable.requesterJellyfinUserId],
        requesterEmail = this[SeerrRequestsCacheTable.requesterEmail],
        requesterDisplayName = this[SeerrRequestsCacheTable.requesterDisplayName],
        miruUserId = this[SeerrRequestsCacheTable.miruUserId],
        miruAccountId = this[SeerrRequestsCacheTable.miruAccountId],
        requestedAtMs = this[SeerrRequestsCacheTable.requestedAtMs],
        availableAtMs = this[SeerrRequestsCacheTable.availableAtMs],
        syncedAtMs = this[SeerrRequestsCacheTable.syncedAtMs],
    )
}
